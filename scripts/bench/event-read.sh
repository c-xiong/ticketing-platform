#!/usr/bin/env bash
# Read throughput of event-service with and without the Redis cache.
#
# Usage:  docker compose up -d postgres redis && scripts/bench/event-read.sh
#
# Seeds EVENTS published events into its own database (events_read, recreated), then for each
# cache setting (off, on) runs a warm-up and RUNS measured k6 runs per read type:
#   detail   = GET /api/events/{id}, id uniformly random among the seeded events
#   homepage = GET /api/events (first page of upcoming events, the same for every visitor)
# Uses Redis database 6 (flushed before each setting) and port 18082. k6 runs from its Docker image.
set -euo pipefail
cd "$(dirname "$0")/../.."

EVENTS=${EVENTS:-1000}
VUS=${VUS:-50}
DURATION=${DURATION:-30s}
RUNS=${RUNS:-3}
K6_IMAGE=grafana/k6:2.4.0
EVENT_PORT=18082
WORK=$(mktemp -d)
PIDS=()

psql_q() { docker compose exec -T postgres psql -U app -v ON_ERROR_STOP=1 -qtA "$@"; }
cleanup() { for p in "${PIDS[@]:-}"; do [ -n "$p" ] && kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT

wait_healthy() {
  for _ in $(seq 1 60); do
    curl -fs "http://localhost:$EVENT_PORT/actuator/health" >/dev/null && return 0
    sleep 1
  done
  echo "event-service did not become healthy; log in $WORK" >&2
  exit 1
}

echo "== build"
./mvnw -q -DskipTests package

echo "== database events_read (recreated): migrations by the service, then $EVENTS published events"
psql_q -d postgres -c "DROP DATABASE IF EXISTS events_read" -c "CREATE DATABASE events_read"

start_service() {   # $1 = true | false (cache enabled)
  docker compose exec -T redis redis-cli -n 6 FLUSHDB >/dev/null
  DB_URL=jdbc:postgresql://localhost:5432/events_read SERVER_PORT=$EVENT_PORT SPRING_DATA_REDIS_DATABASE=6 \
  CACHE_ENABLED=$1 \
    java -jar event-service/target/event-service-0.1.0-SNAPSHOT.jar >"$WORK/event-cache-$1.log" 2>&1 &
  EVENT_PID=$!
  PIDS+=($EVENT_PID)
  wait_healthy
}

run_k6() {   # $1 = mode, $2 = summary file
  docker run --rm -i --add-host=host.docker.internal:host-gateway \
    -v "$PWD/scripts/bench:/bench:ro" -v "$WORK:/out" "$K6_IMAGE" run -q \
    -e EVENT_URL=http://host.docker.internal:$EVENT_PORT -e FIRST_ID="$FIRST" -e LAST_ID="$LAST" \
    -e VUS="$VUS" -e DURATION="$3" -e MODE="$1" -e OUT="/out/$2" /bench/event-read-k6.js >/dev/null
}

row() {   # $1 cache, $2 mode, $3 run, $4 summary file
  jq -r --arg c "$1" --arg m "$2" --arg r "$3" '
    .metrics.http_req_duration.values as $d
    | "| \($c) | \($m) | \($r) | \(.metrics.http_reqs.values.rate|floor) | \($d.med*100|floor/100) | \($d["p(95)"]*100|floor/100) | \($d["p(99)"]*100|floor/100) | \($d.max|floor) | \((.metrics.checks.values.fails // 0)) |"
  ' "$4"
}

# First start migrates the empty database; then seed and restart nothing (seeding is plain SQL).
start_service false
psql_q -d events_read <<SQL
INSERT INTO events (owner_id, title, description, city, starts_at, capacity, status, tags)
SELECT 1, 'Bench event ' || g, repeat('Description text. ', 20), 'City ' || (g % 20),
       now() + (g || ' minutes')::interval + interval '1 day', 100, 'PUBLISHED', ARRAY['tech']
  FROM generate_series(1, $EVENTS) g;
INSERT INTO event_seats (event_id, remaining) SELECT id, capacity FROM events;
SQL
FIRST=$(psql_q -d events_read -c "SELECT min(id) FROM events")
LAST=$(psql_q -d events_read -c "SELECT max(id) FROM events")
kill $EVENT_PID; wait $EVENT_PID 2>/dev/null || true

echo
echo "VUs: $VUS, duration per run: $DURATION, events: $EVENTS (ids $FIRST..$LAST)"
echo "| Cache | Read | Run | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) | non-200 |"
echo "|---|---|---:|---:|---:|---:|---:|---:|---:|"
for cache in false true; do
  start_service $cache
  for mode in detail homepage; do
    run_k6 $mode "warmup-$cache-$mode.json" 10s           # JIT, connection pools, and (cache on) filling the cache
    for run in $(seq 1 "$RUNS"); do
      run_k6 $mode "$cache-$mode-$run.json" "$DURATION"
      row "$cache" "$mode" "$run" "$WORK/$cache-$mode-$run.json"
    done
  done
  if [ "$cache" = true ]; then
    hit=$(curl -fs "http://localhost:$EVENT_PORT/actuator/metrics/cache.gets?tag=cache:event-detail&tag=result:hit" | jq '.measurements[0].value')
    miss=$(curl -fs "http://localhost:$EVENT_PORT/actuator/metrics/cache.gets?tag=cache:event-detail&tag=result:miss" | jq '.measurements[0].value')
    echo
    echo "detail cache over all runs: hit=$hit miss=$miss hit rate=$(jq -n "$hit / ($hit + $miss) * 1000 | floor / 10")%"
  fi
  kill $EVENT_PID; wait $EVENT_PID 2>/dev/null || true
done
echo
echo "Logs and raw k6 summaries: $WORK"
