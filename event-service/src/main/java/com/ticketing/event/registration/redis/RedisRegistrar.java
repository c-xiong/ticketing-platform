package com.ticketing.event.registration.redis;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.ticketing.common.web.ConflictException;
import com.ticketing.event.registration.Registrar;
import com.ticketing.event.registration.RegistrationResult;
import com.ticketing.event.registration.RegistrationResult.Registered;
import com.ticketing.event.registration.RegistrationService;
import com.ticketing.event.registration.redis.SeatInventory.Reservation;

/**
 * Registration with a Redis gate in front of PostgreSQL.
 *
 * 1. A Lua script in Redis checks and takes a seat for the user (one atomic step). With 1000
 *    people and 100 seats, 900 requests end here with 409 and never touch the database.
 * 2. The admitted requests run the normal database registration: event checks, conditional seat
 *    decrement, unique (event_id, user_id). The database stays the source of truth and the last
 *    line of defence: if Redis ever admitted too many, the database still refuses to oversell.
 * 3. If step 2 fails, the Redis seat is given back (compensation), so Redis and PostgreSQL agree
 *    again. Whatever slips through (a crash between the steps) is fixed by the reconciliation job.
 */
@Component
@ConditionalOnProperty(name = "app.registration.strategy", havingValue = "redis")
public class RedisRegistrar implements Registrar {

    private final SeatInventory inventory;
    private final SeatInventoryLoader loader;
    private final RegistrationService registrations;
    private final RegistrationIdGenerator ids;

    RedisRegistrar(SeatInventory inventory, SeatInventoryLoader loader, RegistrationService registrations,
                   RegistrationIdGenerator ids) {
        this.inventory = inventory;
        this.loader = loader;
        this.registrations = registrations;
        this.ids = ids;
    }

    @Override
    public RegistrationResult register(long eventId, long userId) {
        Reservation reservation = inventory.reserve(eventId, userId);
        if (reservation == Reservation.NOT_LOADED) {
            // No keys: closed, unknown, or open but not loaded (Redis flushed). Ask the database once.
            registrations.requireOpen(eventId, userId);        // throws 404 / NOT_OPEN
            loader.loadIfOpen(eventId);
            reservation = inventory.reserve(eventId, userId);
        }
        switch (reservation) {
            case SOLD_OUT -> throw new ConflictException(RegistrationService.SOLD_OUT, "No seats left for this event");
            case ALREADY_REGISTERED -> throw new ConflictException(RegistrationService.ALREADY_REGISTERED,
                    "You are already registered for this event");
            case NOT_LOADED -> throw new ConflictException(RegistrationService.NOT_OPEN, "Registration is not open");
            case RESERVED -> { }
        }

        try {
            return new Registered(registrations.register(eventId, userId, ids.next()));
        } catch (ConflictException e) {
            compensate(eventId, userId, e.getCode());
            throw e;
        } catch (RuntimeException e) {
            inventory.release(eventId, userId);   // database unavailable etc.: give the seat back
            throw e;
        }
    }

    private void compensate(long eventId, long userId, String code) {
        if (RegistrationService.ALREADY_REGISTERED.equals(code)) {
            return;                                  // the user does hold a seat: Redis is right
        }
        if (RegistrationService.SOLD_OUT.equals(code)) {
            inventory.forget(eventId, userId);       // the database has no seat left: don't put one back
            return;
        }
        inventory.release(eventId, userId);          // e.g. cancelled in between: return the seat
    }
}
