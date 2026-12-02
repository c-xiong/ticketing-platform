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
