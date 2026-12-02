# ADR 0004: Registration and seat allocation

- **Status:** Accepted
- **Date:** 2026-12-02

## Context

An event has a fixed number of seats, and many users may try to register at the same moment. Two rules must hold under any concurrency: never more registrations than seats (no overselling), and at most one registration per user per event. The database (PostgreSQL, READ COMMITTED) is the only source of truth for now; the result also serves as the baseline for later Redis-based work.

The naive approach of reading the count, checking it in Java and then writing is broken: two transactions can both read "1 seat left" before either writes. `CheckThenActRaceIT` reproduces this deterministically: one seat, two registrations.

## Decisions

### The seat counter lives in its own table

`event_seats(event_id, remaining, version)` holds the number of free seats; `capacity` stays on `events`.

- Registering locks only this small row, so organizers editing an event and attendees registering don't block each other.
- `Event` is saved through JPA, which writes every column. A counter on `events` would be overwritten with a stale value on every organizer save, which is a lost update.
- Changing the capacity moves `remaining` by the same delta in one conditional statement (`… WHERE remaining + :delta >= 0`). Lowering capacity below the number of registrations is refused with 409.

**Rejected: a `remaining` column on `events`.** It would work if the column were excluded from JPA updates, but that relies on remembering a mapping detail, and it puts the hottest row and the most edited row in the same place.
**Rejected: no counter, `COUNT(*)` of registrations.** Counting is correct only while the event row is locked, and a conditional update has nothing to decrement.
**Cost:** two places to keep consistent (`capacity` and `remaining`), always written in the same transaction.

### One registration per user: a unique constraint

`UNIQUE (event_id, user_id)` on `registrations`. The service checks for an existing registration first, as a fast path that avoids taking a seat. That check alone is racy; the constraint is the guarantee. A duplicate insert fails, the transaction rolls back, and the seat taken a moment earlier is returned.

### Seat allocation: three strategies, conditional update by default

A `SeatAllocator` interface with three implementations, selected by `app.registration.strategy`:

| Strategy | How | Failure mode under contention |
|---|---|---|
| `conditional` (default) | `UPDATE event_seats SET remaining = remaining - 1 WHERE event_id = ? AND remaining > 0` | none: concurrent statements queue on the row lock, and PostgreSQL re-checks the condition against the latest committed row |
| `pessimistic` | `SELECT … FOR UPDATE`, then decrement | requests queue on the lock while holding a pooled connection |
| `optimistic` | read `remaining, version`; `UPDATE … WHERE version = ?`; retry up to 3 times | losers retry; after 3 attempts the request fails with `BUSY` even if seats are left |

All three are correct. Contention tests race 100 users for 20 seats over HTTP for each strategy and check that registrations + remaining = capacity. The conditional update is the default because it does the check and the write in one statement and one round trip, and it has no retry or give-up path.

**Rejected: a distributed lock (Redis).** The database row already serializes access to one event's seats. A lock in front of it would add a network hop and a failure mode (expiry while work is still running) without adding correctness.

### Conflicts carry a machine-readable code

409 responses include `code`: `SOLD_OUT`, `ALREADY_REGISTERED`, `REGISTRATION_NOT_OPEN` or `BUSY`. Clients and the load test tell outcomes apart without parsing messages.

## Consequences

- Baseline (see `docs/benchmarks.md`): 1000 users × 1 request for 100 seats on one laptop. Every strategy stays exactly correct, with p95 around 0.8–1.1 s. The strategies are within run-to-run noise at this load: the burst is limited by accepting 1000 connections at once (TCP SYN retransmits), not by the seat logic.
- Every attempt for one event serializes on one row. That's fine for normal events, but a very popular on-sale would make that row the bottleneck. The next step is to take seats in Redis atomically and write to PostgreSQL asynchronously, measured against this baseline.
- Cancelling a registration (giving a seat back) is not implemented yet. It belongs with the order lifecycle.
- A registration can race with the organizer cancelling the event: the status check is a plain read. The window is small and the outcome is a registration for a cancelled event, which the cancellation flow will have to handle anyway.
