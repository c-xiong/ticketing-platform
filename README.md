# Ticketing Platform

An event ticketing backend built for the moment a popular event goes on sale: thousands of people trying to get the same few seats at once. It never oversells a seat or applies a payment twice, and it doesn't lose a payment, even when parts of the system fail.

## Features

- **Events:** organizers create, publish and cancel events. Anyone can search by city, tag and date, and see what's trending.
- **Registration:** limited seats, one per person. Concurrent requests never oversell.
- **Paid tickets:** a seat is held while the buyer pays. A signed payment webhook confirms it, and seats that aren't paid in time are released.
- **Notifications:** buyers get an email when a ticket is confirmed (simulated).
- **Accounts:** sign-up and login with JWT access tokens and rotating refresh tokens.

Under the hood:

- a Redis Lua seat gate and an asynchronous queue absorb on-sale bursts;
- services communicate through Kafka via a transactional outbox;
- read-heavy pages are cached in Redis;
- the gateway applies rate limits and circuit breakers;
- traces follow each purchase across every service.

## Architecture

```mermaid
flowchart LR
    client(["Browser / API client"]) --> gw["api-gateway<br/>routing · load balancing<br/>rate limits · circuit breakers"]

    gw --> us["user-service<br/>accounts, tokens"]
    gw --> es["event-service ×2<br/>events, search, registration"]
    gw --> ts["ticket-service<br/>orders, payments"]
    gw --> ns["notification-service<br/>emails"]

    us --> udb[("users_db")]
    es --> edb[("events_db")]
    ts --> tdb[("tickets_db")]
    ns --> ndb[("notifications_db")]

    gw -.-> redis[("Redis<br/>rate limits · sessions · cache<br/>seat gate · queue · locks")]
    us -.-> redis
    es -.-> redis

    es -- "registration-events" --> kafka{{"Kafka"}}
    kafka --> ts
    ts -- "ticket-events" --> kafka
    kafka --> es
    kafka --> ns
```

- **One database per service.** Services share data only through Kafka events. Each event is written to an outbox table in the same transaction as the change it announces, so neither one can be lost without the other.
- **Horizontally scalable.** event-service runs as two instances behind the gateway. Scheduled jobs take a Redis lock, so each run happens on only one instance.
- **Stateless auth.** user-service signs tokens with a private key. The other services verify them locally with the public key, so no request needs a call to user-service.
- **Observable.** Every service exports traces to Jaeger and metrics to Prometheus. A Grafana dashboard shows request rates, latency, errors, cache hit rate, Kafka lag and outbox backlog.

## Registration under load

When a sale opens, each layer turns most of the requests away cheaply before they reach the next one. PostgreSQL still enforces correctness on its own.

```mermaid
flowchart TD
    req["POST /api/events/:id/registrations"] --> rl{"Gateway<br/>token bucket per user"}
    rl -- "over the limit" --> r429["429 Too Many Requests"]
    rl --> gate{"Redis Lua script, atomic:<br/>seat left? already registered?"}
    gate -- "no" --> r409["409 SOLD_OUT / ALREADY_REGISTERED"]
    gate -- "seat taken + message queued" --> r202["202 Accepted"]
    gate --> queue[["Redis Stream → Kafka"]]
    queue --> consumer["Idempotent consumer"]
    consumer --> db[("PostgreSQL<br/>conditional UPDATE + UNIQUE(event, user)")]
    recon["Reconciliation job"] -. "repairs Redis from the database" .-> gate
```

The allocation strategy is configurable (`REGISTRATION_STRATEGY`). It can be a synchronous database update (conditional, pessimistic or optimistic locking), the Redis gate, or the asynchronous queue shown above.

## Buying a ticket

A paid purchase is a saga across three services, coordinated only by events:

