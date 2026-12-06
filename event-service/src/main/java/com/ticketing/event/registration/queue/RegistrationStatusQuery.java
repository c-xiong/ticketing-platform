package com.ticketing.event.registration.queue;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.ticketing.event.registration.RegistrationRepository;
import com.ticketing.event.registration.redis.SeatInventory;

/** Answers "where does my registration stand?", looking at the database first, then Redis. */
@Component
public class RegistrationStatusQuery {

    private final RegistrationRepository registrations;
    private final SeatInventory inventory;
    private final StringRedisTemplate redis;

    RegistrationStatusQuery(RegistrationRepository registrations, SeatInventory inventory, StringRedisTemplate redis) {
        this.registrations = registrations;
        this.inventory = inventory;
        this.redis = redis;
    }

    public RegistrationStatus of(long eventId, long userId) {
        var row = registrations.find(eventId, userId);
        if (row.isPresent()) {
            return RegistrationStatus.registered(row.get());
        }
        if (inventory.holds(eventId, userId)) {
            return RegistrationStatus.pending();          // queued, the consumer hasn't written it yet
        }
        Object reason = redis.opsForHash().get(RegistrationWriter.rejectionsKey(eventId), Long.toString(userId));
        return reason == null ? RegistrationStatus.none() : RegistrationStatus.rejected(reason.toString());
    }
}
