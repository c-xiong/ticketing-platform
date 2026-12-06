// Spike through the API gateway: steady traffic from many normal clients, and for 20 s a flood
// from a few abusive ones. Open model (arrival rate): requests keep coming whether or not the
// system keeps up, as they do on the internet.
//
// Run by scripts/bench/spike.sh. Env: GATEWAY_URL, FIRST_ID / LAST_ID (published event ids),
// NORMAL_RATE, SPIKE_RATE (requests/s), OUT (summary file).
// Clients are told apart by X-Real-IP, the header nginx sets in front of the gateway.
import http from 'k6/http'
import { Counter } from 'k6/metrics'

const FIRST = Number(__ENV.FIRST_ID)
const LAST = Number(__ENV.LAST_ID)
const SPIKE_START_S = 20
const SPIKE_END_S = 40

export const options = {
  scenarios: {
    normal: {
      executor: 'constant-arrival-rate', exec: 'normal',
      rate: Number(__ENV.NORMAL_RATE || 200), timeUnit: '1s', duration: '60s',
      preAllocatedVUs: 200, maxVUs: 2000,
    },
    abusive: {
      executor: 'constant-arrival-rate', exec: 'abusive', startTime: `${SPIKE_START_S}s`,
      rate: Number(__ENV.SPIKE_RATE || 3000), timeUnit: '1s', duration: `${SPIKE_END_S - SPIKE_START_S}s`,
      preAllocatedVUs: 1000, maxVUs: 4000,
    },
  },
  // Listing sub-metrics here makes k6 report them in the summary.
  thresholds: {
    'http_req_duration{client:normal,phase:spike}': [],
    'http_req_duration{client:normal,phase:calm}': [],
    'http_req_duration{client:abusive}': [],
    'http_req_duration{client:abusive,status:429}': [],
    ...Object.fromEntries(['normal', 'abusive'].flatMap((c) => ['calm', 'spike'].flatMap((p) =>
      ['200', '429', '503', '0'].map((code) => [`outcomes{client:${c},phase:${p},code:${code}}`, []])))),
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
}

const outcomes = new Counter('outcomes')

export function setup() {
  return { start: Date.now() }
}

function phase(data) {
  const s = (Date.now() - data.start) / 1000
  return s >= SPIKE_START_S && s < SPIKE_END_S ? 'spike' : 'calm'
}

function hit(client, address, data) {
  const p = phase(data)
  const id = FIRST + Math.floor(Math.random() * (LAST - FIRST + 1))
  const res = http.get(`${__ENV.GATEWAY_URL}/api/events/${id}`, {
    headers: { 'X-Real-IP': address },
    tags: { client, phase: p, name: 'event' },
    timeout: '10s',
  })
  outcomes.add(1, { client, phase: p, code: String(res.status) })
}

export function normal(data) {
  hit('normal', `10.1.${Math.floor(Math.random() * 200)}.1`, data)   // 200 clients, ~1 req/s each
}

export function abusive(data) {
  hit('abusive', `10.9.${Math.floor(Math.random() * 10)}.1`, data)    // 10 clients, ~SPIKE_RATE/10 each
}

export function handleSummary(data) {
  return { [__ENV.OUT]: JSON.stringify(data, null, 2) }
}
