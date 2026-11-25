package com.ticketing.event.api;

import java.net.URI;
import java.util.List;

import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.common.web.ResourceNotFoundException;
import com.ticketing.event.domain.Event;
import com.ticketing.event.domain.EventRepository;
import com.ticketing.event.domain.EventStatus;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/events")
@Tag(name = "Events")
public class EventController {

    private final EventRepository events;

    EventController(EventRepository events) {
        this.events = events;
    }

    @Operation(summary = "List upcoming published events", description = "At most 20, soonest first.")
    @GetMapping
    List<EventResponse> listPublished() {
        return events.findTop20ByStatusOrderByStartsAtAsc(EventStatus.PUBLISHED).stream()
                .map(EventResponse::from)
                .toList();
    }

    @Operation(summary = "Get one event by id")
    @ApiResponse(responseCode = "200", description = "Event found")
    @ApiResponse(responseCode = "400", description = "id is not a number",
            content = @Content(mediaType = "application/problem+json",
                    schema = @Schema(implementation = ProblemDetail.class)))
    @ApiResponse(responseCode = "404", description = "No event with this id",
            content = @Content(mediaType = "application/problem+json",
                    schema = @Schema(implementation = ProblemDetail.class)))
    @GetMapping("/{id}")
    EventResponse get(@PathVariable long id) {
        return events.findById(id)
                .map(EventResponse::from)
                .orElseThrow(() -> new ResourceNotFoundException("Event", id));
    }

    /** Only ORGANIZER may call this (see SecurityConfig). New events start as DRAFT. */
    @Operation(summary = "Create an event (organizers only)", security = @SecurityRequirement(name = "bearer"))
    @ApiResponse(responseCode = "201", description = "Created as DRAFT")
    @ApiResponse(responseCode = "400", description = "Invalid input",
            content = @Content(mediaType = "application/problem+json",
                    schema = @Schema(implementation = ProblemDetail.class)))
    @ApiResponse(responseCode = "401", description = "No or invalid access token",
            content = @Content(mediaType = "application/problem+json",
                    schema = @Schema(implementation = ProblemDetail.class)))
    @ApiResponse(responseCode = "403", description = "Logged in, but not an organizer",
            content = @Content(mediaType = "application/problem+json",
                    schema = @Schema(implementation = ProblemDetail.class)))
    @PostMapping
    ResponseEntity<EventResponse> create(@Valid @RequestBody CreateEventRequest request) {
        Event saved = events.save(new Event(request.title(), request.city(), request.startsAt(), request.capacity()));
        return ResponseEntity.created(URI.create("/api/events/" + saved.getId()))
                .body(EventResponse.from(saved));
    }
}
