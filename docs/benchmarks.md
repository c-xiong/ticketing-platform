# Benchmarks

Only results from real runs are recorded here, each with machine, software versions and test parameters.

## Environment

| | |
|---|---|
| Machine | Apple M2, 8 cores, 16 GB RAM, macOS 27.2.1 |
| Container runtime | OrbStack (8 CPUs, 11.7 GB for the Linux VM) |
| Database | PostgreSQL 18.7 (`postgres:18-alpine`), default configuration |

## 2026-11-25 — Event search: indexes and pagination

**Script:** [`scripts/bench/event-search.sh`](../scripts/bench/event-search.sh) (reproducible: fixed random seed, separate `events_bench` database).

**Data:** 100,000 events, 20 cities, 1–3 tags each from a pool of 15, start times spread over about 13 months, about 80% `PUBLISHED`. 73,890 rows are published and upcoming.

**Method:** `EXPLAIN (ANALYZE)` execution time, median of 7 runs, warm cache, single connection. Times are database execution only, without network or planning time. "No index" drops the three search indexes inside a transaction that is rolled back afterwards. The primary key and the owner index stay.

| Query | No index (ms) | Plan without index | With index (ms) | Plan with index |
|---|---:|---|---:|---|
| Q1 city + upcoming, first page (21 rows) | 8.44 | Seq Scan | **0.093** | Index Scan `ix_events_published_city_starts` |
| Q2 upcoming, first page | 9.56 | Parallel Seq Scan | **0.089** | Index Scan `ix_events_published_starts` |
| Q3 tag + upcoming, first page | 15.06 | Seq Scan | **0.355** | Index Scan `ix_events_published_starts` + tag filter |
| Q4 page at depth 50,000, `OFFSET` | 26.63 | Seq Scan | 16.70 | Index Scan `ix_events_published_starts` |
| Q5 page at depth 50,000, keyset | 9.40 | Bitmap Heap Scan | **0.102** | Index Scan `ix_events_published_starts` |
| Q6 count events with a tag (13,714 rows) | 13.23 | Seq Scan | **3.84** | Bitmap Index Scan `ix_events_tags` (GIN) |

**Observations:**

- The partial composite B-tree indexes make first-page searches about **90–110× faster** (Q1, Q2): the index already returns rows in `(starts_at, id)` order, so the scan stops after 21 rows and needs no sort.
- **Keyset vs `OFFSET` at the same depth (Q4 vs Q5, both indexed): 16.70 ms vs 0.102 ms.** `OFFSET 50000` still walks 50,021 index entries (50,265 buffers). The keyset condition `(starts_at, id) > (…)` starts the index scan at the cursor, reading 21 rows (24 buffers). `OFFSET` cost grows with depth; keyset cost stays constant.
- For "tag + upcoming, first page" (Q3) the planner prefers walking the time-ordered B-tree and filtering tags: about 1 in 6 rows matches, so 21 matches are found within about 120 rows. The GIN index is chosen when all matching rows are needed (Q6), via a bitmap scan.

## 2026-12-02 — Registration under contention: baseline

**Script:** [`scripts/bench/registration.sh`](../scripts/bench/registration.sh) with [`registration-k6.js`](../scripts/bench/registration-k6.js). Separate databases (`users_k6`, `events_k6`), recreated on every run.

**Scenario:** 1000 users, each with their own access token, send one `POST /api/events/{id}/registrations` at the same moment (k6 `per-vu-iterations`, 1000 VUs × 1 iteration) for an event with **100 seats**. Every strategy: one warm-up burst, then 3 measured bursts, each on a fresh event. After each burst the script checks in the database that registrations + remaining seats = 100. "read (control)" is the same burst against `GET /api/events/{id}/availability` (one small SELECT, no lock, no write).

**Setup:** event-service and user-service as jars on the host (Java 22.0.2 runtime, default Tomcat settings, Hikari pool 10); k6 2.4.0 in Docker (`grafana/k6:2.4.0`), reaching the services through `host.docker.internal`; everything on the machine above. Burst = from the start until the slowest VU got its answer (includes connecting), Req/s = 1000 / burst. Latency percentiles are k6 `http_req_duration` (excludes connecting).

