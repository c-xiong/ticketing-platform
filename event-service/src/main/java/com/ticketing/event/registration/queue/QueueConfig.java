package com.ticketing.event.registration.queue;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The Redis stream consumer of the asynchronous strategies. What it does with a message depends
 * on the strategy: redis-stream writes the database ({@link #databaseWriter}), kafka forwards
 * the message to Kafka ({@code KafkaRelay}), whose listener then writes the database.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QueueProperties.class)
class QueueConfig {

    @Bean
    @ConditionalOnProperty(name = "app.registration.strategy", havingValue = "redis-stream")
    StreamConsumer.Handler databaseWriter(RegistrationWriter writer) {
        return new StreamConsumer.Handler() {
            @Override
            public void handle(Map<String, String> fields) {
                writer.write(RegistrationMessage.fromFields(fields));
            }

            @Override
            public void onDead(Map<String, String> fields) {
                writer.abandon(RegistrationMessage.fromFields(fields));   // give the seat back
            }
        };
    }

    @Bean
    @ConditionalOnExpression("'${app.registration.strategy:conditional}' matches 'redis-stream|kafka'")
    StreamConsumer registrationStreamConsumer(StringRedisTemplate redis, QueueProperties props,
                                              StreamConsumer.Handler handler, MeterRegistry meters,
                                              @Value("${app.instance-id:local}") String instanceId) {
        StreamConsumer consumer = new StreamConsumer(redis, props, instanceId, handler, meters);
        consumer.ensureGroup();
        return consumer;
    }

    @Bean
    @ConditionalOnExpression("'${app.registration.strategy:conditional}' matches 'redis-stream|kafka' "
            + "and ${app.registration.queue.consumer-enabled:true}")
    StreamConsumerRunner registrationStreamConsumerRunner(StreamConsumer consumer, QueueProperties props) {
        return new StreamConsumerRunner(consumer, props);
    }
}
