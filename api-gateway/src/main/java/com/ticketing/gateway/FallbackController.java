package com.ticketing.gateway;

import java.net.URI;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;

/**
 * Where the CircuitBreaker route filter forwards when a service is failing, slow, or its circuit
 * is open: a fast 503 in the same problem+json shape as every other error, with Retry-After,
 * instead of a client waiting for a timeout or a raw 500 from the gateway.
 */
@RestController
class FallbackController {

    private static final Logger log = LoggerFactory.getLogger(FallbackController.class);

    @RequestMapping("/fallback/{service}")
    ResponseEntity<ProblemDetail> fallback(@PathVariable String service, ServerWebExchange exchange) {
        Throwable cause = exchange.getAttribute(ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);
        boolean open = cause instanceof CallNotPermittedException;
        boolean busy = cause instanceof BulkheadFullException;
        if (!open && !busy) {
            // The failures that count towards opening the circuit; rejections (open, full) are not logged one by one.
            log.warn("{} call failed: {}", service, cause == null ? "unknown" : cause.toString());
        }
        String reason = open ? "it has been failing, so requests are paused for a few seconds"
                : busy ? "too many requests to it are in progress"
                : cause instanceof java.util.concurrent.TimeoutException ? "it did not answer in time"
                : "it could not be reached";
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                service + " is temporarily unavailable: " + reason + ". Please try again shortly.");
        problem.setTitle("Service Unavailable");
        problem.setType(URI.create("about:blank"));
        problem.setProperty("service", service);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
