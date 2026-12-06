package com.ticketing.event.registration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Check and decrement in ONE statement: "take a seat if there is one".
 *
 * There is no gap between reading the count and writing it, so there is nothing to race.
 * Concurrent statements on the same row queue on its row lock; when one goes ahead, PostgreSQL
 * re-checks "remaining > 0" against the latest committed value (Read Committed), so the last
 * seat is given out exactly once and everyone after that gets 0 rows.
 *
 * The default strategy: correct, one round trip, and the row lock is held only for one statement
 * plus the registration insert.
 */
@Component
@ConditionalOnExpression("'${app.registration.strategy:conditional}' matches 'conditional|redis|redis-stream|kafka'")
class ConditionalUpdateSeatAllocator implements SeatAllocator {

    private final JdbcClient jdbc;

    ConditionalUpdateSeatAllocator(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean tryTake(long eventId) {
        int rows = jdbc.sql("""
                        UPDATE event_seats
                           SET remaining = remaining - 1
                         WHERE event_id = :id AND remaining > 0
                        """)
                .param("id", eventId)
                .update();
        return rows == 1;   // 0 rows: no seat left
    }
}
