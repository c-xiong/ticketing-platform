# ADR 0009: Orders, payments and the transactional outbox

- **Status:** Accepted
- **Date:** 2026-12-06

## Context

Events can now have a price. Taking a seat for a paid event isn't the end of the purchase: the
user has to pay within a time limit, and if they don't, the seat must become available again.
Payment confirmations come from an external provider, which calls a webhook and retries it until it
gets a 2xx, so the same notification can arrive several times, late, or concurrently with the
order's expiry. The user should also be told the outcome by email.

Orders get their own service and database. Its state changes don't belong to the event catalogue,
and it has to keep working, and keep its data, independently. That makes the purchase span three
services and three databases, with no transaction across them.

## Decisions

### ticket-service owns orders, with an explicit state machine

```
PENDING_PAYMENT ──paid in time──▶ CONFIRMED
       └────── deadline passed ──▶ CANCELLED
```

`OrderStatus` allows only these transitions; CONFIRMED and CANCELLED are final. Every change is a
conditional update, `UPDATE orders … WHERE id = ? AND status = <from>`. An illegal transition is
refused in code, and a transition that lost a race (another transaction changed the order first)
updates 0 rows instead of overwriting.

### The purchase is a choreographed saga; releasing the seat is the compensation

1. **event-service**: registering for a paid event takes the seat as before, stores the
   registration as `PENDING_PAYMENT` and, in the same transaction, writes `RegistrationHeld` to its
   outbox. Topic `registration-events`.
2. **ticket-service** opens an order for it (`UNIQUE (registration_id)`: a redelivery creates
   nothing). The payment window is 10 minutes from when the seat was taken, not from when the
   message arrived, so a slow queue never lengthens a hold.
3. A payment confirms the order: `TicketConfirmed` (topic `ticket-events`). event-service marks the
   registration `CONFIRMED`; notification-service sends the email.
4. The deadline passes: `OrderCancelled`. event-service deletes the held registration and gives the
   seat back, in the database and in the Redis gate. This is the compensating step.

The services only react to each other's events; there is no orchestrator. Each local step is
idempotent and guarded by state. "Confirm" only changes a `PENDING_PAYMENT` registration, and
"release" only deletes one, so a redelivered message has no effect, and a cancel that arrives after
a confirm doesn't remove a paid seat.

### The transactional outbox, in every service that publishes

A service never publishes to Kafka in its request or transaction. It inserts the message into its
`outbox` table in the transaction of the change it announces. The row commits exactly when the
change does: no "saved but not announced", no "announced but rolled back".

