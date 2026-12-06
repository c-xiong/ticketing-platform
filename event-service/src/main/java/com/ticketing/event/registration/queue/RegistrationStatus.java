package com.ticketing.event.registration.queue;

import com.ticketing.event.registration.RegistrationRepository.Registration;

/**
 * Where a user's registration for an event stands. With the asynchronous strategies the answer
 * to POST is only "PENDING"; clients follow up here.
 *
 * @param status       REGISTERED (row in the database), PENDING (seat held in Redis, row not
 *                     written yet), REJECTED (the queued registration was refused) or NONE
 * @param registration the row, when REGISTERED
 * @param reason       why, when REJECTED (SOLD_OUT, REGISTRATION_NOT_OPEN, NOT_FOUND, FAILED)
 */
public record RegistrationStatus(String status, Registration registration, String reason) {

    public static final String REGISTERED = "REGISTERED";
    public static final String PENDING = "PENDING";
    public static final String REJECTED = "REJECTED";
    public static final String NONE = "NONE";

    public static RegistrationStatus registered(Registration registration) {
        return new RegistrationStatus(REGISTERED, registration, null);
    }

    public static RegistrationStatus pending() {
        return new RegistrationStatus(PENDING, null, null);
    }

    public static RegistrationStatus rejected(String reason) {
        return new RegistrationStatus(REJECTED, null, reason);
    }

    public static RegistrationStatus none() {
        return new RegistrationStatus(NONE, null, null);
    }
}
