#!/usr/bin/env bash
# Registration under contention: USERS people register for one event with CAPACITY seats at the
# same moment, once per seat-allocation strategy. Prints one result row per run and checks
# afterwards, in the database, that no seat was oversold.
#
# Usage:  docker compose up -d postgres redis && scripts/bench/registration.sh
#
# Isolation from development data: its own databases (users_k6, events_k6, recreated on every
# run), Redis databases 5 (user-service) and 7 (event-service, flushed per strategy), and its own
# ports (18081, 18082). k6 runs from its Docker image.
set -euo pipefail
cd "$(dirname "$0")/../.."

USERS=${USERS:-1000}
CAPACITY=${CAPACITY:-100}
RUNS=${RUNS:-3}                              # measured runs per strategy, after one warm-up run
STRATEGIES=${STRATEGIES:-"conditional pessimistic optimistic redis"}
EVENT_POOL=${EVENT_POOL:-10}                 # event-service DB connection pool (application default: 10)
K6_IMAGE=grafana/k6:2.4.0
PASSWORD=bench-password-1
USER_PORT=18081
EVENT_PORT=18082
WORK=$(mktemp -d)
PIDS=()

psql_q() { docker compose exec -T postgres psql -U app -v ON_ERROR_STOP=1 -qtA "$@"; }
cleanup() { for p in "${PIDS[@]:-}"; do [ -n "$p" ] && kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT

wait_healthy() {   # $1 = port
  for _ in $(seq 1 60); do
    curl -fs "http://localhost:$1/actuator/health" >/dev/null && return 0
    sleep 1
  done
  echo "service on port $1 did not become healthy; log in $WORK" >&2
  exit 1
}

echo "== build"
./mvnw -q -DskipTests package

echo "== databases users_k6 / events_k6 (recreated)"
for db in users_k6 events_k6; do
  psql_q -d postgres -c "DROP DATABASE IF EXISTS $db" -c "CREATE DATABASE $db"
done

echo "== user-service on :$USER_PORT"
DB_URL=jdbc:postgresql://localhost:5432/users_k6 SERVER_PORT=$USER_PORT SPRING_DATA_REDIS_DATABASE=5 \
JWT_PRIVATE_KEY_PATH="$WORK/jwt.pem" APP_AUTH_GENERATE_KEY_IF_MISSING=true \
  java -jar user-service/target/user-service-0.1.0-SNAPSHOT.jar >"$WORK/user-service.log" 2>&1 &
PIDS+=($!)
wait_healthy $USER_PORT

echo "== $USERS bench users"
seq 1 "$USERS" | xargs -P 8 -I{} curl -fs -o /dev/null -X POST "http://localhost:$USER_PORT/api/auth/register" \
  -H 'Content-Type: application/json' -d "{\"email\":\"bench{}@example.com\",\"password\":\"$PASSWORD\"}"

new_event() {   # a fresh published event with CAPACITY seats; prints its id
  local id
  id=$(psql_q -d events_k6 <<SQL
WITH e AS (
  INSERT INTO events (owner_id, title, city, starts_at, capacity, status)
  VALUES (1, 'Bench', 'Zurich', now() + interval '30 days', $CAPACITY, 'PUBLISHED') RETURNING id)
INSERT INTO event_seats (event_id, remaining) SELECT id, $CAPACITY FROM e RETURNING event_id;
SQL
)
  # Publishing through the API would load the Redis seat gate; inserted by SQL, we load it here.
  # Only the redis strategy reads it.
  docker compose exec -T redis redis-cli -n 7 SET "seat:{$id}:stock" "$CAPACITY" EX 86400 >/dev/null
  echo "$id"
}

run_k6() {   # $1 = event id, $2 = summary file name, $3 = mode (register | read)
  docker run --rm -i --add-host=host.docker.internal:host-gateway \
    -v "$PWD/scripts/bench:/bench:ro" -v "$WORK:/out" "$K6_IMAGE" run -q \
    -e EVENT_URL=http://host.docker.internal:$EVENT_PORT -e USER_URL=http://host.docker.internal:$USER_PORT \
    -e EVENT_ID="$1" -e USERS="$USERS" -e PASSWORD=$PASSWORD -e OUT="/out/$2" -e MODE="${3:-register}" /bench/registration-k6.js >/dev/null
}

# One table row from a k6 summary. Burst = from the start until the slowest VU got its answer
# (all VUs start together), so requests per second = USERS / burst.
row() {   # $1 strategy, $2 run label, $3 summary file, $4 database check
  jq -r --arg s "$1" --arg r "$2" --arg check "$4" --argjson users "$USERS" '
    def c(n): (.metrics[n].values.count // 0);
    .metrics["http_req_duration{name:burst}"].values as $d
    | (.metrics.iteration_duration.values.max) as $burst
    | "| \($s) | \($r) | \(c("outcome_registered")) | \(c("outcome_sold_out")) | \(c("outcome_busy")) | \(c("outcome_other")) | \($burst|floor) | \(($users / $burst * 1000)|floor) | \($d.med|floor) | \($d["p(95)"]|floor) | \($d["p(99)"]|floor) | \($d.max|floor) | \($check) |"
  ' "$3"
}

echo
echo "event-service pool size: $EVENT_POOL"
echo "| Strategy | Run | 201 | SOLD_OUT | BUSY | other | Burst (ms) | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) | DB: registered + remaining |"
echo "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"
for strategy in $STRATEGIES; do
  docker compose exec -T redis redis-cli -n 7 FLUSHDB >/dev/null
  DB_URL=jdbc:postgresql://localhost:5432/events_k6 SERVER_PORT=$EVENT_PORT REGISTRATION_STRATEGY=$strategy \
  SPRING_DATA_REDIS_DATABASE=7 JOBS_ENABLED=false \
  SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=$EVENT_POOL \
  JWK_SET_URI=http://localhost:$USER_PORT/.well-known/jwks.json \
    java -jar event-service/target/event-service-0.1.0-SNAPSHOT.jar >"$WORK/event-$strategy.log" 2>&1 &
  EVENT_PID=$!
  PIDS+=($EVENT_PID)
  wait_healthy $EVENT_PORT

  run_k6 "$(new_event)" "warmup-$strategy.json"          # JIT, connection pool, JWKS download

  for run in $(seq 1 "$RUNS"); do
    event_id=$(new_event)
    run_k6 "$event_id" "$strategy-$run.json"
    # Asynchronous strategies answer before the row is written: give the consumer up to 30 s.
    for _ in $(seq 1 30); do
      taken=$(psql_q -d events_k6 -c "SELECT count(*) FROM registrations WHERE event_id = $event_id")
      [ "$taken" -ge "$CAPACITY" ] && break
      sleep 1
    done
    taken=$(psql_q -d events_k6 -c "SELECT count(*) FROM registrations WHERE event_id = $event_id")
    left=$(psql_q -d events_k6 -c "SELECT remaining FROM event_seats WHERE event_id = $event_id")
    row "$strategy" "$run" "$WORK/$strategy-$run.json" "$taken + $left = $((taken + left)) $(
      [ $((taken + left)) -eq "$CAPACITY" ] && [ "$taken" -le "$CAPACITY" ] && echo "✓" || echo "✗ OVERSOLD/LOST")"
  done

  # Control: the same burst, but reading free seats (one small SELECT, no lock, no write).
  run_k6 "$(new_event)" "read-$strategy.json" read
  row "$strategy" "read (control)" "$WORK/read-$strategy.json" "-"

  kill $EVENT_PID; wait $EVENT_PID 2>/dev/null || true
done
echo
echo "Logs and raw k6 summaries: $WORK"
