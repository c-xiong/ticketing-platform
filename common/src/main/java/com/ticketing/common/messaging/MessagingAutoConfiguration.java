package com.ticketing.common.messaging;

import org.springframework.beans.factory.ObjectProvider;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.FixedBackOff;

import tools.jackson.databind.json.JsonMapper;

/** Kafka error handling and the transactional outbox, for the services that use Kafka. */
@AutoConfiguration
@ConditionalOnClass({KafkaTemplate.class, JdbcClient.class})
@EnableConfigurationProperties(OutboxProperties.class)
public class MessagingAutoConfiguration {

    /** Suffix of the dead-letter topic of every consumed topic. */
    public static final String DEAD_LETTER_SUFFIX = ".DLT";

    /**
     * Used by every @KafkaListener. A record whose processing throws is retried twice, 500 ms
     * apart, in place (later records of its partition wait, so their order is kept). Then, or at
     * once for an {@link InvalidMessageException}, it is published to "&lt;topic&gt;.DLT" with the
     * exception in its headers, and the consumer moves on. Nothing is dropped silently.
     */
    @Bean
    @ConditionalOnMissingBean(CommonErrorHandler.class)
    CommonErrorHandler deadLetterErrorHandler(KafkaOperations<Object, Object> kafka) {
        // Partition -1: let the key choose the partition, so the DLT may have any number of them.
        var recoverer = new DeadLetterPublishingRecoverer(kafka,
                (record, exception) -> new TopicPartition(record.topic() + DEAD_LETTER_SUFFIX, -1));
        var handler = new DefaultErrorHandler(recoverer, new FixedBackOff(500L, 2L));
        handler.addNotRetryableExceptions(InvalidMessageException.class);   // retrying can't fix it
        return handler;
    }

    @Bean
    @ConditionalOnExpression("${app.outbox.enabled:false}")
    OutboxTracing outboxTracing(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        Tracer t = tracer.getIfAvailable();
        Propagator p = propagator.getIfAvailable();
        return t == null || p == null ? OutboxTracing.none() : new OutboxTracing(t, p);
    }

    @Bean
    @ConditionalOnExpression("${app.outbox.enabled:false}")
    Outbox outbox(JdbcClient jdbc, JsonMapper json, OutboxTracing tracing) {
        return new Outbox(jdbc, json, tracing);
    }

    @Bean
    @ConditionalOnExpression("${app.outbox.enabled:false} and ${app.outbox.relay-enabled:true}")
    OutboxRelay outboxRelay(JdbcClient jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka,
                            OutboxProperties props, OutboxTracing tracing) {
        return new OutboxRelay(jdbc, tx, kafka, props, tracing);
    }

    /**
     * outbox.backlog: rows not yet published. Normally near 0; a rising line means Kafka is down
     * or the relay is stuck, and the business changes are piling up unannounced.
     */
    @Bean
    @ConditionalOnExpression("${app.outbox.enabled:false}")
    MeterBinder outboxBacklog(JdbcClient jdbc) {
        return registry -> Gauge.builder("outbox.backlog", () -> {
                    try {
                        return jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL")
                                .query(Long.class).single();
                    } catch (RuntimeException e) {
                        return Double.NaN;   // database unreachable: no value rather than a wrong one
                    }
                })
                .description("Outbox rows waiting to be published")
                .register(registry);
    }
}
