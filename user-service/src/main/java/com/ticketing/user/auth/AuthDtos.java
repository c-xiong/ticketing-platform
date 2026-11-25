package com.ticketing.user.auth;

import java.time.Instant;

import com.ticketing.user.user.User;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Request and response bodies of the auth API. */
public final class AuthDtos {

    private AuthDtos() {
    }

    public record RegisterRequest(
            @Schema(example = "new.user@example.com") @NotBlank @Email @Size(max = 255) String email,
            @Schema(example = "password123") @NotBlank @Size(min = 8, max = 72) String password) {
        // 72: BCrypt only uses the first 72 bytes of a password
    }

    public record LoginRequest(
            @Schema(example = "alice@example.com") @NotBlank String email,
            @Schema(example = "password123") @NotBlank String password) {
    }

    /** The refresh token is not in the body: it travels only in an HttpOnly cookie. */
    public record TokenResponse(
            @Schema(description = "RS256-signed JWT; send as 'Authorization: Bearer <token>'") String accessToken,
            @Schema(example = "Bearer") String tokenType,
            @Schema(description = "When the access token expires") Instant expiresAt) {
    }

    public record UserResponse(Long id, String email, String role, Instant createdAt) {

        public static UserResponse from(User user) {
            return new UserResponse(user.getId(), user.getEmail(), user.getRole().name(), user.getCreatedAt());
        }
    }
}
