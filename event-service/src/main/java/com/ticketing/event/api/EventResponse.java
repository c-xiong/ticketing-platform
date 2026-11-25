package com.ticketing.event.api;

import java.time.Instant;

import com.ticketing.event.domain.Event;

import io.swagger.v3.oas.annotations.media.Schema;

/** API DTO: the entity is never serialized directly, so the schema can change without breaking clients. */
@Schema(description = "An event as returned by the API")
public record EventResponse(
        @Schema(example = "1") Long id,
        @Schema(example = "Zurich Java Meetup") String title,
        @Schema(example = "Zurich") String city,
        @Schema(description = "Start time, ISO-8601 in UTC", example = "2026-12-02T18:00:00Z") Instant startsAt,
        @Schema(description = "Maximum number of attendees", example = "100") int capacity,
        @Schema(allowableValues = {"DRAFT", "PUBLISHED", "CANCELLED"}) String status) {

    static EventResponse from(Event e) {
        return new EventResponse(e.getId(), e.getTitle(), e.getCity(), e.getStartsAt(),
                e.getCapacity(), e.getStatus().name());
    }
}
