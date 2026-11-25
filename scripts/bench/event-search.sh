#!/usr/bin/env bash
# Event search: query plans and execution times with and without the search indexes,
# and OFFSET vs keyset pagination at depth, on 100,000 generated events.
#
# Usage:  docker compose up -d postgres && scripts/bench/event-search.sh
# Uses a separate database (events_bench), recreated on every run; development data is untouched.
set -euo pipefail
cd "$(dirname "$0")/../.."

ROWS=${ROWS:-100000}
RUNS=${RUNS:-7}          # each query is timed RUNS times; the median is reported
DB=events_bench
psql_db() { docker compose exec -T postgres psql -U app -d "$DB" -v ON_ERROR_STOP=1 -qtA "$@"; }

echo "== setup: $DB with $ROWS events"
docker compose exec -T postgres psql -U app -d postgres -qc "DROP DATABASE IF EXISTS $DB" -c "CREATE DATABASE $DB"
for f in event-service/src/main/resources/db/migration/V*.sql; do psql_db < "$f"; done

psql_db <<SQL
SELECT setseed(0.42);   -- same data on every run
INSERT INTO events (owner_id, title, description, city, starts_at, capacity, tags, status)
SELECT 1 + (random() * 499)::int,
       'Event ' || g,
       '',
       (ARRAY['Zurich','Berlin','Munich','Vienna','Paris','London','Amsterdam','Madrid','Rome','Prague',
              'Warsaw','Lisbon','Dublin','Oslo','Stockholm','Copenhagen','Brussels','Geneva','Basel','Hamburg'])[1 + floor(random() * 20)::int],
       now() - interval '30 days' + random() * interval '395 days',
       10 + (random() * 990)::int,
       (SELECT array_agg(DISTINCT t) FROM (
            SELECT (ARRAY['music','tech','sport','art','food','kids','outdoor','business',
                          'film','theatre','games','science','dance','wine','charity'])[1 + (random() * 14)::int] AS t
              FROM generate_series(1, 1 + g % 3)) s),
       CASE WHEN random() < 0.1 THEN 'DRAFT' WHEN random() < 0.11 THEN 'CANCELLED' ELSE 'PUBLISHED' END
  FROM generate_series(1, $ROWS) g;
ANALYZE events;
SQL
echo "   rows: $(psql_db -c "SELECT count(*) FROM events"), published upcoming: $(psql_db -c "SELECT count(*) FROM events WHERE status='PUBLISHED' AND starts_at >= now()")"

# Cursor for page depth 50,000 of the no-city listing: the sort key of the 50,000th row.
read -r CUR_TS CUR_ID <<<"$(psql_db -F ' ' -c "SELECT starts_at, id FROM events WHERE status='PUBLISHED' AND starts_at >= now() ORDER BY starts_at, id OFFSET 49999 LIMIT 1")"
CUR_TS="$CUR_TS $CUR_ID"; CUR_ID=${CUR_TS##* }; CUR_TS=${CUR_TS% *}

BASE="SELECT id, title, city, starts_at FROM events WHERE status = 'PUBLISHED' AND starts_at >= now()"
declare -a NAMES SQLS
NAMES+=("Q1 city + upcoming, first page");     SQLS+=("$BASE AND city = 'Zurich' ORDER BY starts_at, id LIMIT 21")
NAMES+=("Q2 upcoming, first page");            SQLS+=("$BASE ORDER BY starts_at, id LIMIT 21")
NAMES+=("Q3 tag + upcoming, first page");      SQLS+=("$BASE AND tags @> ARRAY['wine']::text[] ORDER BY starts_at, id LIMIT 21")
NAMES+=("Q4 page at depth 50,000: OFFSET");    SQLS+=("$BASE ORDER BY starts_at, id OFFSET 50000 LIMIT 21")
NAMES+=("Q5 page at depth 50,000: keyset");    SQLS+=("$BASE AND (starts_at, id) > ('$CUR_TS', $CUR_ID) ORDER BY starts_at, id LIMIT 21")
NAMES+=("Q6 count events with a tag");         SQLS+=("SELECT count(*) FROM events WHERE tags @> ARRAY['wine']::text[]")

DROP_INDEXES="DROP INDEX ix_events_published_city_starts; DROP INDEX ix_events_published_starts; DROP INDEX ix_events_tags;"

# Median "Execution Time" of RUNS runs of EXPLAIN ANALYZE. $1 = extra SQL run first in the same
# transaction (used to drop the indexes), which is rolled back, so the indexes come back afterwards.
measure() {
  local prefix=$1 sql=$2 times=()
  for _ in $(seq "$RUNS"); do
    times+=("$(psql_db -c "BEGIN; $prefix EXPLAIN (ANALYZE) $sql; ROLLBACK;" | sed -n 's/^Execution Time: \([0-9.]*\) ms/\1/p')")
  done
  printf '%s\n' "${times[@]}" | sort -n | sed -n "$(( (RUNS + 1) / 2 ))p"
}
plan() {   # the access path: first scan node, e.g. "Index Scan using ix_events_published_city_starts"
  psql_db -c "BEGIN; $1 EXPLAIN $2; ROLLBACK;" | grep -m1 -E 'Scan' | sed -E 's/ +\(cost.*//; s/^ *(-> *)?//; s/ on events//'
}

echo
echo "== results (median of $RUNS runs, ms)"
printf '| %-36s | %10s | %-48s | %10s | %-48s |\n' "query" "no index" "plan without index" "with index" "plan with index"
for i in "${!NAMES[@]}"; do
  printf '| %-36s | %10s | %-48s | %10s | %-48s |\n' "${NAMES[$i]}" \
    "$(measure "$DROP_INDEXES" "${SQLS[$i]}")" "$(plan "$DROP_INDEXES" "${SQLS[$i]}")" \
    "$(measure "" "${SQLS[$i]}")" "$(plan "" "${SQLS[$i]}")"
done

echo
echo "== full plans with indexes (EXPLAIN (ANALYZE, BUFFERS))"
for i in 0 2 3 4 5; do
  echo "-- ${NAMES[$i]}"
  psql_db -c "EXPLAIN (ANALYZE, BUFFERS) ${SQLS[$i]}"
done
