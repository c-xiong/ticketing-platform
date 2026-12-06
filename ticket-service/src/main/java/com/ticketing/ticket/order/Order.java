package com.ticketing.ticket.order;

import java.time.Instant;

/** An order as stored; also what the API returns (it has nothing to hide). */
public record Order(long id, long registrationId, long eventId, long userId, String eventTitle,
                    long amountCents, String currency, OrderStatus status, String cancelReason,
                    Instant expiresAt, Instant createdAt, Instant updatedAt) {

    /** Why an order was cancelled. */
    public static final String PAYMENT_TIMEOUT = "PAYMENT_TIMEOUT";
}