| Strategy | Run | 201 | SOLD_OUT | BUSY | other | Burst (ms) | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) | DB: registered + remaining |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| conditional | 1 | 100 | 900 | 0 | 0 | 1320 | 757 | 685 | 958 | 1102 | 1277 | 100 + 0 = 100 ✓ |
| conditional | 2 | 100 | 900 | 0 | 0 | 1262 | 792 | 622 | 844 | 1017 | 1094 | 100 + 0 = 100 ✓ |
| conditional | 3 | 100 | 900 | 0 | 0 | 1101 | 907 | 384 | 718 | 913 | 954 | 100 + 0 = 100 ✓ |
| conditional | read (control) | – | – | – | 0 | 1044 | 957 | 199 | 630 | 791 | 982 | – |
| pessimistic | 1 | 100 | 900 | 0 | 0 | 1399 | 714 | 615 | 796 | 927 | 1015 | 100 + 0 = 100 ✓ |
| pessimistic | 2 | 100 | 900 | 0 | 0 | 1355 | 737 | 587 | 1045 | 1114 | 1140 | 100 + 0 = 100 ✓ |
| pessimistic | 3 | 100 | 900 | 0 | 0 | 1292 | 773 | 650 | 944 | 971 | 1197 | 100 + 0 = 100 ✓ |
| pessimistic | read (control) | – | – | – | 0 | 1014 | 985 | 52 | 164 | 271 | 490 | – |
| optimistic | 1 | 100 | 900 | 0 | 0 | 1493 | 669 | 772 | 1113 | 1259 | 1470 | 100 + 0 = 100 ✓ |
| optimistic | 2 | 100 | 900 | 0 | 0 | 3021 | 330 | 590 | 889 | 1035 | 1196 | 100 + 0 = 100 ✓ |
| optimistic | 3 | 100 | 900 | 0 | 0 | 1448 | 690 | 755 | 1061 | 1204 | 1284 | 100 + 0 = 100 ✓ |
| optimistic | read (control) | – | – | – | 0 | 1220 | 819 | 240 | 709 | 791 | 969 | – |

**Baseline (median of the 3 runs):**

| Strategy | Burst (ms) | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | Errors |
|---|---:|---:|---:|---:|---:|---:|
| conditional `UPDATE … WHERE remaining > 0` | 1262 | 792 | 622 | 844 | 1017 | 0 |
| pessimistic `SELECT … FOR UPDATE` | 1355 | 737 | 615 | 944 | 971 | 0 |
| optimistic version + 3 retries | 1493 | 669 | 755 | 1061 | 1204 | 0 |

**Observations:**

- **Correct in every run:** exactly 100 registrations and 0 seats left for all three strategies, no 5xx. The optimistic strategy never ran out of retries (0 BUSY) at this load, with pool 10 or 40: requests arrive spread over about a second (connection setup), so few of them collide on the row at the same instant, and once seats are gone an optimistic attempt returns after its first read.
- **The strategies are not distinguishable at this load.** Their differences are smaller than the run-to-run spread, and the read-only control burst is almost as long (about 1.0–1.2 s). The burst is limited by accepting 1000 new connections at once, not by the seat logic.
- **Connection setup causes the outliers:** k6 `http_req_connecting` max was 1023 ms (conditional run 1) and 3003 ms (optimistic run 2). Those are TCP SYN retransmission timeouts (1 s, then +2 s): the listen backlog (macOS `somaxconn` = 128, Tomcat `accept-count` default 100) overflows, and dropped connection attempts are retried. That is why optimistic run 2 has a 3021 ms burst with a 1196 ms slowest request.
- **Connection pool 10 → 40 did not help** (side runs, same parameters): conditional p95 975 / 922 / 845 ms, pessimistic p95 1171 / 1298 / 1092 ms, optimistic p95 1294 / 1088 / 1164 ms (still 0 BUSY). The database pool is not the bottleneck here. Raising it to 50 for both services hit PostgreSQL's `max_connections` = 100 ("too many clients"): pool size × instances must fit the server limit.
- Not measured yet: a sustained load (constant arrival rate) that would show where each strategy saturates, and server-side timings per request.

## 2026-12-06 — Event reads with and without the Redis cache

