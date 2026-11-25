package com.ticketing.user.user;

import org.springframework.http.ProblemDetail;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.common.web.ResourceNotFoundException;
import com.ticketing.user.auth.AuthDtos.UserResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/users")
@Tag(name = "Users")
class UserController {

    private final UserRepository users;

    UserController(UserRepository users) {
        this.users = users;
    }

    @Operation(summary = "The logged-in user", security = @SecurityRequirement(name = "bearer"))
    @ApiResponse(responseCode = "200", description = "Current user")
    @ApiResponse(responseCode = "401", description = "No or invalid access token",
            content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    @GetMapping("/me")
    UserResponse me(@AuthenticationPrincipal Jwt jwt) {
        // The token was verified by the security filter before we get here; "sub" is the user id.
        long id = Long.parseLong(jwt.getSubject());
        return users.findById(id).map(UserResponse::from)
                .orElseThrow(() -> new ResourceNotFoundException("User", id));
    }
}
