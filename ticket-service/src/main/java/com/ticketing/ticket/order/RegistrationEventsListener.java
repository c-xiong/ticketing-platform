package com.ticketing.ticket.order;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.RegistrationHeld;
import com.ticketing.common.messaging.Messages;
import com.ticketing.common.messaging.MessagingAutoConfiguration;

import tools.jackson.databind.json.JsonMapper;

/**
 * Opens an order for every seat held for a paid event. At-least-once delivery is fine: the
 * unique registration_id makes a repeat a no-op.
 */
@Configuration(proxyBeanMethods = false)
class RegistrationEventsListener {

    private static final Logger log = LoggerFactory.getLogger(RegistrationEventsListener.class);

    private final OrderService orders;
    private final JsonMapper json;

    RegistrationEventsListener(OrderService orders, JsonMapper json) {
        this.orders = orders;
        this.json = json;
    }

    @KafkaListener(id = "ticket-service-registration-events", topics = TicketingEvents.REGISTRATION_EVENTS,
            groupId = "ticket-service")
    void onMessage(ConsumerRecord<String, String> record) {
        String type = Messages.type(record);
        if ("RegistrationHeld".equals(type)) {
            orders.open(Messages.read(json, record.value(), RegistrationHeld.class));
        } else {
            log.debug("Ignoring {} on {}", type, record.topic());
        }
    }

    /**
     * Every topic this service produces to or consumes from, with the shared partition count:
     * whichever service starts first creates them (see TicketingEvents.PARTITIONS).
     */
    @Bean
    NewTopic ticketEventsTopic() {
        return topic(TicketingEvents.TICKET_EVENTS);
    }

    @Bean
    NewTopic registrationEventsTopic() {
        return topic(TicketingEvents.REGISTRATION_EVENTS);
    }

    @Bean
    NewTopic registrationEventsDeadLetterTopic() {
        return topic(TicketingEvents.REGISTRATION_EVENTS + MessagingAutoConfiguration.DEAD_LETTER_SUFFIX);
    }

    private static NewTopic topic(String name) {
        return TopicBuilder.name(name).partitions(TicketingEvents.PARTITIONS).replicas(1).build();
    }
}
