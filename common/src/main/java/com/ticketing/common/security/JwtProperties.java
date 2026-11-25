package com.ticketing.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Claims every service checks on an access token.
 *
 * @param issuer   expected "iss": who signed the token
 * @param audience expected "aud": who the token is meant for
 */
@ConfigurationProperties("app.security.jwt")
public record JwtProperties(String issuer, String audience) {
}
