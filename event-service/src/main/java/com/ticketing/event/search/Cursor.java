package com.ticketing.event.search;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Keyset-pagination cursor: the sort key (startsAt, id) of the last row on the previous page.
 * The next page is "rows strictly after this key". Encoded as opaque Base64Url text, so clients
 * treat it as a token and don't build or edit it themselves.
 */
public record Cursor(Instant startsAt, long id) {

    public String encode() {
        String raw = startsAt + "|" + id;                         // e.g. 2026-12-02T09:43:29Z|17
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decode(String token) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            int bar = raw.lastIndexOf('|');
            return new Cursor(Instant.parse(raw.substring(0, bar)), Long.parseLong(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | DateTimeParseException | StringIndexOutOfBoundsException e) {
            // ResponseStatusException is turned into a 400 ProblemDetail by the global handler.
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid cursor");
        }
    }
}
