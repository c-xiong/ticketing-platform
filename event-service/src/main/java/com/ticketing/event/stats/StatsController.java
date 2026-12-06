package com.ticketing.event.stats;

import java.util.List;

import org.springframework.http.ProblemDetail;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.event.stats.StatsService.EventStatsResponse;
import com.ticketing.event.stats.StatsService.TrendingEvent;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@RestController
@RequestMapping("/api/events")
@Tag(name = "Event statistics")
public class StatsController {

    private final StatsService service;

    StatsController(StatsService service) {
        this.service = service;
    }

    @Operation(summary = "Most viewed published events of the last 24 hours",
            description = "Ranked by views of the event page in a sliding window of hourly buckets; refreshed every 30 s. "
                    + "Empty when the statistics store is unavailable.")
    @GetMapping("/trending")
    List<TrendingEvent> trending(@RequestParam(defaultValue = "10") @Min(1) @Max(50) int size) {
        return service.trending(size);
    }

    @Operation(summary = "Views and unique visitors of an event you own", security = @SecurityRequirement(name = "bearer"),
            description = "Unique visitors are HyperLogLog estimates (about 0.8 % standard error). Days are UTC days.")
    @ApiResponse(responseCode = "403", description = "Not your event",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @ApiResponse(responseCode = "503", description = "Statistics store unavailable",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @GetMapping("/{id}/stats")
    EventStatsResponse stats(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        return service.forOwner(id, Long.parseLong(jwt.getSubject()));
    }
}
