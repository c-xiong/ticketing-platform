// 1000 users try to register for one event with 100 seats, all at the same moment.
//
// Run by scripts/bench/registration.sh, which starts the services and creates the event.
// Env: EVENT_URL, USER_URL, EVENT_ID, USERS (default 1000), PASSWORD, OUT (summary file),
//      MODE = register (default) or read: the same burst against GET /availability, a control
//      run that shows how fast the stack answers a request that takes no lock and writes nothing.
import http from 'k6/http'
import { check } from 'k6'
import { Counter } from 'k6/metrics'

const USERS = Number(__ENV.USERS || 1000)

// One counter per outcome, so the summary shows exactly what happened.
const registered = new Counter('outcome_registered')
const soldOut = new Counter('outcome_sold_out')
const busy = new Counter('outcome_busy')
const already = new Counter('outcome_already_registered')
const other = new Counter('outcome_other')

export const options = {
  setupTimeout: '300s',
  scenarios: {
    // Every virtual user (VU) sends exactly one request; all VUs start together: a burst.
    race: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '120s' },
  },
  summaryTrendStats: ['min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  // Not a pass/fail criterion: a threshold on a tagged metric makes k6 report the register
  // requests separately from the setup logins. (http_req_failed is not used: k6 counts every
  // 409 as failed, but SOLD_OUT is a correct answer here. Errors = outcome_other.)
  thresholds: { 'http_req_duration{name:burst}': ['max>=0'] },
}

/** Runs once before the burst: logs in every bench user (created by the shell script). */
export function setup() {
  const tokens = []
  for (let start = 1; start <= USERS; start += 50) {
    const batch = []
    for (let i = start; i < start + 50 && i <= USERS; i++) {
      batch.push(['POST', `${__ENV.USER_URL}/api/auth/login`,
        JSON.stringify({ email: `bench${i}@example.com`, password: __ENV.PASSWORD }),
        { headers: { 'Content-Type': 'application/json' }, tags: { name: 'setup-login' } }])
    }
    for (const res of http.batch(batch)) {
      if (res.status !== 200) throw new Error(`login failed: ${res.status} ${res.body}`)
      tokens.push(res.json('accessToken'))
    }
  }
  return { tokens }
}

export default function (data) {
  const params = {
    headers: { Authorization: `Bearer ${data.tokens[__VU - 1]}` },   // VU numbers start at 1: one user per VU
    tags: { name: 'burst' },
  }
  const eventUrl = `${__ENV.EVENT_URL}/api/events/${__ENV.EVENT_ID}`
  if (__ENV.MODE === 'read') {
    const res = http.get(`${eventUrl}/availability`, params)
    if (res.status !== 200) other.add(1)
    return
  }
  const res = http.post(`${eventUrl}/registrations`, null, params)
  const code = res.status === 409 ? res.json('code') : null
  if (res.status === 201 || res.status === 202) registered.add(1)   // 202 = seat held, row written by a consumer
  else if (code === 'SOLD_OUT') soldOut.add(1)
  else if (code === 'BUSY') busy.add(1)
  else if (code === 'ALREADY_REGISTERED') already.add(1)
  else other.add(1)
  check(res, { 'answered 201, 202 or 409': (r) => [201, 202, 409].includes(r.status) })
}

export function handleSummary(data) {
  return { [__ENV.OUT]: JSON.stringify(data, null, 2) }
}
