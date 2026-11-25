package com.ticketing.event;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/** Small HTTP helper shared by the event tests: real requests against the running app. */
@SuppressWarnings({"rawtypes", "unchecked"})
class EventTestClient {

    final RestClient http;

    EventTestClient(int port) {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })   // tests assert on the status
                .build();
    }

    static Map<String, Object> newEvent(String title, String city, Instant startsAt, List<String> tags) {
        Map<String, Object> body = new HashMap<>();
        body.put("title", title);
        body.put("description", "");
        body.put("city", city);
        body.put("startsAt", startsAt.toString());
        body.put("capacity", 50);
        body.put("tags", tags);
        return body;
    }

    static Instant daysFromNow(int days) {
        return Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    ResponseEntity<Map> create(String token, Map<String, Object> body) {
        return http.post().uri("/api/events").headers(h -> bearer(h, token))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }

    /** Creates and publishes; returns the event id. */
    long createPublished(String token, Map<String, Object> body) {
        long id = ((Number) create(token, body).getBody().get("id")).longValue();
        post("/api/events/" + id + "/publish", token);
        return id;
    }

    ResponseEntity<Map> get(String path, String token) {
        return http.get().uri(path).headers(h -> bearer(h, token)).retrieve().toEntity(Map.class);
    }

    ResponseEntity<Map> post(String path, String token) {
        return http.post().uri(path).headers(h -> bearer(h, token)).retrieve().toEntity(Map.class);
    }

    ResponseEntity<Map> put(String path, String token, Map<String, Object> body) {
        return http.put().uri(path).headers(h -> bearer(h, token))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }

    ResponseEntity<Void> delete(String path, String token) {
        return http.delete().uri(path).headers(h -> bearer(h, token)).retrieve().toBodilessEntity();
    }

    private static void bearer(HttpHeaders headers, String token) {
        if (token != null) {
            headers.setBearerAuth(token);
        }
    }
}
