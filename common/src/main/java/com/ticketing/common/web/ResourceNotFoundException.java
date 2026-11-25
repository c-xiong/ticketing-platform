package com.ticketing.common.web;

/** Thrown by services when a requested resource does not exist; mapped to 404 ProblemDetail. */
public class ResourceNotFoundException extends RuntimeException {

    public ResourceNotFoundException(String resource, Object id) {
        super(resource + " " + id + " not found");
    }
}
