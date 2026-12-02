# Ticketing Platform

An event registration and ticketing backend built for high-contention workloads: many users competing for a limited number of seats.

**Stack:** Java 21 · Spring Boot 4.2 · Spring Security (JWT) · PostgreSQL 18 · Redis 8 · Flyway · Testcontainers · GitHub Actions · React + Vite (TypeScript)

## Architecture (current)

```
Browser ──▶ Vite dev server (:5173, proxy)
              ├── /api/users, /api/auth ──▶ user-service  (:8081) ──▶ users_db, Redis (refresh sessions)
              │                               │ signs access tokens (RS256), publishes /.well-known/jwks.json
              │                               ▼ public keys
              └── /api/events           ──▶ event-service (:8082) ──▶ events_db
                                              verifies tokens locally with the cached public key
```

| Module | Purpose |
|---|---|
| `common` | Shared conventions registered via Spring Boot auto-configuration: RFC 9457 `ProblemDetail` errors (including 401/403), JWT validation rules |
| `user-service` | Registration, login, token issuing (RS256 + JWKS), rotating refresh tokens |
| `event-service` | Event lifecycle (draft → published → cancelled), ownership, optimistic locking, keyset-paginated search, registration with limited seats |
| `frontend` | React client |

Design decisions are recorded in [`docs/decisions/`](docs/decisions/). Performance results, with machine and test parameters, are in [`docs/benchmarks.md`](docs/benchmarks.md).

## Running locally

### Option A: everything in Docker (only Docker required)

```bash
docker compose up -d --build     # http://localhost:3000
docker compose down              # stop (add -v to wipe the database)
```

nginx serves the built frontend on port 3000 and proxies `/api/*` to the services by their Compose names.

### Option B: services from the IDE, for development (JDK 21+, Node 22+)

```bash
docker compose up -d postgres redis   # only the infrastructure
```

In IntelliJ IDEA, open the repository root and run the shared configuration **All (IDE)** from `.run/`. It starts `UserService (dev)`, `EventService (dev)` and `Frontend (vite dev)`. The app is then on http://localhost:5173. Without the IDE:

```bash
./mvnw install -DskipTests                 # builds common into the local repo once
./mvnw -pl user-service spring-boot:run -Dspring-boot.run.profiles=dev
./mvnw -pl event-service spring-boot:run -Dspring-boot.run.profiles=dev   # dev = demo data
cd frontend && npm install && npm run dev
```

Options A and B use the same ports (8081, 8082), so stop one before starting the other.

Health checks: `http://localhost:8081/actuator/health`, `http://localhost:8082/actuator/health`.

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

Integration tests (`*IT`) start a real PostgreSQL in Docker through Testcontainers. CI runs the same command on every push to `main` and on every pull request.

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

## Registration

- `POST /api/events/{id}/registrations` (any signed-in user) takes one seat; `GET /api/events/{id}/availability` shows free seats; `GET /api/registrations/mine` lists your registrations.
- **No overselling, one registration per user**, under any concurrency: seats are taken with a single conditional `UPDATE … WHERE remaining > 0`, and a unique constraint on `(event_id, user_id)` rejects duplicates. Conflicts return `409` with a `code`: `SOLD_OUT`, `ALREADY_REGISTERED`, `REGISTRATION_NOT_OPEN`.
- Pessimistic (`SELECT … FOR UPDATE`) and optimistic (version + retry) allocation are implemented for comparison, selectable with `REGISTRATION_STRATEGY`. Contention tests race 100 users for 20 seats with each one.
- **Load test:** 1000 users registering for 100 seats at once: exactly 100 registrations every run, p95 ≈ 0.8–1.1 s on a laptop ([benchmarks](docs/benchmarks.md), [`scripts/bench/registration.sh`](scripts/bench/registration.sh), [ADR 0004](docs/decisions/0004-registration-and-seat-allocation.md)).

## API errors

Every error response uses `application/problem+json` (RFC 9457):

```json
{ "type": "https://ticketing.example/problems/not-found", "title": "Resource not found",
  "status": 404, "detail": "Event 999 not found" }
```
