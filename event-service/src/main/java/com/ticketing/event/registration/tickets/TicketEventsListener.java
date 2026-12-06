package com.ticketing.event.registration.tickets;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.OrderCancelled;
import com.ticketing.common.events.TicketingEvents.TicketConfirmed;
import com.ticketing.common.messaging.Messages;

import tools.jackson.databind.json.JsonMapper;

/**
 * Consumes ticket-service's order outcomes: TicketConfirmed makes the registration final,
 * OrderCancelled gives its seat back. Other types on the topic (PaymentRefunded) are not ours.
 *
 * Delivery is at-least-once; {@link PaidRegistrations} is idempotent, so no processed-message
 * table is needed here.
 */
@Component
@ConditionalOnProperty(name = "app.ticket-events.enabled", havingValue = "true", matchIfMissing = true)
class TicketEventsListener {

    private static final Logger log = LoggerFactory.getLogger(TicketEventsListener.class);

    private final PaidRegistrations paid;
    private final JsonMapper json;

    TicketEventsListener(PaidRegistrations paid, JsonMapper json) {
        this.paid = paid;
        this.json = json;
    }

    @KafkaListener(id = "event-service-ticket-events", topics = TicketingEvents.TICKET_EVENTS, groupId = "event-service")
    void onMessage(ConsumerRecord<String, String> record) {
        String type = Messages.type(record);
        switch (type == null ? "" : type) {
            case "TicketConfirmed" -> {
                TicketConfirmed event = Messages.read(json, record.value(), TicketConfirmed.class);
                paid.confirm(event.registrationId());
            }
            case "OrderCancelled" -> {
                OrderCancelled event = Messages.read(json, record.value(), OrderCancelled.class);
                paid.release(event.registrationId());
            }
            default -> log.debug("Ignoring {} on {}", type, record.topic());
        }
    }
}
