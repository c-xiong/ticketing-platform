package com.ticketing.event.registration.queue;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import com.ticketing.common.web.ConflictException;
import com.ticketing.event.registration.Registrar;
import com.ticketing.event.registration.RegistrationResult;
import com.ticketing.event.registration.RegistrationResult.Pending;
import com.ticketing.event.registration.RegistrationService;
import com.ticketing.event.registration.redis.SeatInventory;
import com.ticketing.event.registration.redis.SeatInventory.Reservation;
import com.ticketing.event.registration.redis.SeatInventoryLoader;

/**
 * Asynchronous registration: one Lua script takes the seat in Redis and appends a message to a
 * Redis stream, and the request is answered right away (202). A consumer writes the database row
 * later: directly from the stream (redis-stream), or after a relay has moved the message to
 * Kafka (kafka).
 *
 * Seat and message are created by the same script, so there is never a seat without a message
 * or a message without a seat. Compare with "DECR in Redis, then send to Kafka": two systems,
 * two steps, and a crash in between loses the message (the dual-write problem).
 */
@Component
@ConditionalOnExpression("'${app.registration.strategy:conditional}' matches 'redis-stream|kafka'")
public class QueueingRegistrar implements Registrar {

    private final SeatInventory inventory;
    private final SeatInventoryLoader loader;
    private final RegistrationService registrations;
    private final QueueProperties props;

    QueueingRegistrar(SeatInventory inventory, SeatInventoryLoader loader, RegistrationService registrations,
                      QueueProperties props) {
        this.inventory = inventory;
        this.loader = loader;
        this.registrations = registrations;
        this.props = props;
    }

    @Override
    public RegistrationResult register(long eventId, long userId) {
        Reservation reservation = inventory.reserveAndEnqueue(eventId, userId, props.stream());
        if (reservation == Reservation.NOT_LOADED) {
            registrations.requireOpen(eventId, userId);        // 404 / NOT_OPEN
            loader.loadIfOpen(eventId);
            reservation = inventory.reserveAndEnqueue(eventId, userId, props.stream());
        }
        return switch (reservation) {
            case RESERVED -> new Pending(eventId, userId);
            case SOLD_OUT -> throw new ConflictException(RegistrationService.SOLD_OUT, "No seats left for this event");
            case ALREADY_REGISTERED -> throw new ConflictException(RegistrationService.ALREADY_REGISTERED,
                    "You are already registered for this event");
            case NOT_LOADED -> throw new ConflictException(RegistrationService.NOT_OPEN, "Registration is not open");
        };
    }
}
