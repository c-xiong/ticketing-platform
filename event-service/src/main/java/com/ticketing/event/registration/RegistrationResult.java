package com.ticketing.event.registration;

import com.ticketing.event.registration.RegistrationRepository.Registration;

/** What a registration request achieved by the time the HTTP response is sent. */
public sealed interface RegistrationResult {

    /** The row is in the database (synchronous strategies). HTTP 201. */
    record Registered(Registration registration) implements RegistrationResult { }

    /**
     * The seat is held in Redis and a message to write the registration is queued (asynchronous
     * strategies). The database row follows shortly. HTTP 202.
     */
    record Pending(long eventId, long userId) implements RegistrationResult { }
}
