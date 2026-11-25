package com.ticketing.user.auth;

import java.time.Duration;

import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import com.ticketing.user.token.AuthProperties;

/**
 * The refresh token lives only in this cookie:
 * HttpOnly  - JavaScript cannot read it, so an XSS bug cannot steal it.
 * SameSite=Strict - the browser never sends it on requests started by another site (CSRF defence).
 * Path=/api/auth  - it is sent only to the auth endpoints, not with every API call.
 * Secure    - HTTPS only (switched off for plain-HTTP local development).
 */
@Component
class RefreshCookie {

    static final String NAME = "refresh_token";
    private static final String PATH = "/api/auth";

    private final boolean secure;

    RefreshCookie(AuthProperties props) {
        this.secure = props.cookieSecure();
    }

    ResponseCookie create(String token, Duration maxAge) {
        return base(token).maxAge(maxAge).build();
    }

    /** Same name and path with Max-Age=0: the browser deletes the cookie. */
    ResponseCookie clear() {
        return base("").maxAge(0).build();
    }

    private ResponseCookie.ResponseCookieBuilder base(String value) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true)
                .secure(secure)
                .sameSite("Strict")
                .path(PATH);
    }
}
