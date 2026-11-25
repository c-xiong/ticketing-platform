package com.ticketing.common.web;

/** The request conflicts with the current state (duplicate email, stale version ...); mapped to 409. */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
