package com.ticketing.event.registration.queue;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The asynchronous registration strategies (redis-stream, kafka).
 *
 * @param stream          Redis stream the Lua script appends to
 * @param deadStream      where messages go that can never be processed (dead letters)
 * @param group           consumer group reading the stream; each instance is one consumer in it
 * @param consumerEnabled start the background consumer (tests turn it off and drive it by hand)
 * @param block           how long one read waits for new messages
 * @param claimIdle       a message delivered but not acknowledged for this long is taken over:
 *                        its consumer probably crashed
 * @param claimInterval   how often to look for such messages
 * @param maxDeliveries   deliveries before a failing message is dead-lettered
 * @param topic           Kafka topic (kafka strategy)
 */
@ConfigurationProperties("app.registration.queue")
public record QueueProperties(String stream, String deadStream, String group, boolean consumerEnabled,
                              Duration block, Duration claimIdle, Duration claimInterval, int maxDeliveries,
                              String topic) {

    public String deadTopic() {
        return topic + ".DLT";
    }
}
