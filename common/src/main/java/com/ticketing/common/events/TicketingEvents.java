package com.ticketing.common.events;

import java.time.Instant;

/**
 * The messages the services exchange through Kafka: topic names and payloads, shared as Java
 * records because all services live in one repository. Payloads are JSON; the record's simple
 * name travels in the "type" header, and a unique id per message in the "messageId" header.
 *
 * Every message is keyed by registration id, so all messages about one purchase land in the same
 * partition and are consumed in the order they were written.
 *
 * Adding a field is safe (consumers ignore unknown fields). Renaming or removing one is not:
 * old messages are still in the topic. A schema registry would enforce this; here it's a rule.
 */
public final class TicketingEvents {

    /** event-service → ticket-service: a seat was taken for a paid event and waits for payment. */
    public static final String REGISTRATION_EVENTS = "registration-events";

    /** ticket-service → event-service, notification-service: what happened to the order. */
    public static final String TICKET_EVENTS = "ticket-events";

    /**
     * Partitions of every topic. Each service declares the topics it produces AND the ones it
     * consumes with this count, so whichever service starts first creates them right. (A consumer
     * that let the broker auto-create its topic would get 1 partition; raising it later is only
     * seen by running consumers at their next metadata refresh, and it moves keys to other
     * partitions.) Consumers are also configured not to auto-create topics at all.
     */
    public static final int PARTITIONS = 3;

    public static final String TYPE_HEADER = "type";
    public static final String MESSAGE_ID_HEADER = "messageId";

    private TicketingEvents() {
    }

    /** Seat held for a paid event; the order must be paid within the payment window from heldAt. */
    public record RegistrationHeld(long registrationId, long eventId, long userId, String eventTitle,
                                   long priceCents, String currency, Instant heldAt) { }

    /** Payment accepted: the registration is final. */
    public record TicketConfirmed(long orderId, long registrationId, long eventId, long userId,
                                  String eventTitle, long amountCents, String currency, Instant confirmedAt) { }

    /** The order will never be paid (it expired): the seat must be given back. */
    public record OrderCancelled(long orderId, long registrationId, long eventId, long userId,
                                 String eventTitle, String reason, Instant cancelledAt) { }

    /** A payment that arrived for an order that can't take it (expired, already paid) was refunded. */
    public record PaymentRefunded(long orderId, long registrationId, long eventId, long userId,
                                  String eventTitle, String paymentId, long amountCents, String currency,
                                  String reason, Instant refundedAt) { }
}