The relay (`common`'s `OutboxRelay`, a background thread in each instance) runs every 500 ms:

- Locks up to 100 unpublished rows with `FOR UPDATE SKIP LOCKED`, so several instances share the
  work without sending the same row at the same time.
- Sends them with `acks=all` and waits for the acknowledgements.
- Marks as published only the rows up to the first failure, so a later message of a key isn't
  marked while an earlier one is pending.
- Rows are ordered by an identity column. Rows written in one transaction share `created_at`, and
  their UUIDs are random.

While Kafka is down, sends fail within seconds (`max.block.ms`, `delivery.timeout.ms`), nothing is
marked, and the rows go out when Kafka is back. Delivery is at-least-once: a crash between sending
and marking sends again. Every message carries a `messageId` header (the outbox row id), and every
consumer is idempotent.

Messages are keyed by registration id, so all messages about one purchase are in one partition and
consumed in order. Every service declares, with the same partition count, the topics it produces
to *and* the ones it consumes, and consumers don't auto-create topics. Without this, a consumer
that starts first gets a one-partition topic from the broker. Raising the count later is noticed by
running consumers only at their next metadata refresh, up to five minutes, and it moves keys to
other partitions. That happened in the first end-to-end run.

### Payment webhook: signed, idempotent, always answered

`POST /api/payments/webhook` has no user token. The provider signs the raw body with HMAC-SHA256
and a shared secret (`X-Signature: sha256=<hex>`). It is checked on the exact bytes, with a
constant-time comparison, before anything is parsed. A missing or wrong signature, or a changed
body, gets 401.

Each notification carries an `Idempotency-Key`. In one transaction:

1. **Claim the key.** `INSERT … ON CONFLICT (idempotency_key) DO NOTHING`. A concurrent duplicate
   waits on the unique index and then finds the key taken. A repeat returns the stored outcome with
   `replayed: true` and has no effect.
2. **Lock the order** (`SELECT … FOR UPDATE`). The expiry scan skips locked rows; a second payment
   waits.
3. **Decide:**

| Order state when the payment arrives | Outcome | Messages |
|---|---|---|
| `PENDING_PAYMENT`, before the deadline | `CONFIRMED` | TicketConfirmed |
| `PENDING_PAYMENT`, deadline passed (scan not run yet) | cancel, `REFUNDED_ORDER_EXPIRED` | OrderCancelled, PaymentRefunded |
| `CANCELLED` | `REFUNDED_ORDER_EXPIRED` | PaymentRefunded |
| `CONFIRMED` (a second payment) | `REFUNDED_ALREADY_PAID` | PaymentRefunded |
| amount or currency differs | `REFUNDED_AMOUNT_MISMATCH` | PaymentRefunded |
| provider reports failure | `PAYMENT_FAILED` (order unchanged, can still be paid) | none |
| unknown order | `UNKNOWN_ORDER` (recorded for follow-up) | none |

**A payment after expiry is refunded, not honoured.** By then the seat may belong to someone else.
Re-taking it would mean overselling, or a payment that sometimes buys a ticket and sometimes not.
The deadline is the order's `expires_at`, not the moment the scan happens to run. All outcomes are
answered 200, because the provider would otherwise keep retrying a decision that won't change.
The refund itself is a message (`PaymentRefunded`). A real integration would call the provider's
refund API from a consumer of it, so that the call is retried and not lost in a crash.

`POST /api/orders/{id}/pay` (development only, `app.payments.simulator-enabled`) plays the
provider: it signs a notification and sends it through the same code path.

### Expiry: a scan with SKIP LOCKED, not a delay queue

Every 5 s, each ticket-service instance runs:

```sql
UPDATE orders SET status = 'CANCELLED', cancel_reason = 'PAYMENT_TIMEOUT'
 WHERE id IN (SELECT id FROM orders WHERE status = 'PENDING_PAYMENT' AND expires_at <= now()
              ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED)
RETURNING …
```

It runs in batches of 100, writing an `OrderCancelled` per order in the same transaction. A
partial index on pending orders keeps the scan as small as the number of open orders. `SKIP
LOCKED` lets instances run it concurrently without a distributed lock. An order is cancelled at
most one interval (5 s) after its deadline.

### notification-service: an independent consumer

It reads `ticket-events` in its own consumer group. If it's down, purchases still work, and the
emails go out when it returns; Kafka keeps the messages and the group's offsets. Calling it
synchronously would make every confirmation depend on it, and slow or fail with it. Deduplication
is by `messageId` (`UNIQUE` in `notifications`): the row is claimed before sending. A crash after
the email went out and before the commit can still send it twice. Email can't join a database
transaction, so at-least-once is the honest guarantee there.

## Alternatives considered

- **Publishing to Kafka after commit** (`@TransactionalEventListener(AFTER_COMMIT)`, or `send` after
  the transaction). A crash or a Kafka outage between commit and send loses the message for good.
  The outbox costs a table and a relay, and in exchange nothing is lost.
- **Publishing inside the transaction.** If the transaction rolls back after the send, consumers
  act on something that never happened. Kafka transactions don't include PostgreSQL.
- **2PC/XA across the databases and Kafka.** Blocking, a coordinator to run, poor support for
  Kafka, and every participant has to be up for anything to commit. A saga accepts brief
  inconsistency (a registration is PENDING_PAYMENT for a moment after the order was paid) in
  exchange for independent services.
- **TCC** (try/confirm/cancel). The seat is already "reserved" by the PENDING_PAYMENT registration,
  which is the Try. Payment comes from outside and can't be driven by a coordinator.
- **CDC** (Debezium reading the WAL into Kafka). No relay code, but one more system to run. The
  outbox table would stay; only the relay would change.
- **A Redis ZSET delay queue, or Redisson's delayed queue, for expiry.** Exact timing, but the
  deadline would then live in two places (Redis and the order row) that can disagree after a
  crash. The scan reads the source of truth, and seconds of delay are acceptable for releasing a
  seat.
- **Honouring a late payment if a seat is still free.** It makes the outcome depend on timing that
  the user can't see. Refusing late payments is predictable; the user can register again.
- **A processed-messages table in every consumer.** Used where there is no natural guard (in
  notification-service, the message id). Elsewhere the state guards already make the operations
  idempotent.

## Consequences

- Eventual consistency between services: right after payment, the order is CONFIRMED and the
  registration is still PENDING_PAYMENT for a moment. The frontend reloads both.
- The outbox table grows with traffic. Published rows are deleted after 7 days. The backlog of
  unpublished rows is the thing to monitor; a growing backlog means Kafka or the relay is failing.
- Shared event records live in `common`, which is simple in a monorepo. Changing a field must stay
  backward compatible while old messages remain in the topics; a schema registry would enforce
  that.
- The local stack has seven services. `create-databases` in compose.yaml adds the new databases to
  an existing volume.
- Not done: refunds to the provider, cancelling paid orders when an event is cancelled, replaying
  dead letters, a timestamp in the webhook signature against replays outside the idempotency
  window.
