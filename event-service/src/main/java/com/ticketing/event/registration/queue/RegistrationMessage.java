package com.ticketing.event.registration.queue;

import java.util.Map;

/** "Write a registration of this user for this event": the payload of the stream and the Kafka topic. */
public record RegistrationMessage(long eventId, long userId) {

    /** A message that can never be processed, whatever the retries. Goes straight to dead letters. */
    public static class InvalidMessageException extends com.ticketing.common.messaging.InvalidMessageException {
        public InvalidMessageException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** From the fields of a stream entry, as the Lua script wrote them. */
    public static RegistrationMessage fromFields(Map<?, ?> fields) {
        try {
            return new RegistrationMessage(Long.parseLong(String.valueOf(fields.get("eventId"))),
                    Long.parseLong(String.valueOf(fields.get("userId"))));
        } catch (NumberFormatException e) {
            throw new InvalidMessageException("Not a registration message: " + fields, e);
        }
    }
}
