#!/usr/bin/env bash
# Spike test through the API gateway, with its rate limits on and off.
#
# Usage:  docker compose up -d postgres redis && scripts/bench/spike.sh
#
# Starts event-service (port 18082, its own database events_spike with EVENTS published events,
# Redis db 6) and api-gateway (port 18080, Redis db 7 for the token buckets) as jars on the host.
# k6 (Docker) sends NORMAL_RATE req/s from 200 normal clients for 60 s, plus SPIKE_RATE req/s from
# 10 abusive clients between seconds 20 and 40; see spike-k6.js. Two settings:
#   limits on   RATE_LIMIT_RATE=20,      RATE_LIMIT_BURST=40       (the defaults)
#   limits off  RATE_LIMIT_RATE=1000000, RATE_LIMIT_BURST=1000000  (the limiter still runs, never refuses)
set -euo pipefail
cd "$(dirname "$0")/../.."

EVENTS=${EVENTS:-1000}
NORMAL_RATE=${NORMAL_RATE:-200}
SPIKE_RATE=${SPIKE_RATE:-3000}
K6_IMAGE=grafana/k6:2.4.0
EVENT_PORT=18082
GATEWAY_PORT=18080
WORK=$(mktemp -d)
PIDS=()

psql_q() { docker compose exec -T postgres psql -U app -v ON_ERROR_STOP=1 -qtA "$@"; }
cleanup() { for p in "${PIDS[@]:-}"; do [ -n "$p" ] && kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT

wait_healthy() {   # $1 = port
  for _ in $(seq 1 90); do
    curl -fs "http://localhost:$1/actuator/health" >/dev/null && return 0
    sleep 1
  done
  echo "service on $1 did not become healthy; logs in $WORK" >&2
  exit 1
}

echo "== build"
./mvnw -q -DskipTests package

echo "== database events_spike (recreated) with $EVENTS published events"
psql_q -d postgres -c "DROP DATABASE IF EXISTS events_spike" -c "CREATE DATABASE events_spike"
docker compose exec -T redis redis-cli -n 6 FLUSHDB >/dev/null
DB_URL=jdbc:postgresql://localhost:5432/events_spike SERVER_PORT=$EVENT_PORT SPRING_DATA_REDIS_DATABASE=6 \
  TICKET_EVENTS_ENABLED=false APP_OUTBOX_RELAY_ENABLED=false \
  java -jar event-service/target/event-service-0.1.0-SNAPSHOT.jar >"$WORK/event.log" 2>&1 &
PIDS+=($!)
wait_healthy $EVENT_PORT
psql_q -d events_spike <<SQL
INSERT INTO events (owner_id, title, description, city, starts_at, capacity, status, tags)
SELECT 1, 'Spike event ' || g, repeat('Description text. ', 20), 'City ' || (g % 20),
       now() + (g || ' minutes')::interval + interval '1 day', 100, 'PUBLISHED', ARRAY['tech']
  FROM generate_series(1, $EVENTS) g;
INSERT INTO event_seats (event_id, remaining) SELECT id, capacity FROM events;
SQL
FIRST=$(psql_q -d events_spike -c "SELECT min(id) FROM events")
LAST=$(psql_q -d events_spike -c "SELECT max(id) FROM events")

start_gateway() {   # $1 = rate, $2 = burst
  docker compose exec -T redis redis-cli -n 7 FLUSHDB >/dev/null
  SERVER_PORT=$GATEWAY_PORT REDIS_DATABASE=7 RATE_LIMIT_RATE=$1 RATE_LIMIT_BURST=$2 \
  EVENT_SERVICE_1_URL=http://localhost:$EVENT_PORT EVENT_SERVICE_2_URL=http://localhost:$EVENT_PORT \
    java -jar api-gateway/target/api-gateway-0.1.0-SNAPSHOT.jar >"$WORK/gateway-$1.log" 2>&1 &
  GATEWAY_PID=$!
  PIDS+=($GATEWAY_PID)
  wait_healthy $GATEWAY_PORT
  sleep 6   # the load balancer's first health check marks the instance up
}

run_k6() {   # $1 = summary file
  docker run --rm -i --add-host=host.docker.internal:host-gateway \
    -v "$PWD/scripts/bench:/bench:ro" -v "$WORK:/out" "$K6_IMAGE" run -q \
    -e GATEWAY_URL=http://host.docker.internal:$GATEWAY_PORT -e FIRST_ID="$FIRST" -e LAST_ID="$LAST" \
    -e NORMAL_RATE="$NORMAL_RATE" -e SPIKE_RATE="$SPIKE_RATE" -e OUT="/out/$1" /bench/spike-k6.js >/dev/null || true
}

report() {   # $1 = label, $2 = summary file
  jq -r --arg l "$1" '
    def n($k): (.metrics[$k].values.count // 0);
    def lat($k; $s): ((.metrics[$k].values[$s] // 0) * 10 | floor / 10);
    "\n### \($l)\n",
    "| Clients | Phase | 200 | 429 | 503 | error/timeout | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) |",
    "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|",
    (["calm","spike"][] as $p
      | "| normal | \($p) | \(n("outcomes{client:normal,phase:\($p),code:200}")) | \(n("outcomes{client:normal,phase:\($p),code:429}")) | \(n("outcomes{client:normal,phase:\($p),code:503}")) | \(n("outcomes{client:normal,phase:\($p),code:0}")) | \(lat("http_req_duration{client:normal,phase:\($p)}"; "med")) | \(lat("http_req_duration{client:normal,phase:\($p)}"; "p(95)")) | \(lat("http_req_duration{client:normal,phase:\($p)}"; "p(99)")) | \(lat("http_req_duration{client:normal,phase:\($p)}"; "max")) |"),
    "| abusive | spike | \(n("outcomes{client:abusive,phase:spike,code:200}")) | \(n("outcomes{client:abusive,phase:spike,code:429}")) | \(n("outcomes{client:abusive,phase:spike,code:503}")) | \(n("outcomes{client:abusive,phase:spike,code:0}")) | \(lat("http_req_duration{client:abusive}"; "med")) | \(lat("http_req_duration{client:abusive}"; "p(95)")) | \(lat("http_req_duration{client:abusive}"; "p(99)")) | \(lat("http_req_duration{client:abusive}"; "max")) |",
    "\nabusive 429s only: p50 \(lat("http_req_duration{client:abusive,status:429}"; "med")) ms, p99 \(lat("http_req_duration{client:abusive,status:429}"; "p(99)")) ms; k6 dropped iterations (could not send in time): \(n("dropped_iterations"))"
  ' "$2"
}

echo "normal: $NORMAL_RATE req/s from 200 clients for 60 s; spike: +$SPIKE_RATE req/s from 10 clients, seconds 20-40"
echo "GET /api/events/{random id among $EVENTS} through the gateway (cached detail reads)"
for setting in "on 20 40" "off 1000000 1000000"; do
  set -- $setting
  start_gateway "$2" "$3"
  run_k6 "warmup-$1.json"   # first pass warms JIT, pools and the detail cache; not reported
  docker compose exec -T redis redis-cli -n 7 FLUSHDB >/dev/null
  run_k6 "spike-$1.json"
  report "limits $1 (rate $2/s, burst $3 per client)" "$WORK/spike-$1.json"
  kill $GATEWAY_PID; wait $GATEWAY_PID 2>/dev/null || true
done
echo
echo "Logs and raw k6 summaries: $WORK"
