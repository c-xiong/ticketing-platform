package com.ticketing.ticket.order;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.OrderCancelled;
import com.ticketing.common.events.TicketingEvents.RegistrationHeld;
import com.ticketing.common.events.TicketingEvents.TicketConfirmed;
import com.ticketing.common.messaging.Outbox;
import com.ticketing.common.web.ResourceNotFoundException;

/**
 * Orders: opened when event-service reports a held seat, confirmed by a payment, cancelled when
 * the payment window closes. Each change and the message announcing it are written in one
 * transaction (outbox), so other services hear about exactly the changes that happened.
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orders;
    private final Outbox outbox;
    private final OrderProperties props;
    private final Clock clock;

    OrderService(OrderRepository orders, Outbox outbox, OrderProperties props, Clock clock) {
        this.orders = orders;
        this.outbox = outbox;
        this.props = props;
        this.clock = clock;
    }

    /**
     * A seat is held for a paid event: open its order. Idempotent: a redelivered message finds
     * the order already there and changes nothing.
     */
    @Transactional
    public Optional<Order> open(RegistrationHeld held) {
        Instant expiresAt = held.heldAt().plus(props.paymentWindow());
        Optional<Order> created = orders.insertIfAbsent(held.registrationId(), held.eventId(), held.userId(),
                held.eventTitle(), held.priceCents(), held.currency(), expiresAt);
        created.ifPresent(o -> log.info("Order {} opened for registration {}, pay by {}", o.id(),
                o.registrationId(), o.expiresAt()));
        return created;
    }

    /** Pending → confirmed, with its TicketConfirmed message. The caller holds the row lock. */
    @Transactional
    public Order confirm(Order pending) {
        Order confirmed = orders.transition(pending.id(), OrderStatus.PENDING_PAYMENT, OrderStatus.CONFIRMED, null)
                .orElseThrow(() -> new IllegalStateException("Order " + pending.id() + " is no longer pending"));
        outbox.append(TicketingEvents.TICKET_EVENTS, key(confirmed), new TicketConfirmed(confirmed.id(),
                confirmed.registrationId(), confirmed.eventId(), confirmed.userId(), confirmed.eventTitle(),
                confirmed.amountCents(), confirmed.currency(), clock.instant()));
        return confirmed;
    }

    /** Pending → cancelled because the deadline passed, with its OrderCancelled message. */
    @Transactional
    public Order cancelExpired(Order pending) {
        Order cancelled = orders.transition(pending.id(), OrderStatus.PENDING_PAYMENT, OrderStatus.CANCELLED,
                        Order.PAYMENT_TIMEOUT)
                .orElseThrow(() -> new IllegalStateException("Order " + pending.id() + " is no longer pending"));
        announceCancelled(cancelled);
        return cancelled;
    }

    /**
     * Cancels one batch of orders whose payment window has closed; event-service gives their seats
     * back when it reads the OrderCancelled messages. @return how many were cancelled
     */
    @Transactional
    public int expireDue() {
        List<Order> expired = orders.expireDue(clock.instant(), props.expiryBatch());
        expired.forEach(this::announceCancelled);
        if (!expired.isEmpty()) {
            log.info("Cancelled {} unpaid orders", expired.size());
        }
        return expired.size();
    }

    @Transactional(readOnly = true)
    public List<Order> mine(long userId) {
        return orders.findByUser(userId, 100);
    }

    /** 404 unless the order exists and belongs to this user (no hint that someone else's exists). */
    @Transactional(readOnly = true)
    public Order getOwn(long orderId, long userId) {
        return orders.findById(orderId)
                .filter(o -> o.userId() == userId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
    }

    public boolean isPastDeadline(Order order) {
        return !clock.instant().isBefore(order.expiresAt());
    }

    private void announceCancelled(Order o) {
        outbox.append(TicketingEvents.TICKET_EVENTS, key(o), new OrderCancelled(o.id(), o.registrationId(),
                o.eventId(), o.userId(), o.eventTitle(), o.cancelReason(), clock.instant()));
    }

    /** Messages about one purchase share a key, so they stay in order on one partition. */
    static String key(Order o) {
        return Long.toString(o.registrationId());
    }
}