**Script:** [`scripts/bench/event-read.sh`](../scripts/bench/event-read.sh) with [`event-read-k6.js`](../scripts/bench/event-read-k6.js). Own database (`events_read`, recreated) seeded with **1000 published events**; Redis database 6, flushed before each cache setting.

**Scenario:** k6 `constant-vus`, **50 VUs for 30 s** per run, no think time. Two read types:
- **detail** = `GET /api/events/{id}`, id uniformly random among the 1000 events (cache-aside, one key per event).
- **homepage** = `GET /api/events` (first page of 20 upcoming events, the same for every visitor; logically expiring entry).

For each setting (`CACHE_ENABLED=false`, then `true`) and read type: a 10 s warm-up, then 3 measured runs.

**Setup:** event-service as a jar on the host (Java 22.0.2 runtime, Tomcat defaults, Hikari pool 10); PostgreSQL 18.7 and Redis 8.12.0 in Docker (OrbStack); k6 2.4.0 in Docker via `host.docker.internal`; the machine above. Latencies are k6 `http_req_duration`.

| Cache | Read | Run | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) | non-200 |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| off | detail | 1 | 6142 | 6.63 | 19.10 | 33.02 | 225 | 0 |
| off | detail | 2 | 6861 | 6.48 | 14.53 | 21.25 | 310 | 0 |
| off | detail | 3 | 5869 | 7.52 | 17.73 | 26.00 | 390 | 0 |
| off | homepage | 1 | 4334 | 9.82 | 25.07 | 39.88 | 346 | 0 |
| off | homepage | 2 | 4535 | 9.35 | 23.20 | 37.84 | 489 | 0 |
| off | homepage | 3 | 4380 | 9.54 | 23.41 | 37.26 | 286 | 0 |
| on | detail | 1 | 8082 | 4.74 | 9.47 | 15.27 | 3499 | 0 |
| on | detail | 2 | 10437 | 3.31 | 6.60 | 10.37 | 2970 | 0 |
| on | detail | 3 | 11935 | 3.13 | 6.41 | 9.82 | 1814 | 0 |
| on | homepage | 1 | 6298 | 4.86 | 9.78 | 18.98 | 3216 | 0 |
| on | homepage | 2 | 7925 | 4.39 | 8.87 | 15.11 | 3451 | 0 |
| on | homepage | 3 | 6591 | 4.82 | 10.54 | 22.44 | 3222 | 0 |

**Median of the 3 runs (each column separately):**

| Read | Cache | Req/s | p50 (ms) | p95 (ms) | p99 (ms) |
|---|---|---:|---:|---:|---:|
| detail | off | 6142 | 6.63 | 17.73 | 26.00 |
| detail | on | 10437 | 3.31 | 6.60 | 10.37 |
| homepage | off | 4380 | 9.54 | 23.41 | 37.84 |
| homepage | on | 6591 | 4.82 | 9.78 | 18.98 |

**Detail cache hit rate** over all cached detail runs (warm-up included), from `/actuator/metrics/cache.gets`: 983 090 hits, 1000 misses, **99.8 %**. The 1000 misses are the first read of each event.

**Observations:**

- **With the cache:** detail reads went from 6142 to 10437 req/s (×1.7) and p95 from 17.7 to 6.6 ms; the homepage from 4380 to 6591 req/s (×1.5) and p95 from 23.4 to 9.8 ms. No errors in any run.
- **The gain is smaller than "Redis is 100× faster than PostgreSQL" suggests**: the data set (1000 rows) fits in PostgreSQL's memory, and a cached request still pays for HTTP, the security filter chain, a Redis round trip and JSON (de)serialization. The homepage entry is about 10 KB of JSON that is parsed and re-serialized on every hit; caching the serialized response would cut that.
- **Max latency rises to about 2–3.5 s with the cache on.** Those are single outliers, at p99 and below everything is faster. They look like the TCP SYN retransmission timeouts seen in the registration benchmark (≈1 s steps), but k6 keeps connections alive here, so that is a guess; not investigated further.
- An earlier run of the same script (before the metrics endpoint was reachable, so without hit rate) gave similar detail numbers (cache off 5627–6344, on 7227–11249 req/s) but a smaller homepage gain (cache off 4039–6214, on 4392–5996 req/s). Run-to-run spread on this laptop is large; treat the ratios as rough.

