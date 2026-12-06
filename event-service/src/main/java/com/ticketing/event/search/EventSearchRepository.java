package com.ticketing.event.search;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.ticketing.event.api.EventResponse;

/**
 * Public event search in plain SQL, so the exact statement is visible and can be checked with
 * EXPLAIN ANALYZE (see scripts/bench/). Only fixed SQL fragments are concatenated; every value
 * is a bound parameter (:name), so user input can never change the SQL (no SQL injection).
 */
@Repository
public class EventSearchRepository {

    private static final String SELECT = """
            SELECT id, owner_id, title, description, city, starts_at, capacity, tags, status, version, price_cents
              FROM events
             WHERE status = 'PUBLISHED'
               AND starts_at >= :from
            """;

    private final JdbcClient jdbc;

    EventSearchRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Keyset pagination: instead of OFFSET n (which reads and throws away n rows), continue from
     * the last row seen: (starts_at, id) > (cursor.startsAt, cursor.id). The index on
     * (city, starts_at, id) / (starts_at, id) can jump straight to that position.
     */
    public List<EventResponse> search(EventSearchCriteria criteria, Cursor after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT);
        Map<String, Object> params = new HashMap<>();
        params.put("from", toTimestamp(criteria.from()));

        if (criteria.to() != null) {
            sql.append("   AND starts_at < :to\n");
            params.put("to", toTimestamp(criteria.to()));
        }
        if (criteria.city() != null) {
            sql.append("   AND city = :city\n");
            params.put("city", criteria.city());
        }
        if (criteria.tag() != null) {
            sql.append("   AND tags @> ARRAY[:tag]::text[]\n");      // "tags contains this tag" -> GIN index
            params.put("tag", criteria.tag());
        }
        if (after != null) {
            // Row-value comparison: true if starts_at is later, or equal with a larger id.
            sql.append("   AND (starts_at, id) > (:afterStartsAt, :afterId)\n");
            params.put("afterStartsAt", toTimestamp(after.startsAt()));
            params.put("afterId", after.id());
        }
        sql.append(" ORDER BY starts_at, id\n LIMIT :limit");
        params.put("limit", limit);

        return jdbc.sql(sql.toString()).params(params).query(EventSearchRepository::mapRow).list();
    }

    private static EventResponse mapRow(ResultSet rs, int rowNum) throws SQLException {
        String[] tags = (String[]) rs.getArray("tags").getArray();
        return new EventResponse(
                rs.getLong("id"),
                rs.getLong("owner_id"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("city"),
                rs.getObject("starts_at", OffsetDateTime.class).toInstant(),
                rs.getInt("capacity"),
                new ArrayList<>(List.of(tags)),
                rs.getString("status"),
                rs.getLong("version"), rs.getLong("price_cents"));
    }

    /** The PostgreSQL driver binds OffsetDateTime to timestamptz. */
    private static OffsetDateTime toTimestamp(java.time.Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
