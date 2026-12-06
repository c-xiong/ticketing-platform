# Ticketing Platform

An event registration and ticketing backend built for high-contention workloads: many users competing for a limited number of seats.

**Stack:** Java 21 · Spring Boot 4.2 · Spring Security (JWT) · PostgreSQL 18 · Redis 8 · Flyway · Testcontainers · GitHub Actions · React + Vite (TypeScript)

## Architecture (current)

```
Browser ──▶ nginx (:3000, Docker) or Vite (:5173, dev)
              │ /api/**, /health/**
              ▼
          api-gateway (:8080)  routes by path; round-robin over healthy instances
              ├── /api/auth, /api/users, /.well-known ──▶ user-service (:8081) ──▶ users_db, Redis (refresh sessions)
              │                                            signs access tokens (RS256), publishes JWKS
              └── /api/events, /api/registrations   ──▶ event-service ×2 (:8082, :8083)
                                                         ├─▶ events_db (source of truth)
                                                         └─▶ Redis: read cache, job locks
```

event-service verifies tokens locally with user-service's cached public key. Every response carries `X-Served-By` with the instance that handled it.

| Module | Purpose |
|---|---|
| `common` | Shared conventions registered via Spring Boot auto-configuration: RFC 9457 `ProblemDetail` errors (including 401/403), JWT validation rules, `X-Served-By` |
| `api-gateway` | Spring Cloud Gateway: single entry point, path routing, load balancing with health checks |
| `user-service` | Registration, login, token issuing (RS256 + JWKS), rotating refresh tokens |
| `event-service` | Event lifecycle (draft → published → cancelled), ownership, optimistic locking, keyset-paginated search, cached reads, registration with limited seats, scheduled jobs under a distributed lock |
| `frontend` | React client |

Design decisions are recorded in [`docs/decisions/`](docs/decisions/). Performance results, with machine and test parameters, are in [`docs/benchmarks.md`](docs/benchmarks.md).

## Running locally

### Option A: everything in Docker (only Docker required)

```bash
docker compose up -d --build     # http://localhost:3000
docker compose down              # stop (add -v to wipe the database)
```

nginx serves the built frontend on port 3000 and proxies `/api/*` to the gateway, which spreads event requests over two event-service containers.

### Option B: services from the IDE, for development (JDK 21+, Node 22+)

```bash
docker compose up -d postgres redis   # only the infrastructure
```

In IntelliJ IDEA, open the repository root and run the shared configuration **All (IDE)** from `.run/`. It starts `UserService (dev)`, `EventService (dev)`, `ApiGateway` and `Frontend (vite dev)`. The app is then on http://localhost:5173. `EventService #2 (dev, :8083)` adds a second instance; the gateway uses whichever instances are healthy. Without the IDE:

```bash
./mvnw install -DskipTests                 # builds common into the local repo once
./mvnw -pl user-service spring-boot:run -Dspring-boot.run.profiles=dev
./mvnw -pl event-service spring-boot:run -Dspring-boot.run.profiles=dev   # dev = demo data
./mvnw -pl api-gateway spring-boot:run
cd frontend && npm install && npm run dev
```

Options A and B use the same ports (8080–8083), so stop one before starting the other.

Health checks through the gateway: `http://localhost:8080/health/user`, `http://localhost:8080/health/event`.

## API documentation

Each service publishes an OpenAPI 3 spec generated from its controllers:

| Service | Swagger UI | Spec |
|---|---|---|
| user-service | http://localhost:8081/swagger-ui.html | `/v3/api-docs` |
| event-service | http://localhost:8082/swagger-ui.html | `/v3/api-docs` |

[`http/`](http/) holds runnable request files for the IntelliJ IDEA HTTP Client. Select the `local` environment and run them in order: they chain values (for example, an id from a list response) and assert on status codes and bodies.

## Testing

```bash
./mvnw verify
```

Integration tests (`*IT`) start a real PostgreSQL and Redis in Docker through Testcontainers. CI runs the same command on every push to `main` and on every pull request.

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
- **Load test:** 1000 users registering for 100 seats at once: exactly 100 registrations every run with every strategy. The Redis gate cuts the median response from 591 ms to 28 ms; the p95 (≈ 1 s) stays bound by accepting 1000 connections at once on a laptop ([benchmarks](docs/benchmarks.md), [`scripts/bench/registration.sh`](scripts/bench/registration.sh), [ADR 0004](docs/decisions/0004-registration-and-seat-allocation.md)).

## API errors

Every error response uses `application/problem+json` (RFC 9457):

```json
{ "type": "https://ticketing.example/problems/not-found", "title": "Resource not found",
  "status": 404, "detail": "Event 999 not found" }
```
