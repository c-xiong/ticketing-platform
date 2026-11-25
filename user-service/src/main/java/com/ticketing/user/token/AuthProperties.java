package com.ticketing.user.token;

import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param privateKeyPath       PEM (PKCS#8) RSA private key used to sign access tokens
 * @param generateKeyIfMissing create the key on first start (local development only)
 * @param accessTokenTtl       lifetime of an access token (short: it cannot be revoked)
 * @param refreshTokenTtl      lifetime of a login session (refresh token family)
 * @param cookieSecure         send the refresh cookie only over HTTPS
 */
@ConfigurationProperties("app.auth")
public record AuthProperties(
        Path privateKeyPath,
        boolean generateKeyIfMissing,
        Duration accessTokenTtl,
        Duration refreshTokenTtl,
        boolean cookieSecure) {
}
