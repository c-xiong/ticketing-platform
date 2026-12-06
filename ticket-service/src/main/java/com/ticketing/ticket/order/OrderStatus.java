package com.ticketing.ticket.order;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The order state machine:
 *
 * <pre>
 *   PENDING_PAYMENT ──paid in time──▶ CONFIRMED
 *         │
 *         └──── deadline passed ───▶ CANCELLED
 * </pre>
 *
 * CONFIRMED and CANCELLED are final. Every change goes through {@link #requireMoveTo}, and the
 * SQL that applies it also says "WHERE status = &lt;from&gt;", so a transition is refused both when
 * the code asks for an illegal one and when another transaction changed the order first.
 */
public enum OrderStatus {
    PENDING_PAYMENT, CONFIRMED, CANCELLED;

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED = Map.of(
            PENDING_PAYMENT, EnumSet.of(CONFIRMED, CANCELLED),
            CONFIRMED, EnumSet.noneOf(OrderStatus.class),
            CANCELLED, EnumSet.noneOf(OrderStatus.class));

    public boolean canMoveTo(OrderStatus next) {
        return ALLOWED.get(this).contains(next);
    }

    public void requireMoveTo(OrderStatus next) {
        if (!canMoveTo(next)) {
            throw new IllegalStateException("Illegal order transition " + this + " → " + next);
        }
    }

    public boolean isFinal() {
        return ALLOWED.get(this).isEmpty();
    }
}
