package com.ticketing.event.registration;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The event_seats row of an event: how many seats are still free.
 * Plain SQL, so every statement that touches the counter is visible here.
 * All methods run in the caller's transaction.
 */
@Repository
public class SeatRepository {

    private final JdbcClient jdbc;

    SeatRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Called when an event is created: every seat is free. */
    public void create(long eventId, int capacity) {
        jdbc.sql("INSERT INTO event_seats (event_id, remaining) VALUES (:id, :remaining)")
                .param("id", eventId)
                .param("remaining", capacity)
                .update();
    }

    /**
     * The organizer changed the capacity by {@code delta}. Fails (returns false) if that would leave
     * fewer seats than are already taken. Bumps version, so an optimistic registration that read
     * the old value has to retry.
     */
    public boolean adjustRemaining(long eventId, int delta) {
        int rows = jdbc.sql("""
                        UPDATE event_seats
                           SET remaining = remaining + :delta, version = version + 1
                         WHERE event_id = :id AND remaining + :delta >= 0
                        """)
                .param("delta", delta)
                .param("id", eventId)
                .update();
        return rows == 1;
    }

    public Optional<Integer> remaining(long eventId) {
        return jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id")
                .param("id", eventId)
                .query(Integer.class)
                .optional();
    }
}
