package com.ticketing.notification;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.messaging.MessagingAutoConfiguration;
import com.ticketing.common.security.JwtProperties;
import com.ticketing.common.security.JwtSupport;
import com.ticketing.common.security.ProblemDetailSecurityHandlers;

import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;

/** Users read their own notifications with a JWT from user-service; nothing else is exposed. */
@Configuration(proxyBeanMethods = false)
@SecurityScheme(name = "bearer", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ProblemDetailSecurityHandlers problems) throws Exception {
        http
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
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

    @Bean
    JwtDecoder jwtDecoder(JwtProperties props) {
        return JwtSupport.withValidators(NimbusJwtDecoder.withJwkSetUri(props.jwkSetUri()).build(), props);
    }

    /**
     * The topic this service consumes, and its dead letters, with the shared partition count: if
     * this service starts before ticket-service, it must not leave a one-partition topic behind.
     */
    @Bean
    NewTopic ticketEventsTopic() {
        return TopicBuilder.name(TicketingEvents.TICKET_EVENTS).partitions(TicketingEvents.PARTITIONS).replicas(1).build();
    }

    @Bean
    NewTopic ticketEventsDeadLetterTopic() {
        return TopicBuilder.name(TicketingEvents.TICKET_EVENTS + MessagingAutoConfiguration.DEAD_LETTER_SUFFIX)
                .partitions(TicketingEvents.PARTITIONS).replicas(1).build();
    }
}
