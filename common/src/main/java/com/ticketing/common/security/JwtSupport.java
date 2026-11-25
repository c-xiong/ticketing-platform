package com.ticketing.common.security;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;

import java.util.List;

/** Token rules shared by every service, so they cannot drift apart. */
public final class JwtSupport {

    /** Claim that carries the user's roles, e.g. ["USER", "ORGANIZER"]. */
    public static final String ROLES_CLAIM = "roles";

    private JwtSupport() {
    }

    /**
     * Signature is checked by the decoder itself. On top of that we require:
     * exp/nbf still valid (default 60 s clock skew), the expected issuer, and our audience.
     */
    public static NimbusJwtDecoder withValidators(NimbusJwtDecoder decoder, JwtProperties props) {
        OAuth2TokenValidator<Jwt> timestampsAndIssuer = JwtValidators.createDefaultWithIssuer(props.issuer());
        OAuth2TokenValidator<Jwt> audience = new JwtClaimValidator<List<String>>(
                JwtClaimNames.AUD, aud -> aud != null && aud.contains(props.audience()));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestampsAndIssuer, audience));
        return decoder;
    }

    /** Maps "roles": ["ORGANIZER"] to the authority ROLE_ORGANIZER, so hasRole("ORGANIZER") works. */
    public static JwtAuthenticationConverter rolesConverter() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName(ROLES_CLAIM);
        authorities.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }
}
