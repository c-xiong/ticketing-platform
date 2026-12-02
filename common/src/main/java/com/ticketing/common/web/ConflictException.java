package com.ticketing.common.web;

/**
 * The request conflicts with the current state (duplicate email, stale version ...); mapped to 409.
 * An optional machine-readable code (e.g. SOLD_OUT) is added to the response body, so clients can
 * tell different conflicts apart without parsing the message.
 */
public class ConflictException extends RuntimeException {

    private final String code;

    public ConflictException(String message) {
        this(null, message);
    }

    public ConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** May be null. */
    public String getCode() {
        return code;
    }
}
