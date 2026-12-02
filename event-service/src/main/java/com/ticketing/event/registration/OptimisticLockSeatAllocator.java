package com.ticketing.event.registration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.ticketing.common.web.ConflictException;

/**
 * Optimistic locking: read without locking, then write only if nobody changed the row since.
 *
 * The UPDATE carries "AND version = :readVersion". If another request took a seat in between,
 * the version moved on, 0 rows match, and we read again and retry. Nothing waits on a lock
 * between the read and the write, but under heavy contention most attempts lose the race:
 * after maxAttempts the request gives up with BUSY, even if seats are still free.
 */
@Component
@ConditionalOnProperty(name = "app.registration.strategy", havingValue = "optimistic")
class OptimisticLockSeatAllocator implements SeatAllocator {

    public static final String BUSY = "BUSY";

    private record Seats(int remaining, long version) { }

    private final JdbcClient jdbc;
    private final int maxAttempts;

    OptimisticLockSeatAllocator(JdbcClient jdbc,
                                @Value("${app.registration.optimistic-max-attempts:3}") int maxAttempts) {
        this.jdbc = jdbc;
        this.maxAttempts = maxAttempts;
    }

    @Override
    public boolean tryTake(long eventId) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            // Read Committed: each statement sees the latest committed data, so a retry inside
            // the same transaction reads the new version.
            Seats seats = jdbc.sql("SELECT remaining, version FROM event_seats WHERE event_id = :id")
                    .param("id", eventId)
                    .query((rs, n) -> new Seats(rs.getInt("remaining"), rs.getLong("version")))
                    .optional()
                    .orElse(new Seats(0, 0));
            if (seats.remaining() <= 0) {
                return false;
            }
            int rows = jdbc.sql("""
                            UPDATE event_seats
                               SET remaining = :newRemaining, version = version + 1
                             WHERE event_id = :id AND version = :readVersion
                            """)
                    .param("newRemaining", seats.remaining() - 1)
                    .param("id", eventId)
                    .param("readVersion", seats.version())
                    .update();
            if (rows == 1) {
                return true;
            }
            // 0 rows: someone else wrote first. Loop: read again and retry.
        }
        throw new ConflictException(BUSY, "Too many people are registering right now, please try again");
    }
}
