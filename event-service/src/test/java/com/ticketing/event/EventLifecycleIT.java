package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

import com.ticketing.event.TestJwtConfiguration.TestTokens;

/** Lifecycle, ownership and optimistic locking, over real HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class EventLifecycleIT {

    static final long OWNER = 1001;
    static final long OTHER_ORGANIZER = 1002;

    @LocalServerPort
    int port;

    @Autowired
    TestTokens tokens;

    EventTestClient client;
    String owner;
    String otherOrganizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        owner = tokens.forUser(OWNER, "ORGANIZER");
        otherOrganizer = tokens.forUser(OTHER_ORGANIZER, "ORGANIZER");
    }

    // ---------- lifecycle ----------

    @Test
    void newEventIsDraftOwnedByCallerWithVersionZero() {
        Map body = client.create(owner, newEvent("Lifecycle", "Basel", daysFromNow(10), List.of("Tech", "tech", "JAVA"))).getBody();

        assertThat(body).containsEntry("status", "DRAFT").containsEntry("version", 0)
                .containsEntry("ownerId", (int) OWNER);
        assertThat((List<String>) body.get("tags")).containsExactly("tech", "java");   // normalized, deduplicated
    }

    @Test
    void draftIsVisibleOnlyToItsOwner() {
        long id = id(client.create(owner, newEvent("Secret draft", "Basel", daysFromNow(10), List.of())));

        assertThat(client.get("/api/events/" + id, owner).getStatusCode().value()).isEqualTo(200);
        assertThat(client.get("/api/events/" + id, null).getStatusCode().value()).isEqualTo(404);
        assertThat(client.get("/api/events/" + id, otherOrganizer).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void publishThenCancelFollowsTheStateMachine() {
        long id = id(client.create(owner, newEvent("Flow", "Basel", daysFromNow(10), List.of())));

        assertThat(client.post("/api/events/" + id + "/publish", owner).getBody()).containsEntry("status", "PUBLISHED");
        assertThat(client.post("/api/events/" + id + "/publish", owner).getStatusCode().value()).isEqualTo(409);
        assertThat(client.post("/api/events/" + id + "/cancel", owner).getBody()).containsEntry("status", "CANCELLED");
        assertThat(client.put("/api/events/" + id, owner, update("Edited", 2)).getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void onlyDraftsCanBeDeleted() {
        long draft = id(client.create(owner, newEvent("Draft", "Basel", daysFromNow(10), List.of())));
        long published = client.createPublished(owner, newEvent("Published", "Basel", daysFromNow(10), List.of()));

        assertThat(client.delete("/api/events/" + draft, owner).getStatusCode().value()).isEqualTo(204);
        assertThat(client.delete("/api/events/" + published, owner).getStatusCode().value()).isEqualTo(409);
    }

    // ---------- ownership ----------

    @Test
    void anotherOrganizerCannotChangeMyEvent() {
        long id = client.createPublished(owner, newEvent("Mine", "Basel", daysFromNow(10), List.of()));

        assertThat(client.put("/api/events/" + id, otherOrganizer, update("Hijack", 1)).getStatusCode().value()).isEqualTo(403);
        assertThat(client.post("/api/events/" + id + "/cancel", otherOrganizer).getStatusCode().value()).isEqualTo(403);
        assertThat(client.get("/api/events/" + id, null).getBody()).containsEntry("title", "Mine");   // unchanged
    }

    @Test
    void mineListsOnlyMyEventsInEveryStatus() {
        long draft = id(client.create(owner, newEvent("My draft", "Basel", daysFromNow(10), List.of())));
        client.create(otherOrganizer, newEvent("Not mine", "Basel", daysFromNow(10), List.of()));

        List<Map> mine = client.http.get().uri("/api/events/mine")
                .headers(h -> h.setBearerAuth(owner)).retrieve().body(List.class);

        assertThat(mine).extracting(e -> ((Number) e.get("id")).longValue()).contains(draft);
        assertThat(mine).allSatisfy(e -> assertThat(e.get("ownerId")).isEqualTo((int) OWNER));
    }

    // ---------- optimistic locking ----------

    @Test
    void updateWithCurrentVersionSucceedsAndIncrementsIt() {
        long id = id(client.create(owner, newEvent("v0", "Basel", daysFromNow(10), List.of())));

        ResponseEntity<Map> res = client.put("/api/events/" + id, owner, update("v1", 0));

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).containsEntry("title", "v1").containsEntry("version", 1);
    }

    @Test
    void updateWithStaleVersionIs409AndDoesNotOverwrite() {
        long id = id(client.create(owner, newEvent("Original", "Basel", daysFromNow(10), List.of())));
        client.put("/api/events/" + id, owner, update("First edit", 0));          // version 0 -> 1

        ResponseEntity<Map> stale = client.put("/api/events/" + id, owner, update("Second edit", 0));

        assertThat(stale.getStatusCode().value()).isEqualTo(409);
        assertThat(client.get("/api/events/" + id, owner).getBody()).containsEntry("title", "First edit");
    }

    /** Two editors load version 0 and save at the same moment: exactly one wins, the other gets 409. */
    @Test
    void concurrentEditsWithTheSameVersionLetExactlyOneWin() throws Exception {
        long id = id(client.create(owner, newEvent("Race", "Basel", daysFromNow(10), List.of())));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = pool.submit(() -> { start.await(); return status(update("Editor A", 0), id); });
            Future<Integer> b = pool.submit(() -> { start.await(); return status(update("Editor B", 0), id); });
            start.countDown();                                   // release both threads together

            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(200, 409);
            assertThat(client.get("/api/events/" + id, owner).getBody()).containsEntry("version", 1);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- helpers ----------

    private int status(Map<String, Object> body, long id) {
        return client.put("/api/events/" + id, owner, body).getStatusCode().value();
    }

    private static Map<String, Object> update(String title, long version) {
        Map<String, Object> body = new HashMap<>(newEvent(title, "Basel", daysFromNow(11), List.of("tech")));
        body.put("version", version);
        return body;
    }

    private static long id(ResponseEntity<Map> res) {
        return ((Number) res.getBody().get("id")).longValue();
    }
}
