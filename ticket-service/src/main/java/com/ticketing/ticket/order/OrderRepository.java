package com.ticketing.ticket.order;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The orders table. Every status change is a conditional UPDATE: "only if it is still in state X". */
@Repository
public class OrderRepository {

    private static final String COLUMNS = """
            id, registration_id, event_id, user_id, event_title, amount_cents, currency, status,
            cancel_reason, expires_at, created_at, updated_at""";

    private final JdbcClient jdbc;

    OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Opens an order unless one exists for this registration already.
     * @return the new order, or empty if the message was a repeat
     */
    public Optional<Order> insertIfAbsent(long registrationId, long eventId, long userId, String eventTitle,
                                          long amountCents, String currency, Instant expiresAt) {
        return jdbc.sql("""
                        INSERT INTO orders (registration_id, event_id, user_id, event_title, amount_cents,
                                            currency, status, expires_at)
                        VALUES (:registrationId, :eventId, :userId, :title, :amount, :currency,
                                'PENDING_PAYMENT', :expiresAt)
                        ON CONFLICT (registration_id) DO NOTHING
                        RETURNING""" + " " + COLUMNS)
                .param("registrationId", registrationId)
                .param("eventId", eventId)
                .param("userId", userId)
                .param("title", eventTitle)
                .param("amount", amountCents)
                .param("currency", currency)
                .param("expiresAt", utc(expiresAt))
                .query(OrderRepository::map)
                .optional();
    }

    public Optional<Order> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE id = :id")
                .param("id", id)
                .query(OrderRepository::map)
                .optional();
    }

    /** Locks the row until the transaction ends: payment and expiry of one order run one after the other. */
    public Optional<Order> lockById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(OrderRepository::map)
                .optional();
    }

    public Optional<Order> findByRegistration(long registrationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE registration_id = :r")
                .param("r", registrationId)
                .query(OrderRepository::map)
                .optional();
    }

    public List<Order> findByUser(long userId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE user_id = :u ORDER BY created_at DESC LIMIT :limit")
                .param("u", userId)
                .param("limit", limit)
                .query(OrderRepository::map)
                .list();
    }

    /**
     * Moves one order from {@code from} to {@code to}, if it is still in {@code from}.
     * @return the updated order, or empty if it had already moved on
     */
    public Optional<Order> transition(long id, OrderStatus from, OrderStatus to, String cancelReason) {
        from.requireMoveTo(to);
        return jdbc.sql("""
                        UPDATE orders SET status = :to, cancel_reason = :reason, updated_at = now()
                         WHERE id = :id AND status = :from
                        RETURNING""" + " " + COLUMNS)
                .param("id", id)
                .param("from", from.name())
                .param("to", to.name())
                .param("reason", cancelReason)
                .query(OrderRepository::map)
                .optional();
    }

    /**
     * Cancels up to {@code limit} pending orders whose deadline has passed, and returns them.
     * SKIP LOCKED: rows another instance is expiring, or a payment is being processed for, are
     * left alone this round instead of waited for. Several instances can run this at once.
     */
    public List<Order> expireDue(Instant now, int limit) {
        OrderStatus.PENDING_PAYMENT.requireMoveTo(OrderStatus.CANCELLED);
        return jdbc.sql("""
                        UPDATE orders SET status = 'CANCELLED', cancel_reason = :reason, updated_at = now()
                         WHERE status = 'PENDING_PAYMENT'
                           AND id IN (SELECT id FROM orders
                                       WHERE status = 'PENDING_PAYMENT' AND expires_at <= :now
                                       ORDER BY expires_at
                                       LIMIT :limit
                                         FOR UPDATE SKIP LOCKED)
                        RETURNING""" + " " + COLUMNS)
                .param("reason", Order.PAYMENT_TIMEOUT)
                .param("now", utc(now))
                .param("limit", limit)
                .query(OrderRepository::map)
                .list();
    }

    private static Order map(ResultSet rs, int rowNum) throws SQLException {
        return new Order(rs.getLong("id"), rs.getLong("registration_id"), rs.getLong("event_id"),
                rs.getLong("user_id"), rs.getString("event_title"), rs.getLong("amount_cents"),
                rs.getString("currency"), OrderStatus.valueOf(rs.getString("status")),
                rs.getString("cancel_reason"), instant(rs, "expires_at"), instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    /** The PostgreSQL driver binds OffsetDateTime to timestamptz. */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
