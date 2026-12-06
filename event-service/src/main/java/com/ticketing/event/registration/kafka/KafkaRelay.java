package com.ticketing.event.registration.kafka;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.ticketing.event.registration.queue.QueueProperties;
import com.ticketing.event.registration.queue.RegistrationMessage;
import com.ticketing.event.registration.queue.StreamConsumer;

import tools.jackson.databind.json.JsonMapper;

/**
 * Moves registration messages from the Redis stream to Kafka: the stream is the outbox.
 *
 * Why not send to Kafka straight from the request? Then "take the seat in Redis" and "publish to
 * Kafka" are two writes to two systems, and a crash between them leaves a seat taken with no
 * message (or, the other way round, a message for a seat that isn't taken). Here the Lua script
 * writes the seat and the stream entry atomically, and this relay acknowledges a stream entry only
 * after Kafka has acknowledged the send (acks=all). A crash in between sends the message again:
 * a duplicate in Kafka, which the idempotent consumer absorbs. At-least-once, never lost.
 *
 * Keyed by event id: all messages of one event go to the same partition, so one consumer writes
 * them and the consumers don't contend for the same seat row.
 */
@Component
@ConditionalOnProperty(name = "app.registration.strategy", havingValue = "kafka")
class KafkaRelay implements StreamConsumer.Handler {

    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;
    private final QueueProperties props;

    KafkaRelay(KafkaTemplate<String, String> kafka, JsonMapper json, QueueProperties props) {
        this.kafka = kafka;
        this.json = json;
        this.props = props;
    }

    @Override
    public void handle(Map<String, String> fields) throws Exception {
        RegistrationMessage message = RegistrationMessage.fromFields(fields);
        kafka.send(props.topic(), Long.toString(message.eventId()), json.writeValueAsString(message))
                .get(10, TimeUnit.SECONDS);   // wait for the broker's ack before the stream entry is acked
    }

    @Override
    public void onDead(Map<String, String> fields) {
        // Only invalid entries die here (see maxDeliveries); there is no seat to give back.
    }

    /** Kafka being down is not a reason to give up: keep retrying until it is back. */
    @Override
    public int maxDeliveries(int configured) {
        return Integer.MAX_VALUE;
    }
}
