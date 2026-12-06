package com.ticketing.event.registration.redis;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Copies the seats of an event from PostgreSQL (the truth) into Redis (the gate), and keeps the
 * gate in step when the organizer publishes, edits or cancels. Every change is applied after the
 * database transaction commits, so Redis never shows a state the database rolled back.
 */
@Component
public class SeatInventoryLoader {

    /** What PostgreSQL says about an event's seats. */
    public record Truth(String status, Instant startsAt, int remaining, Set<Long> users) {
        boolean open(Instant now) {
            return "PUBLISHED".equals(status) && startsAt.isAfter(now);
        }
    }

    private final JdbcClient jdbc;
    private final SeatInventory inventory;
    private final Clock clock;
    /**
     * Only the Redis-gated strategies keep the gate up to date when seats are taken. With any other
     * strategy the organizer hooks below do nothing, so no stale keys are left behind; switching
     * to one of them later loads each event on its first registration request.
     */
    private final boolean gated;

    /** Strategies that take seats in Redis first. */
    public static final Set<String> GATED_STRATEGIES = Set.of("redis", "redis-stream", "kafka");

    SeatInventoryLoader(JdbcClient jdbc, SeatInventory inventory, Clock clock,
                        @Value("${app.registration.strategy:conditional}") String strategy) {
        this.jdbc = jdbc;
        this.inventory = inventory;
        this.clock = clock;
        this.gated = GATED_STRATEGIES.contains(strategy);
    }

    /** @return null if the event doesn't exist */
    public Truth truth(long eventId) {
        Optional<EventRow> row = jdbc.sql("""
                        SELECT e.status, e.starts_at, s.remaining
                          FROM events e JOIN event_seats s ON s.event_id = e.id
                         WHERE e.id = :id
                        """)
                .param("id", eventId)
                .query((rs, n) -> new EventRow(rs.getString("status"),
                        rs.getObject("starts_at", OffsetDateTime.class).toInstant(), rs.getInt("remaining")))
                .optional();
        if (row.isEmpty()) {
            return null;
        }
        List<Long> users = jdbc.sql("SELECT user_id FROM registrations WHERE event_id = :id")
                .param("id", eventId).query(Long.class).list();
        EventRow r = row.get();
        return new Truth(r.status(), r.startsAt(), r.remaining(), Set.copyOf(users));
    }

    private record EventRow(String status, Instant startsAt, int remaining) { }

    /**
     * Load the event if it is open and not loaded yet. Used on publish and when a request finds
     * no keys (Redis was flushed, or the event was published before the gate existed).
     * @return true if the event is open (and therefore loaded now or before)
     */
    public boolean loadIfOpen(long eventId) {
        return load(eventId, false);
    }

    /** Overwrite Redis with the database state (repair). Removes the keys if the event is closed. */
    public boolean reload(long eventId) {
        return load(eventId, true);
    }

    private boolean load(long eventId, boolean force) {
        Truth truth = truth(eventId);
        Instant now = clock.instant();
        if (truth == null || !truth.open(now)) {
            inventory.remove(eventId);
            return false;
        }
        inventory.load(eventId, truth.remaining(), truth.users(), Duration.between(now, truth.startsAt()), force);
        return true;
    }

    // ---------- called by EventService inside its transaction ----------

    public void loadAfterCommit(long eventId) {
        afterCommit(() -> loadIfOpen(eventId));
    }

    public void removeAfterCommit(long eventId) {
        afterCommit(() -> inventory.remove(eventId));
    }

    /** Capacity and/or start time changed: move the stock, and reset the expiry to the new start. */
    public void updateAfterCommit(long eventId, int capacityDelta, Instant startsAt) {
        afterCommit(() -> {
            if (capacityDelta != 0) {
                inventory.adjust(eventId, capacityDelta);
            }
            inventory.expireAt(eventId, startsAt);
        });
    }

    /** A held seat was given back in the database (unpaid order): give it back in Redis too. */
    public void releaseAfterCommit(long eventId, long userId) {
        afterCommit(() -> inventory.release(eventId, userId));
    }

    private void afterCommit(Runnable action) {
        if (!gated) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
