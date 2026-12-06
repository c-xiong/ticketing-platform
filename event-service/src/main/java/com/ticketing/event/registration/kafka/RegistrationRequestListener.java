package com.ticketing.event.registration.kafka;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.ticketing.event.registration.queue.RegistrationMessage;
import com.ticketing.event.registration.queue.RegistrationMessage.InvalidMessageException;
import com.ticketing.event.registration.queue.RegistrationWriter;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes registrations from Kafka to the database. Offsets are committed after the listener
 * returns, so a crash before that delivers the message again; {@link RegistrationWriter} is
 * idempotent. Failures are retried a few times, then the record goes to the dead-letter topic
 * (see {@link KafkaRegistrationConfig}); an unreadable record goes there at once.
 */
@Component
@ConditionalOnProperty(name = "app.registration.strategy", havingValue = "kafka")
class RegistrationRequestListener {

    private final RegistrationWriter writer;
    private final JsonMapper json;

    RegistrationRequestListener(RegistrationWriter writer, JsonMapper json) {
        this.writer = writer;
        this.json = json;
    }

    @KafkaListener(id = "registration-writer", topics = "${app.registration.queue.topic}",
            groupId = "registration-writer", concurrency = "${app.registration.queue.kafka-concurrency:3}")
    void onMessage(ConsumerRecord<String, String> record) {
        writer.write(parse(record.value()));
    }

    private RegistrationMessage parse(String value) {
        try {
            RegistrationMessage message = json.readValue(value, RegistrationMessage.class);
            if (message.eventId() <= 0 || message.userId() <= 0) {
                throw new InvalidMessageException("Missing ids: " + value, null);
            }
            return message;
        } catch (JacksonException e) {
            throw new InvalidMessageException("Unreadable registration message: " + value, e);
        }
    }
}
