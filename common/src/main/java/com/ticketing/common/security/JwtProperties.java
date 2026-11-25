package com.ticketing.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Claims every service checks on an access token.
 *
 * @param issuer    expected "iss": who signed the token
 * @param audience  expected "aud": who the token is meant for
 * @param jwkSetUri where to fetch the signer's public keys (resource servers only; the issuer
 *                  itself verifies with its local key)
 */
@ConfigurationProperties("app.security.jwt")
public record JwtProperties(String issuer, String audience, String jwkSetUri) {
}
