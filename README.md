# Ticketing Platform

An event registration and ticketing backend built for high-contention workloads: many users competing for a limited number of seats.

**Stack:** Java 21 · Spring Boot 4.2 · Spring Cloud Gateway · Resilience4j · Spring Security (JWT) · PostgreSQL 18 · Redis 8 (Lua, Streams, Redisson) · Kafka 4 (KRaft) · Flyway · OpenTelemetry · Prometheus · Grafana · Jaeger · Testcontainers · k6 · GitHub Actions · React + Vite (TypeScript)

## Results at a glance

Measured on one laptop (Apple M2, 8 cores, 16 GB; services, databases and the load generator side by side). Setups, raw tables and caveats are in [`docs/benchmarks.md`](docs/benchmarks.md). Most results come from a single run or a median of three; treat them as orders of magnitude, not as capacity figures.

| Problem | What was done | Result |
|---|---|---|
| Event search over 100,000 events | Partial composite indexes, keyset pagination | First page **90–110× faster**; page at depth 50,000: **0.10 ms** keyset vs 16.7 ms `OFFSET` |
| Hot event pages | Redis cache-aside, with null caching, mutex rebuild and TTL jitter | **1.7×** throughput (6,142 → 10,437 req/s), p95 17.7 → 6.6 ms, **99.8 %** hit rate |
| 1,000 users, 100 seats, one instant | Conditional update → Redis Lua seat gate → asynchronous queue | **Exactly 100** registrations in every run. The gate rejects in one Redis call (p50 591 → 28 ms); the asynchronous path cuts p95 from 823 to **63 ms** |
| Kafka down for 2 minutes during a sale | Transactional outbox, idempotent consumers | **50 / 50** payments accepted; nothing lost or applied twice; backlog published ≈1 s after recovery |
| Unique visitors per event | HyperLogLog | 1 M visitors in **14 KB** (a set: 34 MB), −0.57 % error |
| 10 clients flood the API at 15× normal load | Token-bucket rate limits per user/address | **99.3 %** of other clients' requests still succeed (43 % without limits). The test also exposed a bulkhead/circuit-breaker cascade, which was fixed |
| "I paid and got no ticket" | OpenTelemetry through HTTP, Kafka and the outbox | One trace from the gateway to every consumer; JSON logs carry its id |

## Architecture

```
Browser ──▶ nginx (:3000, Docker) or Vite (:5173, dev)
              │ /api/**, /health/**
              ▼
          api-gateway (:8080)  routes by path; round-robin over healthy instances
              ├── /api/auth, /api/users, /.well-known ──▶ user-service (:8081) ──▶ users_db, Redis (refresh sessions)
              │                                            signs access tokens (RS256), publishes JWKS
              ├── /api/events, /api/registrations   ──▶ event-service ×2 (:8082, :8083)
              │                                          ├─▶ events_db (source of truth) + outbox
              │                                          └─▶ Redis: read cache, seat gate, registration stream, job locks
              ├── /api/orders, /api/payments        ──▶ ticket-service (:8084) ──▶ tickets_db: orders, payments, outbox
              └── /api/notifications                ──▶ notification-service (:8085) ──▶ notifications_db

Kafka (KRaft):  event-service ──registration-events──▶ ticket-service ──ticket-events──▶ event-service
                                                                                    └──▶ notification-service

Every service ──traces (OTLP)──▶ Jaeger (:16686)     Prometheus (:9090) ──scrapes /actuator/prometheus──▶ every service
                                                     Grafana (:3001) ──▶ Prometheus, Jaeger
```

Services verify tokens locally with user-service's cached public key. Every event-service response carries `X-Served-By` with the instance that handled it.

| Module | Purpose |
|---|---|
| `common` | Shared conventions registered via Spring Boot auto-configuration: RFC 9457 `ProblemDetail` errors (including 401/403), JWT validation rules, `X-Served-By`, the transactional outbox and its Kafka relay, dead-letter error handling, the event contracts |
| `api-gateway` | Spring Cloud Gateway: single entry point, path routing, load balancing with health checks, rate limits, circuit breakers |
| `user-service` | Registration, login, token issuing (RS256 + JWKS), rotating refresh tokens |
| `event-service` | Event lifecycle (draft → published → cancelled), ownership, optimistic locking, keyset-paginated search, cached reads, registration with limited seats, scheduled jobs under a distributed lock |
| `ticket-service` | Orders for paid events: state machine, payment window, HMAC-signed idempotent payment webhook, expiry scan, refunds |
| `notification-service` | Consumes order outcomes and sends (simulated) emails, once per message |
| `frontend` | React client |