## 2026-12-06 — Registration under contention: the Redis seat gate

**Same script and parameters as the 2026-12-02 baseline** ([`scripts/bench/registration.sh`](../scripts/bench/registration.sh)): 1000 users, one `POST /api/events/{id}/registrations` each at the same moment, 100 seats, warm-up burst + 3 measured bursts per strategy, database check after every burst. New: the `redis` strategy ([ADR 0007](decisions/0007-redis-seat-gate.md)), and event-service now uses Redis database 7 (flushed per strategy) with scheduled jobs off. The script loads each event's stock key into Redis the way publishing does, since it creates events with SQL. The three database strategies were run again in the same session so that all four are compared under the same conditions.

| Strategy | Run | 201 | SOLD_OUT | BUSY | other | Burst (ms) | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) | DB: registered + remaining |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| conditional | 1 | 100 | 900 | 0 | 0 | 1482 | 674 | 637 | 1026 | 1215 | 1443 | 100 + 0 = 100 ✓ |
| conditional | 2 | 100 | 900 | 0 | 0 | 1193 | 837 | 486 | 779 | 966 | 1147 | 100 + 0 = 100 ✓ |
| conditional | 3 | 100 | 900 | 0 | 0 | 1112 | 898 | 591 | 823 | 939 | 1063 | 100 + 0 = 100 ✓ |
| conditional | read (control) | – | – | – | 0 | 1010 | 989 | 79 | 441 | 566 | 818 | – |
| pessimistic | 1 | 100 | 900 | 0 | 0 | 1114 | 897 | 706 | 866 | 991 | 1111 | 100 + 0 = 100 ✓ |
| pessimistic | 2 | 100 | 900 | 0 | 0 | 1343 | 744 | 594 | 836 | 969 | 1296 | 100 + 0 = 100 ✓ |
| pessimistic | 3 | 100 | 900 | 0 | 0 | 1074 | 930 | 760 | 899 | 931 | 1072 | 100 + 0 = 100 ✓ |
| pessimistic | read (control) | – | – | – | 0 | 1301 | 768 | 259 | 802 | 1018 | 1288 | – |
| optimistic | 1 | 100 | 900 | 0 | 0 | 2075 | 481 | 1142 | 1475 | 1665 | 1858 | 100 + 0 = 100 ✓ |
| optimistic | 2 | 100 | 900 | 0 | 0 | 1529 | 653 | 815 | 1180 | 1311 | 1527 | 100 + 0 = 100 ✓ |
| optimistic | 3 | 100 | 900 | 0 | 0 | 1367 | 731 | 595 | 1045 | 1167 | 1339 | 100 + 0 = 100 ✓ |
| optimistic | read (control) | – | – | – | 0 | 708 | 1411 | 49 | 221 | 302 | 632 | – |
| **redis** | 1 | 100 | 900 | 0 | 0 | 1298 | 770 | 311 | 1103 | 1162 | 1215 | 100 + 0 = 100 ✓ |
| **redis** | 2 | 100 | 900 | 0 | 0 | 1301 | 768 | 28 | 1069 | 1142 | 1185 | 100 + 0 = 100 ✓ |
| **redis** | 3 | 100 | 900 | 0 | 0 | 1390 | 719 | 8 | 1011 | 1175 | 1370 | 100 + 0 = 100 ✓ |
| redis | read (control) | – | – | – | 0 | 1271 | 786 | 361 | 852 | 1079 | 1225 | – |

**Median of the 3 runs (each column separately):**

| Strategy | Burst (ms) | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | Errors |
|---|---:|---:|---:|---:|---:|---:|
| conditional | 1193 | 837 | 591 | 823 | 966 | 0 |
| pessimistic | 1114 | 897 | 706 | 866 | 969 | 0 |
| optimistic | 1529 | 653 | 815 | 1180 | 1311 | 0 |
| **redis gate** | 1301 | 768 | **28** | 1069 | 1162 | 0 |

**Observations:**

