package com.ticketing.event.api;

import java.time.Instant;
import java.util.List;

import com.ticketing.event.domain.Event;

import io.swagger.v3.oas.annotations.media.Schema;

/** API DTO: the entity is never serialized directly, so the schema can change without breaking clients. */
@Schema(description = "An event as returned by the API")
public record EventResponse(
        @Schema(example = "1") Long id,
        @Schema(description = "User id of the organizer who owns the event", example = "2") long ownerId,
        @Schema(example = "Zurich Java Meetup") String title,
        @Schema(example = "Talks and networking for Java developers.") String description,
        @Schema(example = "Zurich") String city,
        @Schema(description = "Start time, ISO-8601 in UTC", example = "2026-12-02T18:00:00Z") Instant startsAt,
        @Schema(description = "Maximum number of attendees", example = "100") int capacity,
        @Schema(example = "[\"tech\", \"java\"]") List<String> tags,
        @Schema(allowableValues = {"DRAFT", "PUBLISHED", "CANCELLED"}) String status,
        @Schema(description = "Send this back when updating (optimistic locking)", example = "0") long version,
        @Schema(description = "Price in cents (CHF); 0 = free", example = "2500") long priceCents) {

    public static EventResponse from(Event e) {
        return new EventResponse(e.getId(), e.getOwnerId(), e.getTitle(), e.getDescription(), e.getCity(),
                e.getStartsAt(), e.getCapacity(), e.getTags(), e.getStatus().name(), e.getVersion(),
                e.getPriceCents());
    }
}
