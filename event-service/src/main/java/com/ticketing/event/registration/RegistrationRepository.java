package com.ticketing.event.registration;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The registrations table. Plain SQL via JdbcClient; runs in the caller's transaction. */
@Repository
public class RegistrationRepository {

    public static final String CONFIRMED = "CONFIRMED";
    /** Paid event: the seat is held until ticket-service confirms or cancels the order. */
    public static final String PENDING_PAYMENT = "PENDING_PAYMENT";

    /** One registration, as stored. */
    public record Registration(long id, long eventId, long userId, String status, Instant createdAt) { }

    /** A registration joined with its event, for "my registrations". */
    public record MyRegistration(long id, long eventId, String title, String city, Instant startsAt,
                                 String eventStatus, Instant registeredAt, String status, long priceCents) { }

    private static final String COLUMNS = "id, event_id, user_id, status, created_at";

    private final JdbcClient jdbc;

    RegistrationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Registration> find(long eventId, long userId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM registrations WHERE event_id = :e AND user_id = :u")
                .param("e", eventId)
                .param("u", userId)
                .query(RegistrationRepository::mapRegistration)
                .optional();
    }

    public Optional<Registration> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM registrations WHERE id = :id")
                .param("id", id)
                .query(RegistrationRepository::mapRegistration)
                .optional();
    }

    public boolean exists(long eventId, long userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM registrations WHERE event_id = :e AND user_id = :u)")
                .param("e", eventId)
                .param("u", userId)
                .query(Boolean.class)
                .single();
    }

    /**
     * Throws DuplicateKeyException if this user is already registered: the unique constraint
     * (event_id, user_id) is the real guarantee of "one registration per user".
     */
    public Registration insert(long eventId, long userId) {
        return insert(null, eventId, userId, CONFIRMED);
    }

    /** @param id a generated id, or null to take the next value of the identity column */
    public Registration insert(Long id, long eventId, long userId, String status) {
        return jdbc.sql("""
                        INSERT INTO registrations (id, event_id, user_id, status)
                        VALUES (COALESCE(:id, nextval(pg_get_serial_sequence('registrations', 'id'))), :e, :u, :status)
                        RETURNING id, event_id, user_id, status, created_at
                        """)
                .param("id", id, java.sql.Types.BIGINT)
                .param("e", eventId)
                .param("u", userId)
                .param("status", status)
                .query(RegistrationRepository::mapRegistration)
                .single();
    }

    /**
     * PENDING_PAYMENT → CONFIRMED. Conditional, so a repeated message changes nothing.
     * @return true if this call made the change
     */
    public boolean confirm(long id) {
        return jdbc.sql("UPDATE registrations SET status = 'CONFIRMED' WHERE id = :id AND status = 'PENDING_PAYMENT'")
                .param("id", id)
                .update() == 1;
    }

    /**
     * Deletes a registration that is still waiting for payment. Conditional, so a repeated
     * message deletes nothing, and a confirmed registration is never removed by a late cancel.
     * @return the deleted registration, if this call deleted it
     */
    public Optional<Registration> deletePending(long id) {
        return jdbc.sql("DELETE FROM registrations WHERE id = :id AND status = 'PENDING_PAYMENT' RETURNING " + COLUMNS)
                .param("id", id)
                .query(RegistrationRepository::mapRegistration)
                .optional();
    }

    public int countForEvent(long eventId) {
        return jdbc.sql("SELECT count(*) FROM registrations WHERE event_id = :e")
                .param("e", eventId)
                .query(Integer.class)
                .single();
    }

    public List<MyRegistration> findMine(long userId, int limit) {
        return jdbc.sql("""
                        SELECT r.id, r.event_id, e.title, e.city, e.starts_at, e.status, r.created_at,
                               r.status AS registration_status, e.price_cents
                          FROM registrations r
                          JOIN events e ON e.id = r.event_id
                         WHERE r.user_id = :u
                         ORDER BY r.created_at DESC
                         LIMIT :limit
                        """)
                .param("u", userId)
                .param("limit", limit)
                .query((rs, n) -> new MyRegistration(
                        rs.getLong("id"), rs.getLong("event_id"), rs.getString("title"), rs.getString("city"),
                        instant(rs, "starts_at"), rs.getString("status"), instant(rs, "created_at"),
                        rs.getString("registration_status"), rs.getLong("price_cents")))
                .list();
    }

    private static Registration mapRegistration(ResultSet rs, int rowNum) throws SQLException {
        return new Registration(rs.getLong("id"), rs.getLong("event_id"), rs.getLong("user_id"),
                rs.getString("status"), instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, java.time.OffsetDateTime.class).toInstant();
    }
}
