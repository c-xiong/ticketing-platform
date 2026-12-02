package com.ticketing.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.ticketing.event.domain.Event;
import com.ticketing.event.domain.EventRepository;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class EventApiIT {

    @LocalServerPort
    int port;

    @Autowired
    EventRepository events;

    @Autowired
    JdbcClient jdbc;

    RestClient client;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM registrations").update();   // they reference events (foreign key)
        events.deleteAll();                                // event_seats rows go with them (ON DELETE CASCADE)
        // Don't throw on 4xx/5xx: the tests assert on status and body themselves.
        client = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })
                .build();
    }

    @Test
    void getExistingEventReturns200() {
        Event saved = new Event(7, "Test Event", "", "Zurich", Instant.now().plus(1, ChronoUnit.DAYS), 10, List.of());
        saved.publish();
        saved = events.save(saved);

        ResponseEntity<String> res = client.get().uri("/api/events/{id}", saved.getId())
                .retrieve().toEntity(String.class);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).contains("\"title\":\"Test Event\"");
    }

    @Test
    void missingEventReturnsProblemDetail404() {
        ResponseEntity<String> res = client.get().uri("/api/events/{id}", 999_999)
                .retrieve().toEntity(String.class);

        assertThat(res.getStatusCode().value()).isEqualTo(404);
        assertThat(res.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(res.getBody()).contains("\"title\":\"Resource not found\"")
                .contains("Event 999999 not found");
    }

    @Test
    void openApiSpecDescribesEventEndpoints() {
        ResponseEntity<String> res = client.get().uri("/v3/api-docs").retrieve().toEntity(String.class);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).contains("\"title\":\"event-service API\"")
                .contains("/api/events/{id}")
                .contains("application/problem+json");
    }

    @Test
    void invalidIdTypeReturnsProblemDetail400() {
        ResponseEntity<String> res = client.get().uri("/api/events/not-a-number")
                .retrieve().toEntity(String.class);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }
}
