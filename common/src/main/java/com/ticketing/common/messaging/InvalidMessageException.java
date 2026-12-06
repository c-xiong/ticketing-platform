package com.ticketing.common.messaging;

/**
 * A message that can never be processed, however often it is retried: unreadable or missing
 * fields. Consumers throw it so the message goes to the dead-letter topic at once.
 */
public class InvalidMessageException extends IllegalArgumentException {

    public InvalidMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
