package com.ticketing.user.token;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Component;

import com.nimbusds.jose.jwk.RSAKey;
import com.ticketing.common.security.JwtProperties;
import com.ticketing.common.security.JwtSupport;
import com.ticketing.user.user.User;

/** Builds and signs (RS256) short-lived access tokens. */
@Component
public class AccessTokenIssuer {

    private final JwtEncoder encoder;
    private final String keyId;
    private final JwtProperties jwtProps;
    private final AuthProperties authProps;
    private final Clock clock;

    AccessTokenIssuer(JwtEncoder encoder, RSAKey signingKey, JwtProperties jwtProps,
                      AuthProperties authProps, Clock clock) {
        this.encoder = encoder;
        this.keyId = signingKey.getKeyID();
        this.jwtProps = jwtProps;
        this.authProps = authProps;
        this.clock = clock;
    }

    public IssuedToken issue(User user) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(authProps.accessTokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(jwtProps.issuer())                       // iss: who signed it
                .audience(List.of(jwtProps.audience()))          // aud: who may accept it
                .subject(user.getId().toString())                // sub: the user id
                .issuedAt(now)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())                // jti: unique token id
                .claim("email", user.getEmail())
                .claim(JwtSupport.ROLES_CLAIM, List.of(user.getRole().name()))
                .build();
        // The kid header tells verifiers which key in the JWKS to use (enables key rotation).
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(keyId).build();
        String value = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(value, expiresAt);
    }

    public record IssuedToken(String value, Instant expiresAt) {
    }
}
