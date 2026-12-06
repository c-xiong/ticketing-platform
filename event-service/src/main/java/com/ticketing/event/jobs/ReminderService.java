package com.ticketing.event.jobs;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Sends a reminder for every published event that starts within the next 24 hours and has not had
 * one yet. "Sending" is simulated: it takes {@code app.jobs.reminder-send-delay} (like a call to an
 * email provider) and is recorded in event_reminders.
 *
 * Note the shape: find what's due, do slow external work, then record it. Between the find and the
 * record there is a window in which a second run finds the same events: check-then-act again, this
 * time across instances. Hence the job lock around it.
 */
@Service
public class ReminderService {

    private static final Logger log = LoggerFactory.getLogger(ReminderService.class);

    private final JdbcClient jdbc;
    private final Clock clock;
    private final String instanceId;
    private final Duration sendDelay;

    ReminderService(JdbcClient jdbc, Clock clock,
                    @Value("${app.instance-id}") String instanceId,
                    @Value("${app.jobs.reminder-send-delay:0ms}") Duration sendDelay) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.instanceId = instanceId;
        this.sendDelay = sendDelay;
    }

    /** @return how many reminders this run sent */
    public int sendDue() {
        Instant now = clock.instant();
        List<Long> due = jdbc.sql("""
                        SELECT e.id
                          FROM events e
                         WHERE e.status = 'PUBLISHED'
                           AND e.starts_at > :now
                           AND e.starts_at <= :until
                           AND NOT EXISTS (SELECT 1 FROM event_reminders r WHERE r.event_id = e.id)
                         ORDER BY e.starts_at
                         LIMIT 500
                        """)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("until", OffsetDateTime.ofInstant(now.plus(Duration.ofHours(24)), ZoneOffset.UTC))
                .query(Long.class)
                .list();
        for (long eventId : due) {
            send(eventId);
            jdbc.sql("INSERT INTO event_reminders (event_id, sent_by) VALUES (:e, :by)")
                    .param("e", eventId)
                    .param("by", instanceId)
                    .update();
        }
        if (!due.isEmpty()) {
            log.info("Sent {} event reminders", due.size());
        }
        return due.size();
    }

    private void send(long eventId) {
        log.debug("Reminder for event {} sent by {}", eventId, instanceId);
        if (!sendDelay.isZero()) {
            try {
                Thread.sleep(sendDelay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
