package com.ticketing.gateway;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4jBulkheadProvider;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigBuilder;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4jBulkheadConfigurationBuilder;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;

/**
 * One circuit breaker per downstream service (the route filters name them), all with these rules:
 *
 * <ul>
 *   <li><b>Time limit</b>: a request that takes longer than {@code timeout} is abandoned and counts
 *       as a failure. Without it a hanging service ties up gateway connections and clients wait
 *       for their own timeouts.</li>
 *   <li><b>Opening</b>: over the last {@code window} calls (at least {@code minCalls}), if half of
 *       them failed, or most were slower than {@code slowCall}, the circuit opens: calls fail at
 *       once with the fallback instead of piling onto a service that is already struggling.</li>
 *   <li><b>Recovery</b>: after {@code openFor}, a few trial calls go through (half-open); if they
 *       succeed the circuit closes, otherwise it opens again.</li>
 * </ul>
 *
 * Failures are exceptions (refused connections, timeouts, no healthy instance), not 5xx answers: a
 * service that answers, even with an error, is up, and its own error body is more useful than ours.
 */
@Configuration(proxyBeanMethods = false)
class ResilienceConfig {

    @Bean
    Customizer<ReactiveResilience4JCircuitBreakerFactory> defaultCircuitBreaker(
            @Value("${app.resilience.timeout:5s}") Duration timeout,
            @Value("${app.resilience.window:20}") int window,
            @Value("${app.resilience.min-calls:10}") int minCalls,
            @Value("${app.resilience.slow-call:2s}") Duration slowCall,
            @Value("${app.resilience.open-for:10s}") Duration openFor) {
        CircuitBreakerConfig breaker = CircuitBreakerConfig.custom()
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(window)
                .minimumNumberOfCalls(minCalls)
                .failureRateThreshold(50)
                .slowCallDurationThreshold(slowCall)
                .slowCallRateThreshold(80)
                .waitDurationInOpenState(openFor)
                .permittedNumberOfCallsInHalfOpenState(3)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                // A full bulkhead means "busy right now", not "broken": those requests get the
                // fallback, but they must not count as failures, or one burst opens the circuit
                // for everyone (this happened in the spike test, see bulkhead below).
                .ignoreExceptions(BulkheadFullException.class)
                .build();
        TimeLimiterConfig limiter = TimeLimiterConfig.custom().timeoutDuration(timeout).build();
        return factory -> factory.configureDefault(id -> new Resilience4JConfigBuilder(id)
                .circuitBreakerConfig(breaker)
                .timeLimiterConfig(limiter)
                .build());
    }

    /**
     * Spring Cloud CircuitBreaker also puts a Resilience4j bulkhead (a cap on concurrent calls) in
     * front of every breaker, by default 25 calls with no waiting. That is far too few for a
     * non-blocking gateway: in the spike test, a burst of a few hundred requests per second filled
     * it, every rejection counted as a breaker failure, and the circuit locked out all clients.
     * The cap stays, as a guard against one service tying up the gateway, sized for real traffic.
     */
    @Bean
    Customizer<ReactiveResilience4jBulkheadProvider> defaultBulkhead(
            @Value("${app.resilience.max-concurrent-calls:200}") int maxConcurrentCalls) {
        BulkheadConfig bulkhead = BulkheadConfig.custom()
                .maxConcurrentCalls(maxConcurrentCalls)
                .maxWaitDuration(Duration.ZERO)   // over the cap: fail fast, don't queue in the gateway
                .build();
        return provider -> provider.configureDefault(id -> new Resilience4jBulkheadConfigurationBuilder()
                .bulkheadConfig(bulkhead)
                .build());
    }
}
