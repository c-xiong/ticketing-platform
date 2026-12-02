package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.ticketing.event.TestJwtConfiguration.TestTokens;

/**
 * Many users register for the same event at the same moment, over real HTTP.
 * Each subclass runs these tests with one seat-allocation strategy.
 *
 * The invariant checked every time: seats taken (rows in registrations) + seats left = capacity.
 * Overselling would break it one way, a lost seat the other way.
 */
@SuppressWarnings({"rawtypes"})
abstract class SeatContentionTests {

    static final int CAPACITY = 20;
    static final int USERS = 100;          // 5x more people than seats

    @LocalServerPort
    int port;

    @Autowired
    TestTokens tokens;

    @Autowired
    JdbcClient jdbc;

    EventTestClient client;
    String organizer;

    /** Optimistic locking may give up (BUSY) after its retries, leaving seats unsold. */
    abstract boolean mayGiveUpUnderContention();

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(9000, "ORGANIZER");
    }

    @Test
    void manyUsersRaceForFewSeatsWithoutOverselling() throws Exception {
        long eventId = publishedEvent();

        List<ResponseEntity<Map>> results = raceToRegister(eventId, USERS, userIndex -> 10_000L + userIndex);

        long created = results.stream().filter(r -> r.getStatusCode().value() == 201).count();
        List<Object> conflictCodes = results.stream().filter(r -> r.getStatusCode().value() == 409)
                .map(r -> r.getBody().get("code")).toList();
        int registered = registrationsFor(eventId);
        int remaining = remainingFor(eventId);
        System.out.printf("[%s] 201=%d, 409=%d %s, registered=%d, remaining=%d%n",
                getClass().getSimpleName(), created, conflictCodes.size(), summarize(conflictCodes), registered, remaining);

        assertThat(created + conflictCodes.size()).as("only 201 or 409, no errors").isEqualTo(USERS);
        assertThat(registered).as("every 201 is a stored row").isEqualTo(created);
        assertThat(registered + remaining).as("taken + left = capacity").isEqualTo(CAPACITY);
        if (mayGiveUpUnderContention()) {
            assertThat(conflictCodes).allMatch(c -> c.equals("SOLD_OUT") || c.equals("BUSY"));
        } else {
            assertThat(registered).as("demand exceeds supply, so every seat goes").isEqualTo(CAPACITY);
            assertThat(conflictCodes).allMatch("SOLD_OUT"::equals);
        }
    }

    @Test
    void sameUserClickingManyTimesGetsOneSeat() throws Exception {
        long eventId = publishedEvent();

        List<ResponseEntity<Map>> results = raceToRegister(eventId, 20, userIndex -> 77_777L);

        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 201)).hasSize(1);
        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 409).map(r -> r.getBody().get("code")))
                .allMatch(c -> c.equals("ALREADY_REGISTERED") || (mayGiveUpUnderContention() && c.equals("BUSY")));
        assertThat(registrationsFor(eventId)).isEqualTo(1);
        assertThat(remainingFor(eventId)).as("seats taken by the losers were given back").isEqualTo(CAPACITY - 1);
    }

    // ---------- helpers ----------

    interface UserIds { long of(int index); }

    /** Starts all requests at the same instant with a CountDownLatch. */
    private List<ResponseEntity<Map>> raceToRegister(long eventId, int requests, UserIds userIds) throws Exception {
        List<String> userTokens = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            userTokens.add(tokens.forUser(userIds.of(i), "USER"));    // sign tokens before the race
        }
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        try {
            List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
            for (String token : userTokens) {
                futures.add(pool.submit(() -> {
                    start.await();                                // every thread waits here...
                    return client.post("/api/events/" + eventId + "/registrations", token);
                }));
            }
            start.countDown();                                    // ...and all are released at once
            List<ResponseEntity<Map>> results = new ArrayList<>();
            for (Future<ResponseEntity<Map>> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private long publishedEvent() {
        Map<String, Object> body = newEvent("Contention", "Geneva", daysFromNow(30), List.of());
        body.put("capacity", CAPACITY);
        return client.createPublished(organizer, body);
    }

    private int registrationsFor(long eventId) {
        return jdbc.sql("SELECT count(*) FROM registrations WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private int remainingFor(long eventId) {
        return jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private static String summarize(List<Object> codes) {
        Map<Object, Long> counts = new java.util.TreeMap<>();
        codes.forEach(c -> counts.merge(c, 1L, Long::sum));
        return counts.toString();
    }
}
