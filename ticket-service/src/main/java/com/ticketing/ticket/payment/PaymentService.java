package com.ticketing.ticket.payment;

import java.time.Clock;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.PaymentRefunded;
import com.ticketing.common.messaging.Outbox;
import com.ticketing.ticket.order.Order;
import com.ticketing.ticket.order.OrderRepository;
import com.ticketing.ticket.order.OrderService;

/**
 * Applies a payment notification to its order, exactly once per idempotency key, in one transaction:
 *
 * <ol>
 *   <li>claim the key in payments (a repeat stops here and returns the stored outcome);</li>
 *   <li>lock the order row (a concurrent expiry scan skips it; another payment waits);</li>
 *   <li>decide: confirm if it is pending and in time; otherwise refund;</li>
 *   <li>write the order change, the outcome and the messages (outbox) together.</li>
 * </ol>
 *
 * The provider retries until it gets a 2xx, so every outcome, refunds included, is answered 200.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    /** The answer to one notification. {@code replayed}: this key was processed before. */
    public record WebhookResult(PaymentOutcome outcome, long orderId, boolean replayed) { }

    private final PaymentRepository payments;
    private final OrderRepository orders;
    private final OrderService orderService;
    private final Outbox outbox;
    private final Clock clock;

    PaymentService(PaymentRepository payments, OrderRepository orders, OrderService orderService,
                   Outbox outbox, Clock clock) {
        this.payments = payments;
        this.orders = orders;
        this.orderService = orderService;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional
    public WebhookResult handle(String idempotencyKey, PaymentNotification n) {
        Optional<Long> claimed = payments.claim(idempotencyKey, n);
        if (claimed.isEmpty()) {
            PaymentRepository.StoredPayment seen = payments.findByKey(idempotencyKey).orElseThrow();
            log.info("Payment notification {} replayed: {}", idempotencyKey, seen.outcome());
            return new WebhookResult(seen.outcome(), seen.orderId(), true);
        }
        PaymentOutcome outcome = apply(n);
        payments.recordOutcome(claimed.get(), outcome);
        log.info("Payment {} for order {}: {}", n.paymentId(), n.orderId(), outcome);
        return new WebhookResult(outcome, n.orderId(), false);
    }

    private PaymentOutcome apply(PaymentNotification n) {
        Optional<Order> found = orders.lockById(n.orderId());
        if (found.isEmpty()) {
            return PaymentOutcome.UNKNOWN_ORDER;
        }
        Order order = found.get();
        if (!PaymentNotification.SUCCEEDED.equals(n.status())) {
            return PaymentOutcome.PAYMENT_FAILED;    // no money moved; the order stays as it is
        }
        if (n.amountCents() != order.amountCents() || !order.currency().equals(n.currency())) {
            return refund(order, n, PaymentOutcome.REFUNDED_AMOUNT_MISMATCH);
        }
        return switch (order.status()) {
            case PENDING_PAYMENT -> {
                if (orderService.isPastDeadline(order)) {
                    // The deadline passed and the scan hasn't run yet: the deadline wins, not the scan's timing.
                    Order cancelled = orderService.cancelExpired(order);
                    yield refund(cancelled, n, PaymentOutcome.REFUNDED_ORDER_EXPIRED);
                }
                orderService.confirm(order);
                yield PaymentOutcome.CONFIRMED;
            }
            case CANCELLED -> refund(order, n, PaymentOutcome.REFUNDED_ORDER_EXPIRED);
            case CONFIRMED -> refund(order, n, PaymentOutcome.REFUNDED_ALREADY_PAID);
        };
    }

    /**
     * The money can't be kept: announce a refund. A real integration would call the provider's
     * refund API from a consumer of this message (so the call is retried, not lost with a crash).
     */
    private PaymentOutcome refund(Order order, PaymentNotification n, PaymentOutcome reason) {
        outbox.append(TicketingEvents.TICKET_EVENTS, Long.toString(order.registrationId()),
                new PaymentRefunded(order.id(), order.registrationId(), order.eventId(), order.userId(),
                        order.eventTitle(), n.paymentId(), n.amountCents(), n.currency(), reason.name(),
                        clock.instant()));
        return reason;
    }
}