- **Correct in every measured run:** exactly 100 registrations and 0 seats left for all four strategies; no 5xx. The Redis gate turned 900 requests away per burst without a database call.
- **The median request got much faster with the gate:** p50 591 ms (conditional) → 28 ms (runs: 311, 28, 8 ms; it fell as the JVM warmed up). A request rejected by the Lua script costs one Redis round trip instead of a transaction waiting on the seat row.
- **The burst and the tail did not improve:** burst ≈ 1.1–1.4 s, p95 ≈ 1.0–1.1 s for all strategies. With 100 winners among 1000 requests, p95 and p99 fall among the winners, and the winners still take the seat in PostgreSQL one after another on the same row. *Corrected after the asynchronous run below:* the slow connection setups (SYN retransmissions, `http_req_connecting` max ≈ 1 s or 3 s) are a consequence of request threads being held by that database path, not a separate limit: they almost disappear when the database write leaves the request.
- **Warm-up burst of the redis strategy (not counted):** 6 of 1000 requests failed with "connection refused"/"connection reset" right after the service started; the measured runs had none.
- Run-to-run spread is large (optimistic run 1 vs 3: 481 vs 731 req/s); compare medians, and read differences below ~20 % as noise.

## 2026-12-06 — Registration under contention: asynchronous (Redis Stream)

**Same script and parameters** as above (1000 users, 100 seats, warm-up + 3 bursts), `STRATEGIES="redis redis-stream"`, run back to back in one session after the previous section. `redis-stream` ([ADR 0008](decisions/0008-asynchronous-registration-stream-and-kafka.md)) answers 202 once the Lua script has taken the seat and queued the message; the consumer in the same event-service process writes the rows. k6 counts 202 as registered. After each burst the script waits for the rows (polling every second, up to 30 s) before checking the database; how long the consumer took was not measured separately.

| Strategy | Run | 201/202 | SOLD_OUT | BUSY | other | Burst (ms) | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) | connecting max (ms) | DB: registered + remaining |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| redis | 1 | 100 | 900 | 0 | 0 | 1197 | 835 | 36 | 1019 | 1095 | 1114 | 1018 | 100 + 0 = 100 ✓ |
| redis | 2 | 100 | 900 | 0 | 0 | 3010 | 332 | 56 | 1155 | 1197 | 1213 | 3004 | 100 + 0 = 100 ✓ |
| redis | 3 | 100 | 900 | 0 | 0 | 1142 | 875 | 24 | 978 | 1038 | 1077 | 1013 | 100 + 0 = 100 ✓ |
| redis-stream | 1 | 100 | 900 | 0 | 0 | 290 | 3439 | 20 | 75 | 100 | 177 | 62 | 100 + 0 = 100 ✓ |
| redis-stream | 2 | 100 | 900 | 0 | 0 | 470 | 2124 | 6 | 35 | 108 | 466 | 235 | 100 + 0 = 100 ✓ |
| redis-stream | 3 | 100 | 900 | 0 | 0 | 1078 | 927 | 8 | 63 | 178 | 485 | 1001 | 100 + 0 = 100 ✓ |

Read controls: redis 1091 ms burst / p95 766 ms; redis-stream 1019 ms / p95 485 ms.

**Median of the 3 runs:**

| Strategy | Burst (ms) | Req/s | p50 (ms) | p95 (ms) | p99 (ms) | Errors |
|---|---:|---:|---:|---:|---:|---:|
| conditional (previous section) | 1193 | 837 | 591 | 823 | 966 | 0 |
| redis, synchronous | 1197 | 835 | 36 | 1019 | 1095 | 0 |
| **redis-stream, asynchronous** | **470** | **2124** | **8** | **63** | **108** | 0 |

**Observations:**

- **Correct in every run:** exactly 100 rows and 0 seats left once the consumer had drained the queue; no errors, no 5xx.
- **Taking the database write off the request removes the tail:** p95 1019 → 63 ms and p99 1095 → 108 ms against synchronous redis; the whole burst finished in 290–470 ms in two of three runs. Compared with the database-only baseline (conditional): p95 823 → 63 ms, burst 1193 → 470 ms.
- **Connection setup follows the server, not the other way round:** `http_req_connecting` max was 1–3 s in every synchronous run (SYN retransmissions) but 62 and 235 ms in two of the asynchronous runs. When request threads are freed quickly, the listen backlog doesn't overflow. Run 3 still had one 1 s retransmission (burst 1078 ms while its slowest request took 485 ms), so the effect is strong but not absolute on this machine.
- **What the numbers don't show:** the user gets "seat held" at once, but the row and the `REGISTERED` status come later; that delay wasn't measured here. Under sustained load the queue could grow; consumer lag is the metric to watch, not yet exported.

