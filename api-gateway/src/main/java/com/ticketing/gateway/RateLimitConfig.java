package com.ticketing.gateway;

import java.net.InetSocketAddress;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/**
 * Who a request counts against, for rate limiting.
 *
 * A signed-in user is limited per user id, wherever they connect from; anyone else per client
 * address. The user id is taken only from a token whose signature checks out against
 * user-service's public keys. Trusting the "sub" of an unverified token would let a client spread
 * its requests over invented ids, or use up someone else's allowance. The gateway doesn't reject
 * invalid tokens: it limits them by address and leaves authorization to the services.
 */
@Configuration(proxyBeanMethods = false)
class RateLimitConfig {

    @Bean
    ReactiveJwtDecoder gatewayJwtDecoder(@Value("${app.jwt.jwk-set-uri}") String jwkSetUri,
                                         @Value("${app.jwt.issuer}") String issuer,
                                         @Value("${app.jwt.audience}") String audience) {
        // Public keys are fetched on first use and cached; the same rules as the services apply.
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withJwkSetUri(jwkSetUri).build();
        OAuth2TokenValidator<Jwt> audienceCheck = new JwtClaimValidator<List<String>>(
                JwtClaimNames.AUD, aud -> aud != null && aud.contains(audience));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer), audienceCheck));
        return decoder;
    }

    /** Referenced from application.yml as {@code #{@userOrAddressKeyResolver}}. */
    @Bean
    KeyResolver userOrAddressKeyResolver(ReactiveJwtDecoder decoder) {
        return exchange -> bearerToken(exchange)
                .flatMap(token -> decoder.decode(token)
                        .map(jwt -> "user:" + jwt.getSubject())
                        .onErrorResume(e -> Mono.empty()))           // invalid or expired: fall back to the address
                .switchIfEmpty(Mono.fromSupplier(() -> "ip:" + clientAddress(exchange)));
    }

    private static Mono<String> bearerToken(ServerWebExchange exchange) {
        String header = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Mono.empty();
        }
        return Mono.just(header.substring(7).strip());
    }

    /**
     * The address nginx saw (it sets X-Real-IP in Docker Compose), else the TCP peer. Only headers
     * set by our own proxy count: a client-supplied X-Forwarded-For would let it pick its own key.
     */
    static String clientAddress(ServerWebExchange exchange) {
        String realIp = exchange.getRequest().getHeaders().getFirst("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.strip();
        }
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return remote == null || remote.getAddress() == null ? "unknown" : remote.getAddress().getHostAddress();
    }
}
