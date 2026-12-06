package com.ticketing.event.api;

import java.time.Instant;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Request bodies. Bean Validation rejects bad input with 400 before the controller runs. */
public final class EventRequests {

    private EventRequests() {
    }

    public record CreateEventRequest(
            @Schema(example = "Zurich Spring Meetup") @NotBlank @Size(max = 200) String title,
            @Schema(example = "Spring Boot 4 in practice") @Size(max = 5000) String description,
            @Schema(example = "Zurich") @NotBlank @Size(max = 100) String city,
            @Schema(example = "2027-03-01T18:00:00Z") @NotNull @Future Instant startsAt,
            @Schema(example = "80") @Min(1) @Max(100_000) int capacity,
            @Schema(example = "[\"tech\", \"spring\"]")
            @Size(max = 10) List<@Pattern(regexp = "[A-Za-z0-9-]{1,30}") String> tags,
            @Schema(description = "Price in cents (CHF); omit or 0 for a free event", example = "2500")
            @Min(0) @Max(1_000_000) Long priceCents) {

        public long priceOrFree() {
            return priceCents == null ? 0 : priceCents;
        }
    }

    /** Full replacement of the editable fields, plus the version the client based its edit on. */
    public record UpdateEventRequest(
            @NotBlank @Size(max = 200) String title,
            @Size(max = 5000) String description,
            @NotBlank @Size(max = 100) String city,
            @NotNull @Future Instant startsAt,
            @Min(1) @Max(100_000) int capacity,
            @Size(max = 10) List<@Pattern(regexp = "[A-Za-z0-9-]{1,30}") String> tags,
            @Schema(description = "The version from the GET you edited; a mismatch means someone else saved first (409)",
                    example = "0")
            @NotNull Long version,
            @Schema(description = "Price in cents; omit to keep it. Cannot change once published.", example = "2500")
            @Min(0) @Max(1_000_000) Long priceCents) {
    }
}
