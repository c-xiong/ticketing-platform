# ADR 0011: Rate limiting, time limits and circuit breakers at the gateway

- **Status:** Accepted
- **Date:** 2026-12-06

## Context

Every client request enters through the API gateway (ADR 0006). Until now it routed and balanced
load, and nothing more. That leaves three gaps:

- **One client can take capacity from everyone else.** A script hammering event pages, or a bot
  retrying registration in a loop, is served like any user until the services slow down for
  all.
- **A slow or dead service holds the gateway's connections** until the client gives up. With no
  time limit, a hanging service turns into hanging clients, and their retries add load to the
  service that is already struggling.
- **Transient failures surface as errors** that an immediate second try would have avoided:
  a connection reset, or an instance that just went down before the health check noticed.

## Decisions

### Rate limiting: a token bucket in Redis, per user or per address

Spring Cloud Gateway's `RequestRateLimiter` with its `RedisRateLimiter` runs on every API route.
Each key has a bucket of `burstCapacity` tokens, refilled at `replenishRate` per second, and every
request takes one. An empty bucket means **429 immediately**, with `X-RateLimit-*` headers, and
the service never sees the request. The check is one Lua script in Redis, so all gateway
instances share the same buckets and the check-and-take is atomic.

| Route | Rate | Burst | Why |
|---|---|---|---|
| `POST /api/auth/login` | 1/s | 10 | password guessing, per address |
| `POST /api/events/*/registrations` | 2/s | 5 | the contended write; a person registers a few times, a bot hundreds |
| everything else under `/api` | 20/s | 40 | a page load is a handful of requests |

**Whose bucket:** a request with a token whose RS256 signature, issuer, audience and expiry
check out against user-service's public keys is counted as `user:<id>`. That's the same check the
services make, with the keys cached. Everything else is counted as `ip:<address>`, taken from
`X-Real-IP` as nginx sets it. The user id is never taken from an unverified token. Otherwise a
client could rotate fake ids to get a fresh bucket each time, or put someone else's id in a token
to use up their allowance. An invalid token isn't refused here; it is limited by address, and the
service then refuses it (401).

**If Redis is down,** the limiter lets requests through (Spring Cloud Gateway's behaviour) and the
gateway stays up. Its health check ignores Redis on purpose. Failing closed would turn a Redis
outage into a full outage.

### Circuit breaker and time limit per service (Resilience4j)

Each route goes through the `CircuitBreaker` filter, with one breaker per service:

- **Time limit 5 s.** A call that takes longer is abandoned and counts as a failure.
- **Opens** when half of the last 20 calls (at least 10) failed, or 80 % were slower than 2 s.
  While it is open, calls don't reach the service at all.
- **After 10 s** it lets 3 trial calls through (half-open). If they succeed it closes; if not, it
  opens again.
- **Failures are exceptions**: refused connections, timeouts, no healthy instance. A 5xx *answer*
  is not a failure, because a service that answers is up, and its own error body is more useful
  to the client than a generic one.
- **The fallback** (`/fallback/<service>`) is a 503 in the same problem+json format as every
  other error, with `Retry-After: 5`, and says whether the service was slow or has been failing.

### A bulkhead per service, whose rejections don't count against the service

Spring Cloud CircuitBreaker silently puts a Resilience4j **bulkhead** (a cap on concurrent calls)
in front of every breaker: by default 25 calls, with no waiting. The first spike test showed what
that does to a non-blocking gateway:

1. A few hundred requests per second through one route meant more than 25 in flight.
2. Calls over the cap failed instantly with `BulkheadFullException`.
3. The breaker counted those as **failures** of event-service, although event-service answered
   every call it received in milliseconds.
4. The breaker opened, and every client, including those well within their rate limit, got 503s
   for 10 s at a time, over and over. 95 % of normal clients' requests failed during the spike.

Now:

- The cap is 200 concurrent calls per service (`app.resilience.max-concurrent-calls`). It still
  stops one slow service from tying up all of the gateway's connections.
- The breaker **ignores** `BulkheadFullException`. A full bulkhead means "busy right now", not
  "broken". Those requests get the fallback 503 ("too many requests to it are in progress"), but
  they don't open the circuit for everyone. A test pins this down: with a cap of 2, ten parallel
  calls are partly shed and the breaker stays closed with no failures.

### Retry with backoff, for GET only

`GET` requests are retried at most twice, on 5xx answers and on I/O errors and timeouts, after 50
and then 100 ms. Nothing else is retried at the gateway: a `POST` that timed out may already have
taken effect. Registration and payment are idempotent in the services (unique constraints,
idempotency keys), but a gateway that retries writes would hide that from clients and multiply
load during an incident. The retry runs inside the circuit breaker, so a failing service still
opens it.

### What a client sees

| Situation | Answer |
|---|---|
| Over its rate limit | 429, at once (measured: see benchmarks.md) |
| Service down, or circuit open | 503 problem+json + Retry-After, at once |
| More than 200 calls to one service in flight | 503 problem+json + Retry-After, at once |
| Service slower than 5 s | 503 problem+json after 5 s |
| A GET that failed once and then worked | 200, a little later |

The frontend shows "Too many attempts, wait a few seconds" for a 429 on registration.

## Alternatives considered

- **Limiting in each service** (Bucket4j, Resilience4j `RateLimiter`, Guava `RateLimiter`).
  The limit would apply per instance, so the real limit grows with the instance count. And a
  refused request would still have travelled through the gateway into the service. The gateway
  sees every request first.
- **Fixed or sliding window counters.** A fixed window lets through up to twice the limit around
  a window boundary. A sliding window is smoother but doesn't distinguish a short burst from
  sustained load. A token bucket allows exactly the burst we choose and enforces the average
  rate.
- **A leaky bucket (queueing).** It smooths output to a constant rate, but makes clients wait
  instead of telling them at once. That's right for calling a rate-limited third-party API,
  wrong for a user-facing request.
- **Sentinel.** It has adaptive system protection and hot-parameter limits, but it is one more
  dashboard and rule store to run. Resilience4j is a library and is what Spring Cloud integrates.
- **Retrying with jitter.** Spring Cloud Gateway's retry backoff is exponential without random
  jitter. With only two retries, GET only, and inside a breaker, synchronised retry storms are
  bounded. A client-side retry would need jitter.
- **A virtual waiting room for on-sales** (users queue and are admitted at a fixed rate). It is
  the right tool for a single sale that draws far more people than seats. Today the Redis seat
  gate and the asynchronous queue (ADRs 0007 and 0008) absorb the burst behind the rate limit. A
  waiting room is the next step if a single event's demand outgrows that.

## Consequences

- Every API request costs one Redis round trip at the gateway. A request with a token also costs
  a signature check (the keys are cached).
- Limits are per gateway route and fixed in configuration (environment variables). Per-user
  tiers, such as higher limits for organizers, would need a custom rate limiter.
- `X-Real-IP` is trusted, so the gateway must only be reachable through nginx in a real
  deployment. In this repository's Compose file, port 8080 is published for development.
- Breaker state and calls are visible at `/actuator/circuitbreakers` and in the Prometheus
  metrics.