Design decisions are summarised [below](#design-decisions) and recorded in [`docs/decisions/`](docs/decisions/). Performance results, with machine and test parameters, are in [`docs/benchmarks.md`](docs/benchmarks.md).

## Design decisions

Each one records the context, the options considered and the trade-offs:

| ADR | Decision |
|---|---|
| [0001](docs/decisions/0001-project-foundation.md) | Spring Boot 4.2, Maven modules, Flyway, Testcontainers instead of H2, a database per service, ProblemDetail errors |
| [0002](docs/decisions/0002-authentication.md) | RS256 access tokens checked locally via JWKS, rotating refresh tokens |
| [0003](docs/decisions/0003-event-search-and-concurrency-control.md) | Keyset pagination, indexes shaped by the queries, ownership checks, optimistic locking for edits |
| [0004](docs/decisions/0004-registration-and-seat-allocation.md) | Seat allocation: conditional update vs pessimistic vs optimistic locking |
| [0005](docs/decisions/0005-caching-event-reads.md) | Cache-aside for event reads: penetration, breakdown, avalanche |
| [0006](docs/decisions/0006-gateway-multiple-instances-and-job-locks.md) | Gateway, two instances, distributed locks for scheduled jobs |
| [0007](docs/decisions/0007-redis-seat-gate.md) | Redis Lua seat gate in front of the database, with reconciliation |
| [0008](docs/decisions/0008-asynchronous-registration-stream-and-kafka.md) | Asynchronous registration: Redis Stream, then Kafka with the stream as outbox |
| [0009](docs/decisions/0009-orders-payments-and-the-outbox.md) | Orders, signed idempotent payment webhook, transactional outbox, saga |
| [0010](docs/decisions/0010-view-statistics-in-redis.md) | Trending (sorted sets) and unique visitors (HyperLogLog) |
| [0011](docs/decisions/0011-rate-limiting-and-circuit-breaking.md) | Rate limits, time limits, circuit breakers and bulkheads at the gateway |
| [0012](docs/decisions/0012-observability.md) | Metrics, traces across the outbox and Kafka, structured logs |

## Running locally

### Option A: everything in Docker (only Docker required)

```bash
docker compose up -d --build     # http://localhost:3000
docker compose down              # stop (add -v to wipe the database)
```

nginx serves the built frontend on port 3000 and proxies `/api/*` to the gateway, which spreads event requests over two event-service containers. Also started: Grafana with the "Ticketing overview" dashboard on http://localhost:3001, Jaeger on http://localhost:16686, Prometheus on http://localhost:9090.

### Option B: services from the IDE, for development (JDK 21+, Node 22+)

```bash
docker compose up -d postgres create-databases redis kafka   # only the infrastructure
```

In IntelliJ IDEA, open the repository root and run the shared configuration **All (IDE)** from `.run/`. It starts `UserService (dev)`, `EventService (dev)`, `TicketService`, `NotificationService`, `ApiGateway` and `Frontend (vite dev)`. The app is then on http://localhost:5173. `EventService #2 (dev, :8083)` adds a second instance; the gateway uses whichever instances are healthy. Without the IDE:

```bash
./mvnw install -DskipTests                 # builds common into the local repo once
./mvnw -pl user-service spring-boot:run -Dspring-boot.run.profiles=dev
./mvnw -pl event-service spring-boot:run -Dspring-boot.run.profiles=dev   # dev = demo data
./mvnw -pl ticket-service spring-boot:run
./mvnw -pl notification-service spring-boot:run
./mvnw -pl api-gateway spring-boot:run
cd frontend && npm install && npm run dev
```

Options A and B use the same ports (8080–8085), so stop one before starting the other. To see traces from services run in the IDE, also start `jaeger` and set `TRACING_EXPORT_ENABLED=true`; they send to `localhost:4318`.

Health checks through the gateway: `http://localhost:8080/health/{user,event,ticket,notification}`.

`create-databases` adds any missing service database on every start (PostgreSQL's init scripts only run on an empty volume), so an existing volume picks up new services without `down -v`.

## API documentation

Each service publishes an OpenAPI 3 spec generated from its controllers:

| Service | Swagger UI | Spec |
|---|---|---|
| user-service | http://localhost:8081/swagger-ui.html | `/v3/api-docs` |
| event-service | http://localhost:8082/swagger-ui.html | `/v3/api-docs` |
| ticket-service | http://localhost:8084/swagger-ui.html | `/v3/api-docs` |
| notification-service | http://localhost:8085/swagger-ui.html | `/v3/api-docs` |

[`http/`](http/) holds runnable request files for the IntelliJ IDEA HTTP Client. Select the `local` environment and run them in order: they chain values (for example, an id from a list response) and assert on status codes and bodies.

## Testing

```bash
./mvnw verify
```

Integration tests (`*IT`) start a real PostgreSQL, Redis and Kafka in Docker through Testcontainers. CI runs the same command on every push to `main` and on every pull request.

## Authentication

- **Access token:** RS256-signed JWT, 15 minutes, sent as `Authorization: Bearer`. Only user-service holds the private key; other services verify with the public key from `/.well-known/jwks.json`, so no secret is shared.
- **Refresh token:** opaque random value, stored in Redis as a SHA-256 hash and rotated on every use. Presenting an already-used token revokes the whole session (reuse detection); rotation runs as one Lua script, so concurrent refreshes cannot both win.
- **Browser storage:** the access token stays in memory; the refresh token is only in an `HttpOnly; SameSite=Strict; Path=/api/auth` cookie.
- **Roles:** `USER`, `ORGANIZER`. Creating events requires `ORGANIZER`.
- **Dev profile:** demo accounts `alice@example.com` (USER) and `olivia@example.com` (ORGANIZER), password `password123`. The signing key is generated on first start under `~/.ticketing-dev/`; in production the service refuses to start without a provided key.

## Events

- **Lifecycle:** `DRAFT → PUBLISHED → CANCELLED`; only drafts can be deleted. Only the organizer who created an event can change it, and other users' drafts are invisible (404).
- **Search:** `GET /api/events?city=&tag=&from=&to=&size=&cursor=` returns `{ items, nextCursor }`. Keyset pagination on `(starts_at, id)`, backed by partial composite B-tree indexes and a GIN index on tags. On 100,000 rows, first pages take under 0.1 ms, and depth does not affect page time (see [benchmarks](docs/benchmarks.md)).
- **Concurrent edits:** updates send the `version` they were based on; a stale or concurrent edit gets `409` instead of silently overwriting (optimistic locking with `@Version`).

## Observability: metrics, traces, logs

- **Metrics:** every service exposes `/actuator/prometheus`; Prometheus scrapes them. The Grafana dashboard **Ticketing overview** (provisioned from [`docker/grafana`](docker/grafana)) shows requests/s and p99 per service (from histograms, so p99 is correct across instances), the 5xx share, the gateway's 429s and 503 fallbacks, the event-detail cache hit rate, Kafka consumer lag, the outbox backlog and open circuit breakers.
- **Traces:** OpenTelemetry (Spring Boot's starter, over Micrometer Observation), exported to Jaeger. The W3C `traceparent` travels through HTTP, Kafka record headers, and the **outbox table**: the row keeps the trace context of the request that wrote it, and the relay publishes it in that trace. So one paid registration is one trace, from the gateway through event-service, the outbox and Kafka to ticket-service.
- **Logs:** in Docker, JSON lines with `traceId` and `spanId`. Searching for a trace id finds that request's lines in every service.

```bash
docker compose up -d --build
scripts/trace-demo.sh      # registers and pays through the gateway, then prints both traces from Jaeger
```

```
== register: http://localhost:16686/trace/7394600d...
     0 ms  api-gateway           http post
     5 ms  api-gateway           evalsha                       <- rate limiter (Redis Lua)
    18 ms  event-service         http post /api/events/{eventId}/registrations
   298 ms  event-service         outbox publish RegistrationHeld   <- relay thread, same trace
   302 ms  event-service         registration-events send
   487 ms  ticket-service        registration-events process   <- order opened
```

Design and trade-offs: [ADR 0012](docs/decisions/0012-observability.md).

## Protection at the gateway: rate limits, time limits, circuit breakers

All of this happens at the API gateway, before a request reaches a service ([ADR 0011](docs/decisions/0011-rate-limiting-and-circuit-breaking.md)).

- **Rate limits.** There is a token bucket in Redis per user, taken only from a token whose signature the gateway has verified, or else per client address. The defaults are 20 requests/s with bursts of 40, registration 2/s (burst 5), and login 1/s per address (burst 10). Over the limit, the client gets `429` immediately with `X-RateLimit-*` headers. All gateway instances share the buckets. If Redis is down, requests are let through.
- **Time limit and circuit breaker per service** (Resilience4j). A call slower than 5 s is cut off. When half of a service's recent calls fail, its circuit opens for 10 s, and clients get an immediate `503` problem+json with `Retry-After` instead of waiting on a failing service.
- **Retry:** only `GET`s are retried, at most twice, with exponential backoff, inside the breaker. Writes are never retried by the gateway.

- **Bulkhead:** at most 200 calls in flight per service. Calls over that get a fast 503 without counting against the service's circuit.

In a k6 spike test, 10 clients added 15× the normal load for 20 s. With the limits on, **99.3 %** of the other clients' requests succeeded during the spike; with them off, **43 %** ([benchmarks](docs/benchmarks.md)). The first run of this test also found a cascade: Spring Cloud's implicit 25-call bulkhead counted its rejections as circuit-breaker failures, so the circuit opened for everyone. That is now fixed and covered by a test.

Breaker state is at `/actuator/circuitbreakers`. [`http/protection.http`](http/protection.http) shows each behaviour, and `scripts/bench/spike.sh` runs the spike test.

## Trending events and unique visitors

Every read of a published event's page is counted in Redis, in one pipelined round trip that never fails the read ([ADR 0010](docs/decisions/0010-view-statistics-in-redis.md)):

- **`GET /api/events/trending`**: the most viewed published events of the last 24 hours. Each hour has its own sorted set, and the ranking is their `ZUNIONSTORE`, reused for 30 s. Old views drop out of the window hour by hour, and their buckets expire.
- **`GET /api/events/{id}/stats`** (the owning organizer): views and unique visitors for today and the last 7 days. There is one HyperLogLog per event and day, and `PFCOUNT` over several days counts a returning visitor once.

Measured on Redis 8: a HyperLogLog stays at 14 KB from about 10,000 visitors on, while a set of a million visitor ids takes 34 MB. The estimate was within 0.6 % of the true count ([benchmarks](docs/benchmarks.md)).

## Paid events: orders, payments, outbox

An event can have a price (`priceCents`; fixed once published). Buying a seat is a saga across three services, coordinated only by Kafka events ([ADR 0009](docs/decisions/0009-orders-payments-and-the-outbox.md)):

1. **Seat held.** Registering for a paid event takes the seat as usual and stores the registration as `PENDING_PAYMENT`. `RegistrationHeld` is written to event-service's outbox in the same transaction.
2. **Order.** ticket-service opens a `PENDING_PAYMENT` order (one per registration, however often the message arrives), payable for 10 minutes from when the seat was taken.
3. **Payment.** The provider calls `POST /api/payments/webhook`. The body is HMAC-SHA256 signed and verified on the raw bytes in constant time; each `Idempotency-Key` takes effect once, even when retries race. The order row is locked, then:
   - paid in time → `CONFIRMED` + `TicketConfirmed`;
   - paid after the deadline, a second time, or with the wrong amount → refunded (`PaymentRefunded`).
   
   A late payment is never honoured: the seat may already be someone else's.
4. **Expiry.** A scan cancels overdue orders every 5 s (`FOR UPDATE SKIP LOCKED`, safe on several instances) and writes `OrderCancelled`. event-service then deletes the held registration and returns the seat to the database and the Redis gate. That is the compensating step.
5. **Notification.** notification-service consumes `ticket-events` in its own consumer group and sends each email once per message id. Purchases don't depend on it being up.

**Transactional outbox:** no service publishes to Kafka from a request or transaction. Messages are rows written with the business change; a relay (`common`) publishes them with `acks=all` and marks them only after the broker confirms. Tests show that:
- a confirmation made while Kafka is paused is published once Kafka is back;
- duplicate deliveries have no effect at any step;
- an unreadable message goes to `<topic>.DLT` without blocking the next one.

`POST /api/orders/{id}/pay` simulates the provider during development; [`http/orders.http`](http/orders.http) walks through the whole flow.

## Asynchronous registration (Redis Stream, Kafka)

With `REGISTRATION_STRATEGY=redis-stream` or `kafka` ([ADR 0008](docs/decisions/0008-asynchronous-registration-stream-and-kafka.md)), the database write leaves the request path:

- **One Lua script takes the seat and appends a message to a Redis stream**, so a seat never exists without its message or the other way round. The request gets `202 Accepted` with `Location: /api/events/{id}/registrations/me`, which reports `PENDING`, `REGISTERED`, `REJECTED` (with a reason) or `NONE`.
- **redis-stream:** a consumer group (one consumer per instance) writes the rows. Unacknowledged messages stay in the pending list and are claimed by another consumer after 30 s idle (`XPENDING` + `XCLAIM`). After 3 deliveries, or at once if invalid, a message goes to a dead-letter stream and its seat is returned.
- **kafka:** the stream is a transactional outbox. A relay publishes each entry to `registration-requests` (key = event id, `acks=all`) and acknowledges the entry only after the broker confirms, so there is no dual write and a Kafka outage only delays rows. A `@KafkaListener` writes them; failing records are retried twice, then go to `registration-requests.DLT`.
- **Idempotent consumers:** delivery is at-least-once; a redelivered message hits the `(event_id, user_id)` unique constraint and counts as done.
- Tests cover a crashed consumer's message being taken over, redelivery written once, poison messages dead-lettered without blocking others, and the full path through a real Kafka (Testcontainers).

## Caching

Event reads go through Redis ([ADR 0005](docs/decisions/0005-caching-event-reads.md)):

- **Detail (`GET /api/events/{id}`): cache-aside.** Writers update PostgreSQL, then delete the key after the transaction commits. Unknown ids are cached as an empty value for 2 minutes (penetration); a cold key is rebuilt by one request holding a short Redis mutex while the others wait briefly (breakdown); TTLs get ±20 % jitter (avalanche). If Redis fails, reads fall back to the database.
- **Homepage (`GET /api/events`, first page): logical expiry.** The entry never expires in Redis. Once stale it is still served while one background thread rebuilds it, so a popular key never sends a burst to the database.
- **Metrics:** `cache.gets{cache,result=hit|miss}`, `cache.stale`, `cache.errors` at `/actuator/metrics`.
- **Load test** (1000 events, 50 VUs, laptop): 99.8 % hit rate; detail reads 6.1k → 10.4k req/s with p95 17.7 → 6.6 ms; homepage 4.4k → 6.6k req/s ([benchmarks](docs/benchmarks.md), [`scripts/bench/event-read.sh`](scripts/bench/event-read.sh)).

## Multiple instances

- **Gateway:** Spring Cloud Gateway is the only entry point ([ADR 0006](docs/decisions/0006-gateway-multiple-instances-and-job-locks.md)). Instances are a static list health-checked every 5 s (`/actuator/health`); a stopped instance drops out of the rotation. No Eureka: Compose or Kubernetes DNS already resolves services.
- **Scheduled jobs run on one instance at a time** under a Redis lock. `JOB_LOCK` selects `jvm` (`synchronized`, shown failing across instances), `redis` (hand-written `SET NX PX` + compare-and-delete Lua) or `redisson` (default: watchdog renewal, reentrant). `ReminderJobAcrossInstancesIT` runs the reminder job on two simulated instances at once: duplicate reminders with `jvm`, exactly one per event with the Redis locks.
- **Registration needs no distributed lock:** the conditional update and the unique constraint hold across any number of instances.

## Registration

- `POST /api/events/{id}/registrations` (any signed-in user) takes one seat; `GET /api/events/{id}/availability` shows free seats; `GET /api/registrations/mine` lists your registrations.
- **No overselling, one registration per user**, under any concurrency: seats are taken with a single conditional `UPDATE … WHERE remaining > 0`, and a unique constraint on `(event_id, user_id)` rejects duplicates. Conflicts return `409` with a `code`: `SOLD_OUT`, `ALREADY_REGISTERED`, `REGISTRATION_NOT_OPEN`.
- Pessimistic (`SELECT … FOR UPDATE`) and optimistic (version + retry) allocation are implemented for comparison, selectable with `REGISTRATION_STRATEGY`. Contention tests race 100 users for 20 seats with each one.
- **Redis seat gate** (`REGISTRATION_STRATEGY=redis`, [ADR 0007](docs/decisions/0007-redis-seat-gate.md)): one Lua script checks stock and the user and takes the seat atomically, so only as many requests as there are seats reach PostgreSQL, which still enforces the conditional update and the unique constraint. A database refusal is compensated in Redis right away; a reconciliation job (every 30 s, under the job lock) reloads any event whose Redis state disagrees with the database twice in a row. Registration ids come from a Redis counter (`seconds << 32 | daily sequence`).
- **Load test:** 1000 users registering for 100 seats at once: exactly 100 registrations every run with every strategy. The Redis gate cuts the median response from 591 ms to 28 ms; taking the database write off the request (asynchronous strategy) also cuts the p95 from 823 ms to 63 ms ([benchmarks](docs/benchmarks.md), [`scripts/bench/registration.sh`](scripts/bench/registration.sh), [ADR 0004](docs/decisions/0004-registration-and-seat-allocation.md)).

## API errors

Every error response uses `application/problem+json` (RFC 9457):

```json
{ "type": "https://ticketing.example/problems/not-found", "title": "Resource not found",
  "status": 404, "detail": "Event 999 not found" }
```
