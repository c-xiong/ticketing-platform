package com.ticketing.event.registration.tickets;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.messaging.MessagingAutoConfiguration;

/**
 * The topics this service produces to and consumes from, created at startup if missing, with the
 * shared partition count (see {@link TicketingEvents#PARTITIONS}: whichever service starts first
 * must create them right). Same switch as the listener: tests without Kafka declare no topics,
 * so Spring doesn't try to reach a broker while starting.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.ticket-events.enabled", havingValue = "true", matchIfMissing = true)
class TicketEventsTopics {

    @Bean
    NewTopic registrationEventsTopic() {
        return topic(TicketingEvents.REGISTRATION_EVENTS);
    }

    @Bean
    NewTopic ticketEventsTopic() {
        return topic(TicketingEvents.TICKET_EVENTS);
    }

    @Bean
    NewTopic ticketEventsDeadLetterTopic() {
        return topic(TicketingEvents.TICKET_EVENTS + MessagingAutoConfiguration.DEAD_LETTER_SUFFIX);
    }

    private static NewTopic topic(String name) {
        return TopicBuilder.name(name).partitions(TicketingEvents.PARTITIONS).replicas(1).build();
    }
}
