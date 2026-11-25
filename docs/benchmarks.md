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

- The partial composite B-tree indexes make first-page searches about **90–100× faster** (Q1, Q2): the index already returns rows in `(starts_at, id)` order, so the scan stops after 21 rows and needs no sort.
- **Keyset vs `OFFSET` at the same depth (Q4 vs Q5, both indexed): 16.70 ms vs 0.102 ms.** `OFFSET 50000` still walks 50,021 index entries (50,265 buffers). The keyset condition `(starts_at, id) > (…)` starts the index scan at the cursor, reading 21 rows (24 buffers). `OFFSET` cost grows with depth; keyset cost stays constant.
- For "tag + upcoming, first page" (Q3) the planner prefers walking the time-ordered B-tree and filtering tags: about 1 in 6 rows matches, so 21 matches are found within about 120 rows. The GIN index is chosen when all matching rows are needed (Q6), via a bitmap scan.
