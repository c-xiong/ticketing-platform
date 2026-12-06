package com.ticketing.notification;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.ticketing.common.security.JwtProperties;
import com.ticketing.common.security.JwtSupport;

/**
 * Plays the role of user-service in tests: a test key pair signs tokens, and the service verifies
 * them with the public half, through the same validators as production (issuer, audience, expiry).
 * Only the key source differs: a local key instead of the JWKS URL.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestJwtConfiguration {

    private static final KeyPair KEYS = generate();

    @Bean
    @Primary
    JwtDecoder testJwtDecoder(JwtProperties props) {
        return JwtSupport.withValidators(
                NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEYS.getPublic()).build(), props);
    }

    @Bean
    TestTokens testTokens(JwtProperties props) {
        return new TestTokens(props);
    }

    /** Mints signed tokens; each argument can be varied to produce a specific kind of bad token. */
    public static class TestTokens {

        private final JwtProperties props;
        private final NimbusJwtEncoder encoder;

        TestTokens(JwtProperties props) {
            this.props = props;
            RSAKey jwk = new RSAKey.Builder((RSAPublicKey) KEYS.getPublic())
                    .privateKey((RSAPrivateKey) KEYS.getPrivate()).keyID("test-key").build();
            this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(jwk)));
        }

        public String forRole(String role) {
            return token(role, props.issuer(), props.audience(), Duration.ofMinutes(15));
        }

        /** A valid token for a specific user id ("sub"), to test ownership. */
        public String forUser(long userId, String role) {
            return token(userId, role, props.issuer(), props.audience(), Duration.ofMinutes(15));
        }

        public String expired(String role) {
            return token(role, props.issuer(), props.audience(), Duration.ofMinutes(-5));
        }

        public String token(String role, String issuer, String audience, Duration validFor) {
            return token(42, role, issuer, audience, validFor);
        }

        public String token(long userId, String role, String issuer, String audience, Duration validFor) {
            Instant now = Instant.now();
            JwtClaimsSet claims = JwtClaimsSet.builder()
                    .issuer(issuer)
                    .audience(List.of(audience))
                    .subject(Long.toString(userId))
                    .issuedAt(now.minus(Duration.ofMinutes(20)))
                    .expiresAt(now.plus(validFor))
                    .id(UUID.randomUUID().toString())
                    .claim(JwtSupport.ROLES_CLAIM, List.of(role))
                    .build();
            JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId("test-key").build();
            return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        }
    }

    private static KeyPair generate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
