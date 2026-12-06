package com.ticketing.event.registration.kafka;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import com.ticketing.event.registration.queue.QueueProperties;
import com.ticketing.event.registration.queue.RegistrationMessage.InvalidMessageException;

/**
 * Topics and error handling of the kafka strategy.
 *
 * A record whose processing throws is retried twice, 500 ms apart, in the same consumer (it keeps
 * its place in the partition, so later records of that partition wait). After that, or at once
 * for an unreadable record, it is published to the dead-letter topic with the exception in its
 * headers, and the consumer moves on. Nothing is dropped silently.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.registration.strategy", havingValue = "kafka")
class KafkaRegistrationConfig {

    static final int PARTITIONS = 3;

    @Bean
    NewTopic registrationRequestsTopic(QueueProperties props) {
        return TopicBuilder.name(props.topic()).partitions(PARTITIONS).replicas(1).build();
    }

    /** Same partition count: a dead record goes to the partition with the number it came from. */
    @Bean
    NewTopic registrationRequestsDeadLetterTopic(QueueProperties props) {
        return TopicBuilder.name(props.deadTopic()).partitions(PARTITIONS).replicas(1).build();
    }

    @Bean
    CommonErrorHandler registrationErrorHandler(KafkaOperations<Object, Object> kafka, QueueProperties props) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka,
                (record, exception) -> new TopicPartition(props.deadTopic(), record.partition()));
        var handler = new DefaultErrorHandler(recoverer, new FixedBackOff(500L, 2L));
        handler.addNotRetryableExceptions(InvalidMessageException.class);   // retrying can't fix it
        return handler;
    }
}
