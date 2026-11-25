package com.ticketing.event.api;

import java.time.Instant;

import com.ticketing.event.domain.Event;

/** API DTO: the entity is never serialized directly, so the schema can change without breaking clients. */
public record EventResponse(Long id, String title, String city, Instant startsAt, int capacity, String status) {

    static EventResponse from(Event e) {
        return new EventResponse(e.getId(), e.getTitle(), e.getCity(), e.getStartsAt(),
                e.getCapacity(), e.getStatus().name());
    }
}
