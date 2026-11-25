# ADR 0003: Event search, ownership and concurrent edits

- **Status:** Accepted
- **Date:** 2026-11-25

## Context

Events need a lifecycle, per-organizer ownership, and a public listing that stays fast as the table grows, filtered by city, tag and date and paged indefinitely. Two organizers, or two browser tabs, may edit the same event at the same time.

## Decisions

### Lifecycle: cancel instead of delete

`DRAFT → PUBLISHED → CANCELLED` (a draft can also be cancelled). Transitions are methods on the entity, and the status has no setter, so illegal transitions are rejected with 409 wherever they are attempted. Only drafts can be deleted. Published events will be referenced by registrations and keep their history.

**Rejected: a `deleted_at` soft delete.** Every query would have to remember the filter, and it overlaps with the business meaning of `CANCELLED`.

### Ownership in two layers

Spring Security restricts write endpoints to `ORGANIZER`. The service then compares `owner_id` with the token's `sub`: 403 if they differ. Someone else's draft returns 404, so its existence isn't revealed. `owner_id` has no foreign key because users live in another service's database.

### Tags: `text[]` with a GIN index

There are no join tables. Filtering is `tags @> ARRAY[?]`, backed by a GIN index. Tags are normalized to lowercase.

**Rejected: `tags` + `event_tags` tables.** They're portable, but filtering needs joins and `DISTINCT`, which complicates keyset pagination. The array keeps the listing a single-table query.
**Cost:** PostgreSQL-specific.

### Keyset pagination on `(starts_at, id)`

The listing returns `nextCursor`, an opaque Base64Url encoding of the last row's `(starts_at, id)`. The next page is `WHERE (starts_at, id) > (…) ORDER BY starts_at, id`. `id` breaks ties so that no row is skipped or repeated. One extra row is fetched to detect the last page without `COUNT(*)`.

**Rejected: `OFFSET`.** On 100,000 rows a page at depth 50,000 took 16.7 ms with `OFFSET` versus 0.10 ms with keyset, both indexed (see `docs/benchmarks.md`).
**Cost:** no jumping to page N.

### Indexes shaped by the queries

Two partial B-tree indexes on published events: `(city, starts_at, id)` and `(starts_at, id)`. Equality columns come first, then the range and sort key. There's also a GIN index on `tags` and `(owner_id, starts_at)` for "my events". First-page searches went from 8–10 ms (sequential scan) to under 0.1 ms.

### Read path in SQL, write path in JPA

The listing is plain SQL through `JdbcClient`: array containment and row-value comparison aren't expressible in JPQL, and the statement is the one benchmarked with `EXPLAIN ANALYZE`. Only fixed fragments are concatenated; all values are bound parameters. Writes use JPA for entity invariants and `@Version`.

### Optimistic locking with an explicit version

Updates carry the `version` the client edited, and a mismatch returns 409. JPA's `@Version` makes the `UPDATE` conditional on the version, so a concurrent commit between read and write also yields 409. A test that fires two edits of the same version simultaneously gets exactly one 200 and one 409.

**Rejected: `SELECT … FOR UPDATE`.** Editing involves minutes of user think-time; row locks can't be held across HTTP requests.
**Alternative not chosen:** `ETag` / `If-Match` with 412. It's more standard HTTP, but adds header handling for no functional gain here.

## Consequences

- City matching is case-sensitive. An expression index on `lower(city)` would fix this.
- At the default READ COMMITTED isolation level, every read-modify-write needs explicit protection (a version check, a conditional update, or a row lock). That guides the registration design that follows.
