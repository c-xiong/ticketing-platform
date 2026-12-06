package com.ticketing.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import com.ticketing.event.TestJwtConfiguration.TestTokens;

/** Who may create an event: 201 for organizers, 403 for users, 401 for every kind of bad token. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class EventSecurityIT {

    @LocalServerPort
    int port;

    @Autowired
    TestTokens tokens;

    RestClient http;

    final Map<String, Object> newEvent = Map.of(
            "title", "Security Test Event",
            "city", "Zurich",
            "startsAt", Instant.now().plus(30, ChronoUnit.DAYS).toString(),
            "capacity", 50);

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })
                .build();
    }

    @Test
    void organizerCanCreateAnEvent() {
        ResponseEntity<Map> res = create(tokens.forRole("ORGANIZER"));

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(res.getHeaders().getLocation()).isNotNull();
        assertThat(res.getBody()).containsEntry("status", "DRAFT");
    }

    @Test
    void normalUserGets403() {
        ResponseEntity<Map> res = create(tokens.forRole("USER"));

        assertThat(res.getStatusCode().value()).isEqualTo(403);
        assertThat(res.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void myRegistrationStatusNeedsATokenAlthoughOtherEventReadsArePublic() {
        ResponseEntity<Map> res = new EventTestClient(port).get("/api/events/1/registrations/me", null);

        assertThat(res.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void missingTokenGets401() {
        ResponseEntity<Map> res = create(null);

        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(res.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertThat(res.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void expiredTokenGets401() {
        assertThat(create(tokens.expired("ORGANIZER")).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void tamperedTokenGets401() {
        // Take a USER token and swap its payload for one that claims ORGANIZER: the signature no longer matches.
        String[] user = tokens.forRole("USER").split("\\.");
        String[] organizer = tokens.forRole("ORGANIZER").split("\\.");
        String forged = user[0] + "." + organizer[1] + "." + user[2];

        assertThat(create(forged).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void tokenForAnotherAudienceGets401() {
        String token = tokens.token("ORGANIZER", "ticketing-user-service", "some-other-api", Duration.ofMinutes(5));

        assertThat(create(token).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void tokenFromAnotherIssuerGets401() {
        String token = tokens.token("ORGANIZER", "evil-issuer", "ticketing-api", Duration.ofMinutes(5));

        assertThat(create(token).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void invalidInputGets400EvenForOrganizers() {
        ResponseEntity<Map> res = http.post().uri("/api/events")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forRole("ORGANIZER"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("title", "", "city", "Zurich", "startsAt", "2020-01-01T00:00:00Z", "capacity", 0))
                .retrieve().toEntity(Map.class);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void readingEventsNeedsNoToken() {
        assertThat(http.get().uri("/api/events").retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(200);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> create(String bearer) {
        var req = http.post().uri("/api/events").contentType(MediaType.APPLICATION_JSON).body(newEvent);
        if (bearer != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        return req.retrieve().toEntity(Map.class);
    }
}
