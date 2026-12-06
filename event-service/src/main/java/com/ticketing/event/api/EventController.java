package com.ticketing.event.api;

import java.net.URI;
import java.time.Instant;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.event.api.EventRequests.CreateEventRequest;
import com.ticketing.event.api.EventRequests.UpdateEventRequest;
import com.ticketing.event.domain.Event;
import com.ticketing.event.domain.EventService;
import com.ticketing.event.domain.EventStatus;
import com.ticketing.event.stats.EventStats;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** HTTP layer only: read parameters, call EventService, shape the response. */
@RestController
@RequestMapping("/api/events")
// No @Validated needed: Spring MVC validates @Min/@Max on parameters itself and answers 400.
@Tag(name = "Events")
public class EventController {

    private final EventService service;
    private final EventStats stats;

    EventController(EventService service, EventStats stats) {
        this.service = service;
        this.stats = stats;
    }

    @Operation(summary = "Search published events (keyset pagination)",
            description = "Filters are optional and combined with AND. `from` defaults to now. "
                    + "Pass the returned nextCursor as `cursor` to get the next page.")
    @ApiResponse(responseCode = "400", description = "Invalid parameter or cursor",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @GetMapping
    EventPage search(@RequestParam(required = false) String city,
                     @RequestParam(required = false) String tag,
                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
                     @RequestParam(required = false) String cursor,
                     @RequestParam(defaultValue = "" + EventService.HOMEPAGE_SIZE) @Min(1) @Max(100) int size) {
        return service.searchPublished(city, tag, from, to, cursor, size);
    }

    @Operation(summary = "My events, every status (organizers)", security = @SecurityRequirement(name = "bearer"))
    @GetMapping("/mine")
    List<EventResponse> mine(@AuthenticationPrincipal Jwt jwt) {
        return service.listMine(userId(jwt)).stream().map(EventResponse::from).toList();
    }

    @Operation(summary = "Get one event", description = "Drafts are only visible to their owner (404 for everyone else).")
    @ApiResponse(responseCode = "404", description = "No such event, or someone else's draft",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @GetMapping("/{id}")
    EventResponse get(@PathVariable long id, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        // jwt is null for anonymous callers: this endpoint is public, a token only adds the owner's view.
        EventResponse event = service.getForReader(id, jwt == null ? null : userId(jwt));
        if (EventStatus.PUBLISHED.name().equals(event.status())) {   // an owner looking at a draft isn't a visit
            stats.recordView(id, visitor(jwt, request));
        }
        return event;
    }

    /**
     * Who is looking, for unique-visitor counts: the user id when signed in, otherwise the client
     * address. Behind the gateway and nginx that is the first X-Forwarded-For entry, which a client
     * can forge; acceptable for a popularity figure, not for anything that decides access.
     */
    static String visitor(Jwt jwt, HttpServletRequest request) {
        if (jwt != null) {
            return "u:" + jwt.getSubject();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        String ip = forwarded == null || forwarded.isBlank() ? request.getRemoteAddr() : forwarded.split(",")[0].strip();
        return "ip:" + ip;
    }

    @Operation(summary = "Create an event as DRAFT (organizers)", security = @SecurityRequirement(name = "bearer"))
    @ApiResponse(responseCode = "201", description = "Created")
    @ApiResponse(responseCode = "403", description = "Not an organizer",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @PostMapping
    ResponseEntity<EventResponse> create(@Valid @RequestBody CreateEventRequest request, @AuthenticationPrincipal Jwt jwt) {
        Event saved = service.create(userId(jwt), request);
        return ResponseEntity.created(URI.create("/api/events/" + saved.getId())).body(EventResponse.from(saved));
    }

    @Operation(summary = "Update an event you own", security = @SecurityRequirement(name = "bearer"),
            description = "Send the `version` you read. If someone saved in between, you get 409 instead of overwriting their change.")
    @ApiResponse(responseCode = "200", description = "Updated; version incremented")
    @ApiResponse(responseCode = "403", description = "Not your event",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @ApiResponse(responseCode = "409", description = "Stale version, or the event is cancelled",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @PutMapping("/{id}")
    EventResponse update(@PathVariable long id, @Valid @RequestBody UpdateEventRequest request,
                         @AuthenticationPrincipal Jwt jwt) {
        return EventResponse.from(service.update(id, userId(jwt), request));
    }

    @Operation(summary = "Publish a DRAFT", security = @SecurityRequirement(name = "bearer"))
    @ApiResponse(responseCode = "409", description = "Not a DRAFT",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @PostMapping("/{id}/publish")
    EventResponse publish(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        return EventResponse.from(service.publish(id, userId(jwt)));
    }

    @Operation(summary = "Cancel an event (instead of deleting it)", security = @SecurityRequirement(name = "bearer"))
    @PostMapping("/{id}/cancel")
    EventResponse cancel(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        return EventResponse.from(service.cancel(id, userId(jwt)));
    }

    @Operation(summary = "Delete a DRAFT (published events can only be cancelled)", security = @SecurityRequirement(name = "bearer"))
    @ApiResponse(responseCode = "204", description = "Deleted")
    @ApiResponse(responseCode = "409", description = "Not a DRAFT",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        service.delete(id, userId(jwt));
        return ResponseEntity.noContent().build();
    }

    /** "sub" of a verified token = user id in user-service. */
    private static long userId(Jwt jwt) {
        return Long.parseLong(jwt.getSubject());
    }
}
