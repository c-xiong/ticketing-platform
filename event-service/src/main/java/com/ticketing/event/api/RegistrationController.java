package com.ticketing.event.api;

import java.net.URI;
import java.util.List;

import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.event.registration.RegistrationRepository.MyRegistration;
import com.ticketing.event.registration.RegistrationRepository.Registration;
import com.ticketing.event.registration.Registrar;
import com.ticketing.event.registration.RegistrationResult.Pending;
import com.ticketing.event.registration.RegistrationResult.Registered;
import com.ticketing.event.registration.RegistrationService;
import com.ticketing.event.registration.RegistrationService.Availability;
import com.ticketing.event.registration.queue.RegistrationStatus;
import com.ticketing.event.registration.queue.RegistrationStatusQuery;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

/** Registering for events. Any signed-in user may register; seats are limited. */
@RestController
@Tag(name = "Registrations")
public class RegistrationController {

    private final RegistrationService service;
    private final Registrar registrar;
    private final RegistrationStatusQuery statuses;

    RegistrationController(RegistrationService service, Registrar registrar, RegistrationStatusQuery statuses) {
        this.registrar = registrar;
        this.service = service;
        this.statuses = statuses;
    }

    @Operation(summary = "Register for a published event", security = @SecurityRequirement(name = "bearer"),
            description = "Takes one seat. A 409 body carries a `code`: SOLD_OUT, ALREADY_REGISTERED or "
                    + "REGISTRATION_NOT_OPEN (event not published, or already started).")
    @ApiResponse(responseCode = "201", description = "Registered")
    @ApiResponse(responseCode = "202", description = "Seat held, registration queued (asynchronous strategies); "
            + "follow Location for its status")
    @ApiResponse(responseCode = "404", description = "No such event, or someone else's draft",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @ApiResponse(responseCode = "409", description = "Sold out, already registered, or not open",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @PostMapping("/api/events/{eventId}/registrations")
    ResponseEntity<?> register(@PathVariable long eventId, @AuthenticationPrincipal Jwt jwt) {
        return switch (registrar.register(eventId, userId(jwt))) {
            case Registered(Registration saved) ->
                    ResponseEntity.created(URI.create("/api/registrations/" + saved.id())).body(saved);
            case Pending pending -> ResponseEntity.accepted()
                    .location(URI.create("/api/events/" + eventId + "/registrations/me"))
                    .body(RegistrationStatus.pending());
        };
    }

    @Operation(summary = "My registration for this event: REGISTERED, PENDING (queued), REJECTED or NONE",
            security = @SecurityRequirement(name = "bearer"))
    @GetMapping("/api/events/{eventId}/registrations/me")
    RegistrationStatus myStatus(@PathVariable long eventId, @AuthenticationPrincipal Jwt jwt) {
        return statuses.of(eventId, userId(jwt));
    }

    @Operation(summary = "Free seats of an event", description = "Public for published events.")
    @GetMapping("/api/events/{eventId}/availability")
    Availability availability(@PathVariable long eventId, @AuthenticationPrincipal Jwt jwt) {
        return service.availability(eventId, jwt == null ? null : userId(jwt));
    }

    @Operation(summary = "My registrations, newest first (max 100)", security = @SecurityRequirement(name = "bearer"))
    @GetMapping("/api/registrations/mine")
    List<MyRegistration> mine(@AuthenticationPrincipal Jwt jwt) {
        return service.mine(userId(jwt));
    }

    private static long userId(Jwt jwt) {
        return Long.parseLong(jwt.getSubject());
    }
}
