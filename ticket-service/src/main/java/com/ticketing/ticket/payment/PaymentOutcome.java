package com.ticketing.ticket.payment;

/** What we did with one payment notification. Stored, so a retry gets the same answer. */
public enum PaymentOutcome {
    /** Paid in time: the order is confirmed. */
    CONFIRMED,
    /** The provider reports a failed payment: nothing changes, the user may try again in time. */
    PAYMENT_FAILED,
    /** Money arrived after the payment window closed: the seat is gone, the money goes back. */
    REFUNDED_ORDER_EXPIRED,
    /** A second payment for an order that was already paid. */
    REFUNDED_ALREADY_PAID,
    /** The amount or currency doesn't match the order. */
    REFUNDED_AMOUNT_MISMATCH,
    /** No such order here. Recorded for manual follow-up. */
    UNKNOWN_ORDER;

    public boolean isRefund() {
        return name().startsWith("REFUNDED");
    }
}
