package com.ticketing.event.api;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Input for a new event. Bean Validation rejects bad input with 400 before the controller runs. */
public record CreateEventRequest(
        @Schema(example = "Zurich Spring Meetup") @NotBlank @Size(max = 200) String title,
        @Schema(example = "Zurich") @NotBlank @Size(max = 100) String city,
        @Schema(example = "2027-03-01T18:00:00Z") @NotNull @Future Instant startsAt,
        @Schema(example = "80") @Min(1) @Max(100_000) int capacity) {
}
