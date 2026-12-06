package com.ticketing.event.registration.queue;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.ticketing.common.web.ConflictException;
import com.ticketing.common.web.ResourceNotFoundException;
import com.ticketing.event.registration.RegistrationService;
import com.ticketing.event.registration.redis.RegistrationIdGenerator;
import com.ticketing.event.registration.redis.SeatInventory;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Writes a queued registration to the database. Used by every consumer (Redis stream, Kafka), and
 * safe to call more than once for the same message: at-least-once delivery means a message can
 * arrive twice (a consumer crashed after writing but before acknowledging). The unique
 * (event_id, user_id) constraint turns the second write into ALREADY_WRITTEN, which counts as done.
 *
 * A message the database refuses for a business reason is finished too, not retried: the seat
 * goes back in Redis and the reason is kept for the status endpoint. Anything else (database
 * down) is thrown, so the message stays unacknowledged and is delivered again later.
 */
@Component
public class RegistrationWriter {

    public enum Outcome { WRITTEN, ALREADY_WRITTEN, REJECTED }

    private static final Logger log = LoggerFactory.getLogger(RegistrationWriter.class);
    private static final Duration REJECTION_TTL = Duration.ofDays(1);

    private final RegistrationService registrations;
    private final RegistrationIdGenerator ids;
    private final SeatInventory inventory;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;

    RegistrationWriter(RegistrationService registrations, RegistrationIdGenerator ids, SeatInventory inventory,
                       StringRedisTemplate redis, MeterRegistry meters) {
        this.registrations = registrations;
        this.ids = ids;
        this.inventory = inventory;
        this.redis = redis;
        this.meters = meters;
    }

    public static String rejectionsKey(long eventId) {
        return "registration:rejected:{" + eventId + "}";
    }

    public Outcome write(RegistrationMessage message) {
        Outcome outcome = doWrite(message.eventId(), message.userId());
        meters.counter("registrations.queue.processed", "outcome", outcome.name().toLowerCase()).increment();
        return outcome;
    }

    private Outcome doWrite(long eventId, long userId) {
        try {
            registrations.register(eventId, userId, ids.next());
            return Outcome.WRITTEN;
        } catch (ConflictException e) {
            if (RegistrationService.ALREADY_REGISTERED.equals(e.getCode())) {
                return Outcome.ALREADY_WRITTEN;           // a redelivery: the first delivery wrote it
            }
            if (RegistrationService.SOLD_OUT.equals(e.getCode())) {
                inventory.forget(eventId, userId);        // the database has no seat left: don't return one
            } else {
                inventory.release(eventId, userId);       // e.g. cancelled while the message waited
            }
            reject(eventId, userId, e.getCode());
            return Outcome.REJECTED;
        } catch (ResourceNotFoundException e) {
            inventory.release(eventId, userId);           // the event was deleted meanwhile
            reject(eventId, userId, "NOT_FOUND");
            return Outcome.REJECTED;
        }
    }

    /** Give the seat back for a message that will never be written (dead letter). */
    public void abandon(RegistrationMessage message) {
        inventory.release(message.eventId(), message.userId());
        reject(message.eventId(), message.userId(), "FAILED");
    }

    private void reject(long eventId, long userId, String reason) {
        log.info("Queued registration of user {} for event {} rejected: {}", userId, eventId, reason);
        String key = rejectionsKey(eventId);
        redis.opsForHash().put(key, Long.toString(userId), reason);
        redis.expire(key, REJECTION_TTL);
    }
}
