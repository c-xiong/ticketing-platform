// Steady read load on event-service, run once with the Redis cache off and once with it on.
//
// Run by scripts/bench/event-read.sh, which seeds the events and starts the service.
// Env: EVENT_URL, FIRST_ID / LAST_ID (range of published event ids), VUS, DURATION,
//      MODE = detail (GET /api/events/{random id}) or homepage (GET /api/events), OUT (summary file).
import http from 'k6/http'
import { check } from 'k6'

const FIRST = Number(__ENV.FIRST_ID)
const LAST = Number(__ENV.LAST_ID)

export const options = {
  scenarios: {
    // A fixed number of users, each sending the next request as soon as the previous one is answered
    // (closed model): the request rate shows how fast the service answers, not how fast k6 sends.
    read: { executor: 'constant-vus', vus: Number(__ENV.VUS || 50), duration: __ENV.DURATION || '30s' },
  },
  summaryTrendStats: ['min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
}

export default function () {
  const url = __ENV.MODE === 'homepage'
    ? `${__ENV.EVENT_URL}/api/events`
    : `${__ENV.EVENT_URL}/api/events/${FIRST + Math.floor(Math.random() * (LAST - FIRST + 1))}`
  const res = http.get(url, { tags: { name: __ENV.MODE } })
  check(res, { 'status 200': (r) => r.status === 200 })
}

export function handleSummary(data) {
  return { [__ENV.OUT]: JSON.stringify(data, null, 2) }
}
