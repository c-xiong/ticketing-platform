package com.ticketing.user.auth;

import org.springframework.security.core.AuthenticationException;

/** Missing, expired, revoked or reused refresh token. An AuthenticationException, so it becomes 401. */
public class InvalidRefreshTokenException extends AuthenticationException {

    public InvalidRefreshTokenException(String message) {
        super(message);
    }
}
