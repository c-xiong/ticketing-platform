# ADR 0005: Caching event reads in Redis

- **Status:** Accepted
- **Date:** 2026-12-06

## Context

Event pages are read far more often than they change. Every visitor loads the homepage list (first page of upcoming events), and a popular event's detail page is requested by everyone who is about to register. Both are served by PostgreSQL today. Redis is already part of the stack (refresh tokens).

A cache brings three classic failure modes and one consistency question:

- **Penetration:** requests for ids that don't exist miss the cache every time and always reach the database (also a cheap attack).
- **Breakdown (hot key):** a very popular key expires, and hundreds of concurrent requests all miss and reload it at once.
- **Avalanche:** many keys written at the same time expire at the same time, or Redis goes down, and the whole load falls on the database.
- **Staleness:** after a write, how long can a reader still see the old value?

## Decisions

### Cache-aside, delete after commit

Readers: read Redis; on a miss, read PostgreSQL and write the result to Redis. Writers: update PostgreSQL, then **delete** the key, in a `TransactionSynchronization.afterCommit` callback.

- **Delete, not update:** two concurrent writers could update the cache in the opposite order from the database; a delete can't be reordered into a wrong value. It also costs nothing when nobody reads the event again.
- **After commit, not inside the transaction:** a delete before commit lets a concurrent reader load the not-yet-overwritten row and cache it again.
- **Remaining window:** a reader that loaded the old row just before the commit can still write it to the cache just after our delete. It stays at most until the TTL (30 minutes plus jitter). This is accepted for event details. Registration never reads the cache: seat and status checks always read the database.

**Rejected: write-through / read-through via a cache library.** It hides the miss path, where all three failure modes live. **Rejected: delayed double delete.** It narrows the window above but needs a background delay per write. The TTL already bounds the window.

### Detail: null caching, mutex rebuild, TTL jitter

Key `event:detail:{id}`, holding one of three things: the event JSON (published or cancelled events), `draft:{ownerId}` (a draft, without content), or an empty string (no such event).

- **Penetration:** "missing" and "draft" are cached with a short TTL (2 minutes), so repeated probes of the same id are answered from Redis. A Bloom filter was rejected: ids are sequential and an unknown id is cheap to cache; a filter would need rebuilding when events are deleted.
- **Breakdown:** on a miss, only the request that wins `SET lock:event:detail:{id} <uuid> NX PX 3000` reads the database. The others sleep 50 ms and read the cache again (at most 20 times, then they read the database themselves). The lock is released with a compare-and-delete Lua script so a slow holder can't delete someone else's lock.
- **Avalanche:** every TTL gets +0–20% random jitter.
- **Drafts:** only the owner may see a draft. Their read goes to the database (rare); everyone else gets the same 404 as for an unknown id.

### Homepage list: logical expiration

Key `event:homepage` stores `{freshUntil, page}` and practically never expires in Redis. A reader that finds it past `freshUntil` tries to take the rebuild lock; the winner rebuilds in a background thread, and **every** reader, the winner included, gets the old list immediately.

Logical expiration instead of the mutex approach: the homepage is the hottest key of all and is never empty after the first load, so nobody should wait for the database. The price is a list that may be up to one rebuild interval (60 s) out of date, which is acceptable for a list. It is not invalidated on writes.

### Redis is optional for reads

All Redis calls on the read path are guarded: if Redis is unreachable or slow (timeout 500 ms), the request reads the database and `cache.errors` is incremented. The cache makes reads faster; it is never required for them to work.

### Metrics

`cache.gets{cache, result=hit|miss}`, `cache.stale{cache=homepage}`, `cache.errors{cache}` via Micrometer, readable at `/actuator/metrics`. Hit rate = hit / (hit + miss).

## Consequences

- Read throughput before and after: see `docs/benchmarks.md` (2026-12-06).
- With more than one instance, the rebuild locks are already cross-instance (they live in Redis).
- A slow database during a rebuild holds the 3 s lock; waiting requests give up after about 1 s and read the database themselves, so the lock is not a single point of failure.
- Not done: local in-process cache (e.g. Caffeine) in front of Redis for the homepage. With more load it would remove the network hop as well, at the cost of per-instance staleness.
