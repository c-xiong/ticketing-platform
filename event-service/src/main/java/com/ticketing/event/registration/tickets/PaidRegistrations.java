package com.ticketing.event.registration.tickets;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.event.registration.RegistrationRepository;
import com.ticketing.event.registration.RegistrationRepository.Registration;
import com.ticketing.event.registration.SeatRepository;
import com.ticketing.event.registration.redis.SeatInventoryLoader;

/**
 * event-service's side of the purchase saga: the order's outcome, as ticket-service reports it.
 *
 * Both operations are conditional on the registration still being PENDING_PAYMENT, which makes
 * them idempotent (a redelivered message changes nothing) and makes the order of the two harmless
 * (a cancel that arrives after a confirm doesn't remove a paid registration).
 */
@Service
public class PaidRegistrations {

    private static final Logger log = LoggerFactory.getLogger(PaidRegistrations.class);

    private final RegistrationRepository registrations;
    private final SeatRepository seats;
    private final SeatInventoryLoader seatGate;

    PaidRegistrations(RegistrationRepository registrations, SeatRepository seats, SeatInventoryLoader seatGate) {
        this.registrations = registrations;
        this.seats = seats;
        this.seatGate = seatGate;
    }

    /** The order was paid. @return true if this call confirmed it */
    @Transactional
    public boolean confirm(long registrationId) {
        return registrations.confirm(registrationId);
    }

    /**
     * The order will never be paid: delete the held registration and give its seat back, in the
     * database (same transaction) and in the Redis gate (after commit), so someone else can have it.
     * This is the compensating step of the saga.
     *
     * @return true if this call released the seat
     */
    @Transactional
    public boolean release(long registrationId) {
        Optional<Registration> deleted = registrations.deletePending(registrationId);
        if (deleted.isEmpty()) {
            return false;   // already released, confirmed, or never existed
        }
        Registration r = deleted.get();
        if (!seats.adjustRemaining(r.eventId(), 1)) {
            throw new IllegalStateException("No seat counter for event " + r.eventId());
        }
        seatGate.releaseAfterCommit(r.eventId(), r.userId());
        log.info("Released the seat of unpaid registration {} (event {}, user {})", r.id(), r.eventId(), r.userId());
        return true;
    }
}
