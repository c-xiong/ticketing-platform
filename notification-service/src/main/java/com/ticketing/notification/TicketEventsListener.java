package com.ticketing.notification;

import java.math.BigDecimal;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.OrderCancelled;
import com.ticketing.common.events.TicketingEvents.PaymentRefunded;
import com.ticketing.common.events.TicketingEvents.TicketConfirmed;
import com.ticketing.common.messaging.Messages;

import tools.jackson.databind.json.JsonMapper;

/**
 * Turns order outcomes into messages for the user. Its own consumer group: it reads every
 * ticket-event independently of event-service, and if this service is down, ordering and paying
 * still work; the emails go out when it is back (Kafka keeps the messages, the offset says where
 * it stopped). That is the reason this is an event and not a synchronous call.
 */
@Component
class TicketEventsListener {

    private static final Logger log = LoggerFactory.getLogger(TicketEventsListener.class);

    private final NotificationService notifications;
    private final JsonMapper json;

    TicketEventsListener(NotificationService notifications, JsonMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    @KafkaListener(id = "notification-service-ticket-events", topics = TicketingEvents.TICKET_EVENTS,
            groupId = "notification-service")
    void onMessage(ConsumerRecord<String, String> record) {
        String type = Messages.type(record);
        UUID messageId = Messages.messageId(record);
        switch (type == null ? "" : type) {
            case "TicketConfirmed" -> {
                TicketConfirmed e = Messages.read(json, record.value(), TicketConfirmed.class);
                notifications.notify(messageId, e.userId(), type, "Your ticket for " + e.eventTitle(),
                        "Payment of " + money(e.amountCents(), e.currency()) + " received. Order " + e.orderId()
                                + " is confirmed.");
            }
            case "OrderCancelled" -> {
                OrderCancelled e = Messages.read(json, record.value(), OrderCancelled.class);
                notifications.notify(messageId, e.userId(), type, "Your seat for " + e.eventTitle() + " was released",
                        "Order " + e.orderId() + " was not paid in time (" + e.reason() + "). You can register again"
                                + " if seats are left.");
            }
            case "PaymentRefunded" -> {
                PaymentRefunded e = Messages.read(json, record.value(), PaymentRefunded.class);
                notifications.notify(messageId, e.userId(), type, "Refund for " + e.eventTitle(),
                        "Your payment of " + money(e.amountCents(), e.currency()) + " for order " + e.orderId()
                                + " is being refunded (" + e.reason() + ").");
            }
            default -> log.debug("Ignoring {} on {}", type, record.topic());
        }
    }

    /** 2500, "CHF" → "CHF 25.00". BigDecimal with scale 2: exact, no floating point. */
    static String money(long cents, String currency) {
        return currency + " " + BigDecimal.valueOf(cents, 2).toPlainString();
    }
}
