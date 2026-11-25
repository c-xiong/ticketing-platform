package com.ticketing.common.security;

import java.net.URI;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 401 and 403 as ProblemDetail. Runs before GlobalExceptionHandler, whose catch-all
 * Exception handler would otherwise turn these into 500.
 *
 * Exceptions raised in the security filter chain (missing or invalid token) never reach
 * a controller; {@link ProblemDetailSecurityHandlers} forwards them here.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SecurityExceptionHandler {

    /** 401: we don't know who you are (no token, bad signature, expired, wrong password ...). */
    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ProblemDetail> handleAuthentication(AuthenticationException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, ex.getMessage());
        pd.setType(URI.create("https://ticketing.example/problems/unauthorized"));
        pd.setTitle("Unauthorized");
        // RFC 6750: tell the client which scheme to use.
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(pd);
    }

    /** 403: we know who you are, but you are not allowed to do this. */
    @ExceptionHandler(AccessDeniedException.class)
    ProblemDetail handleAccessDenied(AccessDeniedException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN,
                "You do not have permission to perform this action");
        pd.setType(URI.create("https://ticketing.example/problems/forbidden"));
        pd.setTitle("Forbidden");
        return pd;
    }
}
