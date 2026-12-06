package com.ticketing.event.registration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import com.ticketing.event.registration.RegistrationResult.Registered;

/** Every request goes straight to the database (with whichever SeatAllocator is configured). */
@Component
@ConditionalOnExpression("!('${app.registration.strategy:conditional}' matches 'redis|redis-stream|kafka')")
class DatabaseRegistrar implements Registrar {

    private final RegistrationService registrations;

    DatabaseRegistrar(RegistrationService registrations) {
        this.registrations = registrations;
    }

    @Override
    public RegistrationResult register(long eventId, long userId) {
        return new Registered(registrations.register(eventId, userId));
    }
}
