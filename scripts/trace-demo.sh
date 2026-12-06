#!/usr/bin/env bash
# Follows one paid registration through the whole system and prints its traces from Jaeger.
#
#   docker compose up -d --build      # the whole stack, with Jaeger
#   scripts/trace-demo.sh
#
# Each step sends a W3C traceparent header with a trace id chosen here, so the trace can be looked
# up afterwards (the gateway continues an incoming trace; without the header it would start one).
# Trace 1: register -> gateway -> event-service -> outbox -> Kafka -> ticket-service opens the order.
# Trace 2: payment webhook -> ticket-service -> outbox -> Kafka -> event-service + notification-service.
set -euo pipefail

GATEWAY=${GATEWAY:-http://localhost:8080}
JAEGER=${JAEGER:-http://localhost:16686}
SECRET=${WEBHOOK_SECRET:-dev-only-webhook-secret-change-me}

new_trace() { openssl rand -hex 16; }
new_span() { openssl rand -hex 8; }
login() {
  curl -fsS "$GATEWAY/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"$1\",\"password\":\"password123\"}" | jq -r .accessToken
}

ORGANIZER=$(login olivia@example.com)
USER=$(login alice@example.com)

EVENT=$(curl -fsS "$GATEWAY/api/events" -H "Authorization: Bearer $ORGANIZER" -H 'Content-Type: application/json' \
  -d '{"title":"Traced Concert","description":"trace demo","city":"Zurich","startsAt":"2027-09-01T19:00:00Z",
       "capacity":10,"tags":["demo"],"priceCents":4000}' | jq -r .id)
curl -fsS -X POST "$GATEWAY/api/events/$EVENT/publish" -H "Authorization: Bearer $ORGANIZER" > /dev/null
echo "paid event $EVENT published"

TRACE1=$(new_trace)
REG=$(curl -fsS -X POST "$GATEWAY/api/events/$EVENT/registrations" -H "Authorization: Bearer $USER" \
  -H "traceparent: 00-$TRACE1-$(new_span)-01" | jq -r .id)
echo "registration $REG held (trace $TRACE1)"

ORDER=""
for _ in $(seq 1 40); do
  ORDER=$(curl -fsS "$GATEWAY/api/orders/mine" -H "Authorization: Bearer $USER" \
    | jq -r --argjson r "$REG" '.[] | select(.registrationId == $r) | .id')
  [ -n "$ORDER" ] && break
  sleep 0.5
done
[ -n "$ORDER" ] || { echo "no order for registration $REG"; exit 1; }
echo "order $ORDER opened by ticket-service"

TRACE2=$(new_trace)
BODY="{\"orderId\":$ORDER,\"paymentId\":\"pay_trace_$RANDOM\",\"amountCents\":4000,\"currency\":\"CHF\",\"status\":\"SUCCEEDED\"}"
SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac "$SECRET" | awk '{print $NF}')
curl -fsS "$GATEWAY/api/payments/webhook" -H 'Content-Type: application/json' -H "X-Signature: sha256=$SIG" \
  -H "Idempotency-Key: evt_$RANDOM$RANDOM" -H "traceparent: 00-$TRACE2-$(new_span)-01" -d "$BODY" | jq -c .
echo "paid (trace $TRACE2)"

sleep 8   # services export spans in batches (every 5 s)

show() {
  echo
  echo "== $1: $JAEGER/trace/$2"
  curl -fsS "$JAEGER/api/traces/$2" | jq -r '
    .data[0] as $t
    | ($t.spans | map(.startTime) | min) as $t0
    | $t.spans | sort_by(.startTime)[]
    | "\(((.startTime - $t0) / 1000) | floor | tostring | (" " * (6 - length)) + .) ms  \($t.processes[.processID].serviceName | . + (" " * (22 - length)))\(.operationName)"'
}
show "register" "$TRACE1"
show "pay" "$TRACE2"
