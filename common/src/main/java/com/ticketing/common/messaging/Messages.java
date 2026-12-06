package com.ticketing.common.messaging;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;

import com.ticketing.common.events.TicketingEvents;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Reading the messages the outbox relay wrote: headers and JSON payload. */
public final class Messages {

    private Messages() {
    }

    /** The payload's record name, e.g. "TicketConfirmed"; null if missing. */
    public static String type(ConsumerRecord<?, ?> record) {
        return header(record, TicketingEvents.TYPE_HEADER);
    }

    /** The outbox row id: unique per message, the same on every redelivery. */
    public static UUID messageId(ConsumerRecord<?, ?> record) {
        String id = header(record, TicketingEvents.MESSAGE_ID_HEADER);
        if (id == null) {
            throw new InvalidMessageException("No messageId header", null);
        }
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException("Bad messageId header: " + id, e);
        }
    }

    /** @throws InvalidMessageException if the JSON can't be read as {@code type} (goes to the DLT, not retried) */
    public static <T> T read(JsonMapper json, String value, Class<T> type) {
        try {
            T payload = json.readValue(value, type);
            if (payload == null) {
                throw new InvalidMessageException("Empty " + type.getSimpleName(), null);
            }
            return payload;
        } catch (JacksonException e) {
            throw new InvalidMessageException("Unreadable " + type.getSimpleName() + ": " + value, e);
        }
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