```mermaid
sequenceDiagram
    autonumber
    actor B as Buyer
    participant E as event-service
    participant K as Kafka
    participant T as ticket-service
    participant P as Payment provider
    participant N as notification-service

    B->>E: register (through the gateway)
    E->>E: hold the seat (PENDING_PAYMENT)<br/>+ RegistrationHeld in outbox, one transaction
    E-->>B: 201 PENDING_PAYMENT
    E-)K: outbox relay publishes
    K-)T: RegistrationHeld
    T->>T: open order, 10 minutes to pay
    P->>T: webhook (HMAC-signed, Idempotency-Key)
    T->>T: order CONFIRMED<br/>+ TicketConfirmed in outbox
    T-)K: outbox relay publishes
    par
        K-)E: registration CONFIRMED
    and
        K-)N: send ticket email
    end
    Note over T,E: Not paid in time: OrderCancelled, and event-service releases the seat.<br/>Late, duplicate or wrong-amount payments are refunded.
```

Messages are delivered at least once, and every consumer ignores messages it has already processed, so each step takes effect only once.

## Tech stack

| | |
|---|---|
| Language, framework | Java 21, Spring Boot 4.2, Spring Cloud Gateway, Spring Security (OAuth2 resource server) |
| Data | PostgreSQL 18 (Flyway migrations), Redis 8 (Lua, Streams, sorted sets, HyperLogLog, Redisson) |
| Messaging | Kafka 4 (KRaft) |
| Resilience | Resilience4j: circuit breakers, time limits, bulkheads; Redis token-bucket rate limits |
| Observability | Micrometer, OpenTelemetry, Jaeger, Prometheus, Grafana; JSON logs with trace ids |
| Testing | JUnit 5, Testcontainers (real PostgreSQL, Redis and Kafka), k6 load tests |
| Frontend, delivery | React + TypeScript (Vite), nginx, Docker Compose, GitHub Actions |

## Getting started

Requires Docker.

```bash
docker compose up -d --build
```

| | |
|---|---|
| Web client | http://localhost:3000 |
| API gateway | http://localhost:8080 |
| API docs (Swagger UI) | `http://localhost:{8081,8082,8084,8085}/swagger-ui.html` |
| Grafana · Jaeger · Prometheus | http://localhost:3001 · http://localhost:16686 · http://localhost:9090 |

Demo accounts (password `password123`): `alice@example.com` (buyer) and `olivia@example.com` (organizer).

```bash
scripts/trace-demo.sh     # registers and pays for a ticket, then prints the traces
docker compose down       # stop; add -v to delete the data
```

## API overview

All requests go through the gateway. Errors use `application/problem+json` (RFC 9457).

| | |
|---|---|
| `POST /api/auth/register` · `login` · `refresh` · `logout` | Accounts and tokens |
| `GET /api/events?city=&tag=&from=&to=&cursor=` | Search published events (cursor pagination) |
| `GET /api/events/{id}` · `/api/events/trending` | Event details, most viewed in the last 24 h |
| `POST /api/events` · `PUT /{id}` · `POST /{id}/publish` · `/{id}/cancel` | Manage your events (organizer) |
| `POST /api/events/{id}/registrations` | Register or hold a seat |
| `GET /api/registrations/mine` · `/api/orders/mine` · `/api/notifications/mine` | Your registrations, orders, emails |
| `POST /api/payments/webhook` | Payment provider callback (signed) |

[`http/`](http/) has runnable request files for every flow (IntelliJ IDEA HTTP Client).

## Project structure

```
api-gateway/            Spring Cloud Gateway: routes, load balancing, rate limits, circuit breakers
user-service/           accounts, login, token issuing (RS256 + JWKS)
event-service/          events, search, caching, registration, statistics, scheduled jobs
ticket-service/         orders, payment webhook, order expiry
notification-service/   emails from ticket events
common/                 shared auto-configuration: errors, JWT rules, outbox and relay, event contracts
frontend/               React client
docker/, compose.yaml   images, Prometheus and Grafana configuration
http/, scripts/         request files, demo and load-test scripts
```

## Development

```bash
./mvnw verify      # unit and integration tests; Docker must be running (Testcontainers)
```

To run services from the IDE, start only the infrastructure with `docker compose up -d postgres create-databases redis kafka`, then use the shared run configurations in `.run/` (IntelliJ IDEA). The frontend dev server is `cd frontend && npm install && npm run dev`.
