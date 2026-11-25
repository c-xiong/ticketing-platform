# Ticketing Platform

An event registration and ticketing backend built for high-contention workloads: many users competing for a limited number of seats.

**Stack:** Java 21 · Spring Boot 4.2 · PostgreSQL 18 · Flyway · Testcontainers · GitHub Actions · React + Vite (TypeScript)

## Architecture (current)

```
Browser ──▶ Vite dev server (:5173, proxy)
              ├── /api/users, /api/auth ──▶ user-service  (:8081) ──▶ users_db
              └── /api/events           ──▶ event-service (:8082) ──▶ events_db
                                                         (one PostgreSQL instance locally)
```

| Module | Purpose |
|---|---|
| `common` | Shared web conventions: RFC 9457 `ProblemDetail` error responses, registered via Spring Boot auto-configuration |
| `user-service` | Users and authentication |
| `event-service` | Events: listing, detail, capacity |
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
docker compose up -d postgres    # only the database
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

## API errors

Every error response uses `application/problem+json` (RFC 9457):

```json
{ "type": "https://ticketing.example/problems/not-found", "title": "Resource not found",
  "status": 404, "detail": "Event 999 not found" }
```
