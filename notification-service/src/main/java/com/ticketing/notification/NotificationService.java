package com.ticketing.notification;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records a notification and sends it, once per message.
 *
 * The insert claims the message id first; a redelivery finds it taken and sends nothing. If the
 * send throws, the transaction rolls back and the message is retried. What remains possible is a
 * crash after the email went out and before the commit: then it goes out twice. Email can't be
 * part of a database transaction, so "at least once" is the honest guarantee for the email itself.
 */
@Service
public class NotificationService {

    public record Notification(long id, long userId, String kind, String subject, String body, Instant createdAt) { }

    private final JdbcClient jdbc;
    private final EmailSender email;

    NotificationService(JdbcClient jdbc, EmailSender email) {
        this.jdbc = jdbc;
        this.email = email;
    }

    /** @return true if sent now, false if this message was handled before */
    @Transactional
    public boolean notify(UUID messageId, long userId, String kind, String subject, String body) {
        int inserted = jdbc.sql("""
                        INSERT INTO notifications (message_id, user_id, kind, subject, body)
                        VALUES (:messageId, :userId, :kind, :subject, :body)
                        ON CONFLICT (message_id) DO NOTHING
                        """)
                .param("messageId", messageId)
                .param("userId", userId)
                .param("kind", kind)
                .param("subject", subject)
                .param("body", body)
                .update();
        if (inserted == 0) {
            return false;
        }
        email.send(userId, subject, body);
        return true;
    }

    @Transactional(readOnly = true)
    public List<Notification> mine(long userId) {
        return jdbc.sql("""
                        SELECT id, user_id, kind, subject, body, created_at FROM notifications
                         WHERE user_id = :u ORDER BY created_at DESC, id DESC LIMIT 50
                        """)
                .param("u", userId)
                .query((rs, n) -> new Notification(rs.getLong("id"), rs.getLong("user_id"), rs.getString("kind"),
                        rs.getString("subject"), rs.getString("body"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }
}
