package com.ticketing.event.registration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Pessimistic locking: lock the row first, then read, decide and write.
 *
 * SELECT ... FOR UPDATE takes the row lock immediately. Every other request for the same event
 * waits at that line until our transaction commits, so "read remaining, then decrement" can
 * no longer interleave. Correct, but requests queue one by one, each holding a pooled
 * connection while it waits.
 */
@Component
@ConditionalOnProperty(name = "app.registration.strategy", havingValue = "pessimistic")
class PessimisticLockSeatAllocator implements SeatAllocator {

    private final JdbcClient jdbc;

    PessimisticLockSeatAllocator(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean tryTake(long eventId) {
        int remaining = jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id FOR UPDATE")
                .param("id", eventId)
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (remaining <= 0) {
            return false;
        }
        // Safe without a condition: we hold the row lock, nobody changed it since our SELECT.
        jdbc.sql("UPDATE event_seats SET remaining = remaining - 1 WHERE event_id = :id")
                .param("id", eventId)
                .update();
        return true;
    }
}