## 2026-12-06 — Paid purchases through a two-minute Kafka outage

**Question:** if Kafka is unavailable while customers pay, is any confirmation lost or applied twice, and how long does the system take to catch up?

**Setup:** the whole `docker compose` stack (all services in containers, one Kafka 4.1.0 broker in KRaft mode, PostgreSQL 18, Redis 8) on the machine above. One paid event (60 seats); 50 newly registered users each register and wait for their order. Then `docker compose pause kafka` freezes the broker (connections hang, as in a network partition) for 120 s, and all 50 orders are paid through the gateway (the development payment simulator, which signs the notification and runs the real webhook path). After `unpause`, the run polls the event-service database until no registration is pending, then compares the four databases. Script: one run, not repeated; the numbers below are that run.

| Check | Result |
|---|---|
| Payments answered `CONFIRMED` while Kafka was paused | 50 / 50 (2 s for all 50) |
| `TicketConfirmed` rows waiting in ticket-service's outbox during the pause | 50 |
| Registrations still `PENDING_PAYMENT` during the pause | 50 (expected: event-service hasn't heard yet) |
| Outbox drained after resume | ≈ 1 s (last failed send 14:48:08 for a resume at 14:48:07) |
| All registrations `CONFIRMED` after resume | 47 s |
| Afterwards: confirmed orders / confirmed registrations / payment rows | 50 / 50 / 50 |
| Afterwards: ticket emails (rows / distinct users) | 50 / 50 |
| Afterwards: unpublished outbox rows | 0 |
| Seats remaining | 10 of 60 (exactly 50 taken) |

**Reading it:**

- **Nothing lost, nothing twice.** Every payment taken during the outage reached event-service and notification-service exactly once in effect, and none was refused: the webhook needs only ticket-service's database.
- **The 47 s is the consumer group, not the outbox.** The relay published the backlog within about a second of Kafka returning. event-service's two consumers had meanwhile lost their group membership; they rejoined with new member ids at 14:48:08, and the coordinator completed the rebalance only at 14:48:53, after the old members' sessions expired (Kafka's default `session.timeout.ms` is 45 s). A shorter session timeout (with a correspondingly shorter heartbeat interval) would cut this, at the cost of more false rebalances during GC pauses or slow polls; that trade-off was left at the default.

## 2026-12-06 — Unique visitors: HyperLogLog vs a set

**Question:** what does counting unique visitors per event cost in Redis memory, and how accurate is the HyperLogLog estimate?

**Setup:** Redis 8.12.0 in Docker (the compose `redis`), database 9, on the machine above. For each N, the same N distinct ids (`u:1` … `u:N`) are added to a HyperLogLog (`PFADD`), a set (`SADD`), and a sorted set with small integer scores (`ZADD`, the shape of one trending bucket), in batches of 1,000 through `redis-cli`. Memory is `MEMORY USAGE <key> SAMPLES 0` (the whole value, not a sample); the estimate is `PFCOUNT`. One run; the ids are sequential, so other id sets give slightly different errors.

| N | HyperLogLog | Set | PFCOUNT | Error | Sorted set |
|---|---|---|---|---|---|
| 1,000 | 2,588 B | 31,169 B | 1,002 | +0.20 % | 26,893 B |
| 10,000 | 14,364 B | 435,586 B | 9,984 | −0.16 % | 186,637 B |
| 100,000 | 14,364 B | 4,061,843 B | 99,656 | −0.34 % | 1,767,437 B |
| 1,000,000 | 14,364 B | 34,277,588 B | 994,334 | −0.57 % | 24,650,125 B |

**Reading it:**

- **The HyperLogLog stops growing.** Small counts use the sparse encoding (2.6 KB at 1,000); from there on it is the dense 12 KB of registers plus key overhead, whether 10,000 or a million ids were added. At a million visitors the set is about 2,400 times larger.
- **The error stays within the documented standard error** (0.81 %): −0.57 % at a million. That is fine for "how many people looked at this event", not for anything that must be exact; and a HyperLogLog cannot say *whether* a given visitor came, or list them.
- **Per event and day:** the service keeps one HyperLogLog per event per UTC day for 7 days (+1 day of TTL slack). A popular event costs at most about 8 × 14 KB ≈ 115 KB; a set of a million visitors per day would be over 30 MB per day.
- **The trending buckets are cheap at this project's scale:** one member per *event* viewed in that hour, not per view. Even 100,000 distinct events in an hour would be about 1.8 MB, and 25 hourly buckets are kept.

## 2026-12-06 — Spike through the gateway: rate limits on and off

**Question:** when a few clients flood the API, do the gateway's rate limits keep the system usable for everyone else?

**Setup:** event-service and api-gateway as jars on the host (Java 22.0.2 runtime), PostgreSQL 18, Redis 8.12 and Kafka in Docker, k6 2.4.0 in Docker; all on the machine above, so load generator and system share its 8 cores. 1,000 published events; every request is `GET /api/events/{random id}` through the gateway (a cached read in event-service). Open model (`constant-arrival-rate`):

- **normal**: 200 req/s for 60 s from 200 client addresses (about 1 req/s each);
- **abusive**: from second 20 to 40, another 3,000 req/s from 10 addresses (about 300 req/s each).

Clients are told apart by `X-Real-IP`, as nginx sets it. "Limits on" = the defaults (20 req/s, burst 40 per client); "limits off" = rate and burst 1,000,000 (the limiter still runs, never refuses). Each setting: one unreported warm-up pass, then one measured pass. Script: `scripts/bench/spike.sh`. One run per setting.

**Limits on**

| Clients | Phase | 200 | 429 | 503 | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| normal | calm (40 s) | 8,001 | 0 | 0 | 3.2 | 7.7 | 84.4 | 577 |
| normal | spike (20 s) | 3,971 | 0 | 29 | 2.3 | 368.1 | 680.5 | 1,032 |
| abusive | spike | 4,298 | 55,360 | 102 | 0.6 | 156.9 | 363.5 | 1,025 |

The 429s took 0.5 ms at the median (p99 235 ms). k6 could not start 229 iterations in time.

**Limits off**

| Clients | Phase | 200 | 429 | 503 | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| normal | calm (40 s) | 8,001 | 0 | 0 | 3.1 | 8.0 | 67.4 | 546 |
| normal | spike (20 s) | 1,721 | 0 | 2,279 | 140.5 | 679.7 | 975.4 | 1,730 |
| abusive | spike | 24,140 | 0 | 31,823 | 126.5 | 644.6 | 949.8 | 5,324 |

k6 could not start 4,026 iterations in time.

**Reading it:**

- **With limits, 99.3 % of normal requests succeeded during the spike (3,971 of 4,000); without, 43 % (1,721).** Without limits, the abusive clients' requests reached event-service and filled the per-service bulkhead (200 calls in flight). The gateway shed the excess with fast 503s, but it couldn't tell the clients apart, so normal clients lost more than half their requests.
- **The limiter let through what it should:** 10 abusive clients × 20 req/s × 20 s + their bursts ≈ 4,400; 4,298 got through, and 55,360 were refused.
- **Refusing isn't free.** Even with limits, normal clients' p95 rose from 8 to 368 ms during the spike. The gateway still accepts, checks (one Redis call each) and answers 3,000 refused requests a second, on the same 8 cores as k6, the service and Redis. In production the cheapest refusals happen even earlier (per-address limits in nginx or a CDN), and the gateway would have its own machine.
- **First attempt, before a fix:** in the first run of this test, both settings failed almost completely during the spike (95 % and 99.7 % of normal requests got 503). Spring Cloud CircuitBreaker's implicit bulkhead (25 concurrent calls) rejected calls, and those rejections counted as circuit-breaker failures, so the circuit opened for everyone (ADR 0011). After raising the cap to 200 and making the breaker ignore bulkhead rejections, the breaker stayed closed in both runs above.
