# ADR 0010: Trending events and unique visitors in Redis

- **Status:** Accepted
- **Date:** 2026-12-06

## Context

Two questions came up that the database answers badly:

1. **Which events are people looking at right now?** A "trending" list for the home page: the
   most viewed published events of the last 24 hours, where views from yesterday afternoon fade
   out on their own.
2. **How many different people looked at my event?** Organizers want unique visitors per day and
   over the last week, not just page views.

Both are written on every read of an event page, which is the hottest path in the system (it is
served from the cache, see ADR 0005). Writing a row per view into PostgreSQL would turn every
cached read into a database write. Both figures can also be approximate: nobody is charged or
refused on the basis of a view count.

## Decisions

### Trending: a sorted set per hour, merged over the window

- Each view does `ZINCRBY events:hot:<yyyyMMddHH> 1 <eventId>` on the current UTC hour's bucket.
  The bucket expires after the window plus an hour (25 h).
- The ranking is `ZUNIONSTORE events:hot:window` over the last 24 buckets (scores add up), kept
  for 30 s, then read with `ZREVRANGE … WITHSCORES`. Concurrent requests in those 30 s reuse it.
  If two requests merge at the same time, each store is atomic, so readers always see one
  complete ranking.
- The ids are then loaded from PostgreSQL in one query. Only events that are still `PUBLISHED`
  are returned, so a cancelled event drops out at once, although its views stay in the buckets.
- **Why hourly buckets:** a single all-time sorted set never forgets. A single set with a TTL
  resets all at once. Buckets make the window slide in one-hour steps, and old data deletes
  itself.

### Unique visitors: a HyperLogLog per event and day

- Each view does `PFADD event:<id>:uv:<yyyyMMdd> <visitor>`. The visitor is `u:<user id>` for a
  signed-in reader, else `ip:<client address>` (the first `X-Forwarded-For` entry behind the
  gateway).
- Today's figure is `PFCOUNT` of today's key. The weekly figure is `PFCOUNT` over the 7 daily
  keys, which estimates the size of their union, so a visitor who came on several days counts
  once.
- A plain counter (`INCR event:<id>:pv:<yyyyMMdd>`) gives page views alongside.
- Measured (benchmarks.md): 14 KB per HyperLogLog from about 10,000 visitors on, against 34 MB
  for a set of a million ids, with −0.57 % error at a million.

### Recording never gets in the way of the read

- The six commands (three updates, three TTLs) go out in one pipelined round trip after the event
  has been read.
- Only published events are counted. An organizer previewing a draft isn't a visit.
- Any failure is counted in the `stats.errors` metric and swallowed, so the reader still gets the
  event. The trending endpoint answers an empty list if Redis is down. The organizer's statistics
  answer 503.

### Access

`GET /api/events/trending` is public. `GET /api/events/{id}/stats` is for the organizer who owns
the event (403 for anyone else, 404 for an unknown id or someone else's draft, as elsewhere).

## Alternatives considered

- **Counting in PostgreSQL** (a views table, or a counter column). It is exact and durable, but it
  puts a write on every cached read, and a counter column is also a hot row under contention, the
  problem of ADR 0004. A distinct count needs every visitor id stored.
- **A Redis set per event and day.** Exact, and can answer "did this user visit", but its memory
  grows with every visitor (measured: 34 MB per million). Worth it only if exact membership is
  needed.
- **A bitmap per event and day, indexed by user id.** Exact and compact (one bit per user id),
  but it only works for numeric user ids, not for anonymous visitors, and its size follows the
  largest user id rather than the number of visitors.
- **Exponential decay in one sorted set** (add a weight that grows with time, so older views
  count less). It is one key instead of 24 and decays smoothly, but the scores grow without bound
  and need periodic rescaling, and "views in the last 24 hours" is easier to explain and test.
- **A stream processor** (Kafka Streams or Flink over a views topic). This is the right tool at
  much larger scale, or when the counts must survive Redis. It is a whole new system for a figure
  that may be approximate.

## Consequences

- The figures live only in Redis. A Redis restart without persistence loses them, and nothing
  rebuilds them; that is acceptable for popularity figures, and the reason they never feed
  anything that must be correct.
- The ranking can be up to 30 s old, and the window moves in one-hour steps.
- Anonymous visitors are identified by address: users behind one NAT count once, and a client can
  forge `X-Forwarded-For` to count several times. Rate limiting at the gateway bounds how far
  that inflates anything.
- Every cached read of a published event now also writes to Redis (one round trip).
