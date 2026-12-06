package com.ticketing.event.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

import com.ticketing.common.security.JwtProperties;
import com.ticketing.common.security.JwtSupport;
import com.ticketing.common.security.ProblemDetailSecurityHandlers;

import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;

/**
 * event-service is a resource server: it never sees passwords or signing keys. It trusts a token
 * if user-service's public key verifies the signature and iss/aud/exp are right.
 */
@Configuration(proxyBeanMethods = false)
@SecurityScheme(name = "bearer", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ProblemDetailSecurityHandlers problems) throws Exception {
        http
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())   // no cookies here at all: auth is only the Authorization header
                .authorizeHttpRequests(auth -> auth
                        // Rules are checked top to bottom; the first match wins.
                        // Specific rules before general ones: /mine must not fall under the public GET rule.
                        .requestMatchers(HttpMethod.GET, "/api/events/mine").hasRole("ORGANIZER")
                        .requestMatchers(HttpMethod.GET, "/api/events/*/registrations/me").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/events/*/stats").hasRole("ORGANIZER")
                        .requestMatchers(HttpMethod.GET, "/api/events", "/api/events/**").permitAll()
                        // Registering is open to every signed-in user, not only organizers.
                        .requestMatchers(HttpMethod.POST, "/api/events/*/registrations").authenticated()
                        // Every write needs ORGANIZER; EventService then checks it's the caller's own event.
                        .requestMatchers("/api/events", "/api/events/**").hasRole("ORGANIZER")
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        // Metrics are read by Prometheus and developers. The gateway has no route to
                        // /actuator, so from outside they are unreachable; inside the network they're open.
                        .requestMatchers("/actuator/metrics", "/actuator/metrics/**", "/actuator/prometheus").permitAll()
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(rs -> rs
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(JwtSupport.rolesConverter()))
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems))
                .exceptionHandling(e -> e.authenticationEntryPoint(problems).accessDeniedHandler(problems));
        return http.build();
    }

    /**
     * Downloads user-service's JWKS on first use and caches it. A token whose "kid" is not in the
     * cache triggers a re-download, which is how a key rotation reaches this service.
     */
    @Bean
    JwtDecoder jwtDecoder(JwtProperties props) {
        return JwtSupport.withValidators(NimbusJwtDecoder.withJwkSetUri(props.jwkSetUri()).build(), props);
    }
}
