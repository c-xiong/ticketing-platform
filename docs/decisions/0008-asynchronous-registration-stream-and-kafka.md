# ADR 0008: Asynchronous registration through a Redis stream and Kafka

- **Status:** Accepted
- **Date:** 2026-12-06

## Context

With the Redis seat gate (ADR 0007), only the winners reach PostgreSQL, but each of them still waits for its transaction before getting an answer. In a sale, the user needs to know quickly whether they got a seat; whether the row is written now or a second later matters less. The seat decision is already made atomically in Redis, so the database write can move off the request path.

Moving it to a queue raises the usual questions: what if the message is lost, delivered twice, or can never be processed? And with Kafka, how do the Redis seat and the Kafka message stay consistent, given that they live in two systems?

## Decisions

### The Lua script takes the seat and enqueues the message in one step

Two new strategies, `redis-stream` and `kafka`, share one script: the checks and `DECR`/`SADD` of ADR 0007, then `XADD stream:registrations * eventId … userId …`. The seat and its message are created together or not at all, because Redis runs the script without interleaving.

The request is answered with **202 Accepted**, `{ "status": "PENDING" }` and `Location: /api/events/{id}/registrations/me`. That endpoint reports `REGISTERED` (row exists), `PENDING` (seat held in Redis, row not yet written), `REJECTED` with a reason, or `NONE`.

### redis-stream: a consumer group writes the database

Every instance is one consumer in the group `registration-writers`:

- `XREADGROUP … >` reads new messages; each goes to exactly one consumer.
- A handled message is acknowledged and deleted (`XACK` + `XDEL`), because the stream is a queue here, not a log.
- A failed message stays in the Pending Entries List. Every 10 s, each consumer looks with `XPENDING` for messages idle for over 30 s (their consumer crashed, or handling failed) and takes them over with `XCLAIM`.
- **Dead letters:** after 3 deliveries, or at once for a message that can never be valid, the message is copied to `stream:registrations:dead` with the reason, acknowledged, and its seat is given back in Redis.

**Rejected: an in-JVM `BlockingQueue`.** A crash or restart loses every accepted registration still in memory.
**Rejected: Spring's `StreamMessageListenerContainer`.** It works, but it hides the PEL handling that this design depends on; the hand-written consumer is about 150 lines.

### Idempotent writes: the unique constraint, plus a business outcome for refusals

Delivery is at-least-once, so the same message can arrive twice (a consumer wrote the row and crashed before `XACK`; the relay below sent it twice). `RegistrationWriter` relies on the `UNIQUE (event_id, user_id)` constraint: a second write fails, and it counts as done (`already_written`). No separate processed-messages table is needed because the business key already identifies the message.

Business refusals (sold out in the database, event cancelled while the message waited, event deleted) are final, not retried: the seat is corrected in Redis (as in ADR 0007's compensation) and the reason is stored for the status endpoint in a hash with a 1-day TTL. Only technical failures, such as the database being unavailable, are retried.

### kafka: the stream is the outbox, a relay moves it to Kafka

The tempting design (Lua in Redis, then `kafkaTemplate.send` from the request) has a **dual write**: two systems written one after the other. A crash between them leaves a seat taken with no message, and the user stays PENDING forever. Sending first and reserving second has the opposite problem.

Instead, `kafka` keeps the atomic Lua + `XADD`, and the stream consumer's handler becomes a **relay**: it sends the message to the `registration-requests` topic, waits for the broker's acknowledgement (`acks=all`), then acknowledges the stream entry. This is the transactional outbox pattern, with the Redis stream as the outbox table.

- **At-least-once:** a crash after Kafka's ack but before `XACK` sends the message again; the idempotent writer absorbs the duplicate.
- **Kafka down:** the relay retries indefinitely (no dead-lettering for the relay, only for invalid entries), and messages accumulate in the stream until Kafka is back. Registration keeps working: requests are still answered from Redis.
- **Key = event id:** all messages of one event go to the same partition (3 partitions), so one listener thread writes them and threads don't contend for the same seat row.
- **Ordering** is per partition only. A retried relay message can overtake later ones; that is harmless because each registration is independent and the seat was already decided by Lua.

### Kafka consumer: retries, then a dead-letter topic

`@KafkaListener` (group `registration-writer`, 3 threads) parses the message and calls the same `RegistrationWriter`. Offsets are committed after the listener returns. A `DefaultErrorHandler` retries a failing record twice, 500 ms apart, then publishes it to `registration-requests.DLT` (same partition number, exception details in the headers) and moves on. An unreadable record is not retried (`InvalidMessageException` is not retryable) and goes to the DLT at once.

**Rejected: `@RetryableTopic` (non-blocking retries through retry topics).** It doesn't block the partition while retrying, but it gives up ordering and adds topics; two quick in-place retries are enough here.

### Reconciliation with a queue in front of the database

While messages wait in the stream, Redis is legitimately ahead of the database. The reconciliation job (ADR 0007) now only marks mismatches as suspect while the stream is non-empty, and repairs only when it is drained. With Kafka, messages already relayed but not yet consumed are invisible to this check; a repair in that window is still safe, because the database rejects anything Redis wrongly admits, and the next run corrects the counter again.

## Comparison

| | redis-stream | kafka |
|---|---|---|
| Atomic seat + message | yes (one Lua script) | yes (same script; the relay adds at-least-once delivery to Kafka) |
| Durability | Redis persistence (AOF `everysec` can lose about 1 s) | Kafka log, replicated in production |
| Moving parts | Redis only | Redis + relay + Kafka |
| Replay, other consumers | limited by Redis memory | retention, many consumer groups |
| Fits when | one service, Redis already there | events other services need (notifications, analytics) |

## Consequences

- `POST /registrations` returns 202 under these strategies; clients poll `/registrations/me` (the bundled frontend shows "Seat reserved ✓ (confirming…)").
- Tests: `RedisStreamRegistrationIT` (202 then row; a crashed consumer's message taken over from the PEL; a redelivered message written once; a poison message dead-lettered at once; a failing message retried 3 times, then dead-lettered with its seat returned; a registration queued before a cancellation rejected; 100 users for 20 seats → exactly 20 rows). `KafkaRegistrationIT` (end to end through Kafka; a duplicate record written once; a poison record in the DLT while later records are processed).
- Docker Compose now runs a single-node Kafka (KRaft). `REGISTRATION_STRATEGY` selects the strategy for both event-service containers.
- Metrics: `registrations.queue.processed{outcome=written|already_written|rejected}`, `registrations.queue.dead`.
