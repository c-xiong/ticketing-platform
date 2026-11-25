# ADR 0001: Project foundation

- **Status:** Accepted
- **Date:** 2026-11-25

## Context

The platform needs a base that later work (authentication, contention-heavy booking, caching, messaging) can build on: a build layout, schema management, error format, and a test setup that behaves like production.

## Decisions

### Spring Boot 4.2 instead of 3.x

Open-source support for the 3.x line has ended. Boot 4.2.0 is the current stable release, and Spring Cloud 2026.0.0 (needed later for the gateway) is built against it.
**Cost:** Boot 4 renamed and split starters (`spring-boot-starter-webmvc`, `spring-boot-starter-flyway`) and moved to Testcontainers 2, so many older online examples no longer compile unchanged.

### Maven multi-module repository

One repository, one parent POM: `common`, `user-service`, `event-service`. Shared versions live in one place, and one `./mvnw verify` builds and tests everything.
**Cost:** services are released together. That is acceptable at this size. Splitting repositories only pays off once teams deploy independently.

### Flyway migrations, Hibernate `ddl-auto=validate`

The schema is versioned SQL (`V1__...`) that is reviewed and applied in the same order everywhere. Hibernate only checks that entities match the schema.
**Rejected:** `ddl-auto=update`. It cannot rename or drop columns safely, cannot migrate data, and leaves no history of what changed.

### Testcontainers instead of H2

Integration tests run against the same `postgres:18-alpine` image as local development. H2 differs from PostgreSQL in SQL dialect, locking and isolation behaviour, which matter for the contention work that comes later.
**Cost:** tests need Docker and take a few seconds to start a container.

### Database per service, one instance locally

Each service owns its database (`users_db`, `events_db`) and never reads another service's tables. Locally both databases live in one PostgreSQL container to save resources.

### No service registry

There is no Eureka. Services find each other by DNS name (Docker Compose service names now, Kubernetes Services later). Eureka is in maintenance mode, and the platform already provides discovery.

### RFC 9457 `ProblemDetail` for all errors

A shared `@RestControllerAdvice` in `common` is registered through Spring Boot auto-configuration (`AutoConfiguration.imports`), so every service returns the same error shape without component-scanning a shared package.

## Consequences

- `./mvnw verify` is the single quality gate, both locally and in CI (push to `main` and every pull request).
- Schema changes always mean a new migration file. Editing an applied migration breaks Flyway's checksum validation.
