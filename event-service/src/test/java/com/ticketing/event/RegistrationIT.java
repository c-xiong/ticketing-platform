package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

import com.ticketing.event.TestJwtConfiguration.TestTokens;

/** Registration rules over real HTTP: who may register, sold out, one per user, capacity changes. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class RegistrationIT {

    static final long ORGANIZER = 2001;

    @LocalServerPort
    int port;

    @Autowired
    TestTokens tokens;

    EventTestClient client;
    String organizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(ORGANIZER, "ORGANIZER");
    }

    @Test
    void userRegistersAndSeatIsTaken() {
        long id = publishedEvent(5);

        ResponseEntity<Map> res = register(id, user(3001));

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(res.getBody()).containsEntry("eventId", (int) id).containsEntry("userId", 3001);
        assertThat(availability(id)).containsEntry("capacity", 5).containsEntry("remaining", 4);
    }

    @Test
    void secondRegistrationOfSameUserIsRejectedAndTakesNoSeat() {
        long id = publishedEvent(5);
        register(id, user(3002));

        ResponseEntity<Map> again = register(id, user(3002));

        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(again.getBody()).containsEntry("code", "ALREADY_REGISTERED");
        assertThat(availability(id)).containsEntry("remaining", 4);
    }

    @Test
    void lastSeatGoesOnceThenSoldOut() {
        long id = publishedEvent(2);
        assertThat(register(id, user(3003)).getStatusCode().value()).isEqualTo(201);
        assertThat(register(id, user(3004)).getStatusCode().value()).isEqualTo(201);

        ResponseEntity<Map> third = register(id, user(3005));

        assertThat(third.getStatusCode().value()).isEqualTo(409);
        assertThat(third.getBody()).containsEntry("code", "SOLD_OUT");
        assertThat(availability(id)).containsEntry("remaining", 0);
    }

    @Test
    void draftIsInvisibleAndCancelledIsClosed() {
        long draft = ((Number) client.create(organizer, eventWithCapacity(5)).getBody().get("id")).longValue();
        assertThat(register(draft, user(3006)).getStatusCode().value()).isEqualTo(404);

        long cancelled = publishedEvent(5);
        client.post("/api/events/" + cancelled + "/cancel", organizer);
        ResponseEntity<Map> res = register(cancelled, user(3006));
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getBody()).containsEntry("code", "REGISTRATION_NOT_OPEN");
    }

    @Test
    void anonymousCannotRegister() {
        long id = publishedEvent(5);
        assertThat(register(id, null).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void myRegistrationsListsOnlyMine() {
        long id = publishedEvent(5);
        register(id, user(3007));
        register(id, user(3008));

        ResponseEntity<List> res = client.http.get().uri("/api/registrations/mine")
                .headers(h -> h.setBearerAuth(user(3007))).retrieve().toEntity(List.class);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat((List<Map>) res.getBody()).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("eventId", (int) id).containsEntry("title", "Seats"));
    }

    @Test
    void capacityChangeMovesFreeSeatsButNeverBelowRegistrations() {
        long id = publishedEvent(3);
        register(id, user(3009));
        register(id, user(3010));                                       // 2 taken, 1 free

        assertThat(updateCapacity(id, 1).getStatusCode().value()).isEqualTo(409);   // below 2 taken
        assertThat(availability(id)).containsEntry("remaining", 1);

        assertThat(updateCapacity(id, 10).getStatusCode().value()).isEqualTo(200);
        assertThat(availability(id)).containsEntry("capacity", 10).containsEntry("remaining", 8);
    }

    // ---------- helpers ----------

    private String user(long id) {
        return tokens.forUser(id, "USER");
    }

    private long publishedEvent(int capacity) {
        return client.createPublished(organizer, eventWithCapacity(capacity));
    }

    private static Map<String, Object> eventWithCapacity(int capacity) {
        Map<String, Object> body = newEvent("Seats", "Bern", daysFromNow(20), List.of());
        body.put("capacity", capacity);
        return body;
    }

    private ResponseEntity<Map> register(long eventId, String token) {
        return client.post("/api/events/" + eventId + "/registrations", token);
    }

    private Map availability(long eventId) {
        return client.get("/api/events/" + eventId + "/availability", null).getBody();
    }

    private ResponseEntity<Map> updateCapacity(long eventId, int capacity) {
        Map<String, Object> body = new HashMap<>(eventWithCapacity(capacity));
        // Send the current version (optimistic locking on the event itself).
        body.put("version", ((Number) client.get("/api/events/" + eventId, organizer).getBody().get("version")).longValue());
        return client.put("/api/events/" + eventId, organizer, body);
    }
}
