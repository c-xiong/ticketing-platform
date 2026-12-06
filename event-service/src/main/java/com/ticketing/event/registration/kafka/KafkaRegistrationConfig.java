package com.ticketing.event.registration.kafka;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import com.ticketing.event.registration.queue.QueueProperties;

/**
 * Topics of the kafka strategy. Error handling is the shared one (common's
 * MessagingAutoConfiguration): a record whose processing throws is retried twice, 500 ms apart,
 * in the same consumer (later records of its partition wait). After that, or at once for an
 * unreadable record, it goes to the dead-letter topic with the exception in its headers, and the
 * consumer moves on. Nothing is dropped silently.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.registration.strategy", havingValue = "kafka")
class KafkaRegistrationConfig {

    static final int PARTITIONS = 3;

    @Bean
    NewTopic registrationRequestsTopic(QueueProperties props) {
        return TopicBuilder.name(props.topic()).partitions(PARTITIONS).replicas(1).build();
    }

    @Bean
    NewTopic registrationRequestsDeadLetterTopic(QueueProperties props) {
        return TopicBuilder.name(props.deadTopic()).partitions(PARTITIONS).replicas(1).build();
    }
}
