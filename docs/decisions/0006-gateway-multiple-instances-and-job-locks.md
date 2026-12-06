# ADR 0006: API gateway, multiple instances, and locks for scheduled jobs

- **Status:** Accepted
- **Date:** 2026-12-06

## Context

event-service has to scale out: a popular on-sale needs more than one instance. Two things follow:

1. Clients need one entry point that spreads requests over the instances and hides which service owns which path.
2. Code that was safe in one JVM may not be safe in two. A `synchronized` block coordinates threads sharing one Java object; two instances have two objects. Scheduled jobs are the obvious case: every instance's scheduler fires.

## Decisions

### Spring Cloud Gateway with a static instance list, no service registry

`api-gateway` (Spring Cloud Gateway on WebFlux/Netty) routes by path prefix: `/api/auth`, `/api/users`, `/.well-known` → user-service; `/api/events`, `/api/registrations` → `lb://event-service`. The `lb://` scheme uses Spring Cloud LoadBalancer (client-side, round robin) over a static instance list (`spring.cloud.discovery.client.simple.instances`), with **health checks** on `/actuator/health` every 5 s, so a stopped instance leaves the rotation instead of failing every other request.

- **Rejected: Eureka.** In maintenance mode, and one more service to run. Docker Compose (and Kubernetes Services) already resolve service names; the instance list is small and static.
- **Rejected: nginx as the gateway.** It load-balances fine, but rate limiting per user (by JWT subject) and circuit breaking with Spring's tooling come next; those are first-class gateway filters.
- **Cost:** adding an instance means editing the list. A registry or Kubernetes would make that automatic.

The frontend (nginx in Docker, Vite in development) sends every `/api` call to the gateway. Each servlet service adds `X-Served-By: <instance id>` to its responses, which makes load balancing visible.

### Scheduled jobs: a pluggable `JobLock`, Redisson by default

The first scheduled job sends a reminder for every published event starting within 24 hours. Its shape is find due events → call an external sender (slow) → record what was sent. Two instances running it at the same time both find the same events and both send: duplicate emails. The job therefore runs inside `JobLock.runExclusively(name, maxHold, task)`; a run that can't get the lock is skipped (the other instance is doing the work).

| Implementation | How | Use |
|---|---|---|
| `jvm` | `synchronized` on a per-name monitor | Only one instance. Kept to demonstrate the failure. |
| `redis` | `SET lock:job:<name> <uuid> NX PX <maxHold>`; release with a compare-and-delete Lua script | Correct while the job finishes within `maxHold` (5 min). If it doesn't, the lock expires mid-run and another instance can start. |
| `redisson` (default) | `RLock.tryLock()` without a lease time | Watchdog renews the lock every `lock-watchdog-timeout / 3` (10 s of 30 s) while the holder is alive; reentrant. |

Tests (`ReminderJobAcrossInstancesIT`) run the job on two simulated instances at the same moment: with `jvm` reminders are sent twice; with both Redis locks exactly once. `DistributedLockIT` shows a hand-written lock expiring under a slow holder (the late release can't delete the new holder's lock, but the overlap has happened) and the watchdog holding a lock 3.5× past its timeout.

**Rejected: database-level claims as the only guard.** `INSERT … ON CONFLICT DO NOTHING` on a unique `(event_id)` reminder row before sending would make duplicates impossible even without a lock, and is the better tool when the side effect can be claimed in the database first. The lock is used here because the external send happens before the record, and to avoid two instances doing the same scan. A unique claim would be the next hardening step.

**Rejected: ShedLock.** It does exactly this (a lock table or Redis key per job), but the point here is to own and test the locking behaviour.

### What does NOT need a distributed lock

Registration (taking a seat) does not use one, and won't. The database already serializes the seat row: `UPDATE … WHERE remaining > 0` and the unique `(event_id, user_id)` constraint hold across any number of instances. A Redis lock in front would add a network hop and a new failure mode (lock expiry) without adding correctness.

## Consequences

- Locks are **efficiency locks**, not correctness locks: if Redis fails over and a lock is lost, the worst case is a duplicate reminder. For correctness-critical mutual exclusion I would use the database's constraints, or a consensus-based store (etcd/ZooKeeper) with fencing tokens, not Redis (and not Redlock).
- The reminder "send" is simulated (logged and recorded). Real notifications go through the notification service once events flow through Kafka.
- Two event-service instances run Flyway at startup; instance 2 waits for instance 1 to be healthy, and Flyway's PostgreSQL advisory lock serializes migrations anyway.
