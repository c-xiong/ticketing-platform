package com.ticketing.event.registration;

import java.time.Clock;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.RegistrationHeld;
import com.ticketing.common.messaging.Outbox;
import com.ticketing.common.web.ConflictException;
import com.ticketing.common.web.ResourceNotFoundException;
import com.ticketing.event.domain.Event;
import com.ticketing.event.domain.EventService;
import com.ticketing.event.domain.EventStatus;
import com.ticketing.event.registration.RegistrationRepository.MyRegistration;
import com.ticketing.event.registration.RegistrationRepository.Registration;

/**
 * Registering for an event. Two rules must hold under any amount of concurrency:
 *   1. never more registrations than seats  -> SeatAllocator takes the seat atomically;
 *   2. at most one registration per user     -> unique constraint (event_id, user_id).
 * Both writes happen in one transaction: if the insert fails, the seat is given back by the rollback.
 *
 * For a paid event the registration starts as PENDING_PAYMENT, holding its seat, and a
 * RegistrationHeld message goes into the outbox in the same transaction; ticket-service then
 * opens an order for it. See {@link com.ticketing.event.registration.tickets.TicketEventsListener}
 * for how the order's outcome comes back.
 */
@Service
public class RegistrationService {

    public static final String SOLD_OUT = "SOLD_OUT";
    public static final String ALREADY_REGISTERED = "ALREADY_REGISTERED";
    public static final String NOT_OPEN = "REGISTRATION_NOT_OPEN";

    /** All prices are in this currency. */
    public static final String CURRENCY = "CHF";

    private final EventService events;
    private final SeatRepository seats;
    private final RegistrationRepository registrations;
    private final SeatAllocator allocator;
    private final Clock clock;
    private final Outbox outbox;

    RegistrationService(EventService events, SeatRepository seats, RegistrationRepository registrations,
                        SeatAllocator allocator, Clock clock, Outbox outbox) {
        this.events = events;
        this.seats = seats;
        this.registrations = registrations;
        this.allocator = allocator;
        this.clock = clock;
        this.outbox = outbox;
    }

    @Transactional
    public Registration register(long eventId, long userId) {
        return register(eventId, userId, null);
    }

    /**
     * @param id the registration id, if the caller generated one already; null = database sequence
     */
    @Transactional
    public Registration register(long eventId, long userId, Long id) {
        Event event = requireOpen(eventId, userId);
        // Fast path: an obvious repeat doesn't need to take a seat first. Not a guarantee on its
        // own (two requests can both pass it); the unique constraint below is.
        if (registrations.exists(eventId, userId)) {
            throw alreadyRegistered();
        }
        if (!allocator.tryTake(eventId)) {
            throw new ConflictException(SOLD_OUT, "No seats left for this event");
        }
        Registration saved;
        try {
            saved = registrations.insert(id, eventId, userId,
                    event.isPaid() ? RegistrationRepository.PENDING_PAYMENT : RegistrationRepository.CONFIRMED);
        } catch (DuplicateKeyException e) {
            // A concurrent request from the same user got in first. Throwing rolls back our seat.
            throw alreadyRegistered();
        }
        if (event.isPaid()) {
            // Same transaction as the seat and the row: the message exists if and only if they do.
            outbox.append(TicketingEvents.REGISTRATION_EVENTS, Long.toString(saved.id()),
                    new RegistrationHeld(saved.id(), eventId, userId, event.getTitle(), event.getPriceCents(),
                            CURRENCY, saved.createdAt()));
        }
        return saved;
    }

    /** 404 for unknown ids and other people's drafts; 409 NOT_OPEN unless published and not started. */
    @Transactional(readOnly = true)
    public Event requireOpen(long eventId, long userId) {
        Event event = events.getVisible(eventId, userId);
        if (event.getStatus() != EventStatus.PUBLISHED) {
            throw new ConflictException(NOT_OPEN, "Registration is only open for published events");
        }
        if (!event.getStartsAt().isAfter(clock.instant())) {
            throw new ConflictException(NOT_OPEN, "The event has already started");
        }
        return event;
    }

    @Transactional(readOnly = true)
    public List<MyRegistration> mine(long userId) {
        return registrations.findMine(userId, 100);
    }

    /** Seats still free. Public for published events, like the event itself. */
    @Transactional(readOnly = true)
    public Availability availability(long eventId, Long userId) {
        Event event = events.getVisible(eventId, userId);
        int remaining = seats.remaining(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId));
        return new Availability(eventId, event.getCapacity(), remaining);
    }

    public record Availability(long eventId, int capacity, int remaining) { }

    static ConflictException alreadyRegistered() {
        return new ConflictException(ALREADY_REGISTERED, "You are already registered for this event");
    }
}
