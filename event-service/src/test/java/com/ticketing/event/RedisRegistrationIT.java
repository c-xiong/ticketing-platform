package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.ticketing.event.TestJwtConfiguration.TestTokens;
import com.ticketing.event.jobs.SeatReconciliationJob;
import com.ticketing.event.jobs.SeatReconciliationJob.Report;
import com.ticketing.event.registration.redis.RegistrationIdGenerator;
import com.ticketing.event.registration.redis.SeatInventory;

/** The Redis seat gate: loading on publish, staying in step with the organizer, and reconciliation. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.registration.strategy=redis", "app.jobs.enabled=false"})
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class RedisRegistrationIT {

    static final long ORGANIZER = 2301;

    @LocalServerPort int port;
    @Autowired TestTokens tokens;
    @Autowired StringRedisTemplate redis;
    @Autowired SeatInventory inventory;
    @Autowired SeatReconciliationJob reconciliation;
    @Autowired JdbcClient jdbc;

    EventTestClient client;
    String organizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(ORGANIZER, "ORGANIZER");
    }

    @Test
    void publishingLoadsTheSeatsIntoRedisUntilTheEventStarts() {
        long id = publishedEvent(5);

        assertThat(redis.opsForValue().get(SeatInventory.stockKey(id))).isEqualTo("5");
        long ttlSeconds = redis.getExpire(SeatInventory.stockKey(id));
        assertThat(ttlSeconds).isBetween(2 * 86_400L - 120, 2 * 86_400L);   // the event starts in 2 days
    }

    @Test
    void registrationTakesTheSeatInRedisAndInTheDatabaseWithAGeneratedId() {
        long id = publishedEvent(5);

        ResponseEntity<Map> res = register(id, 4001);

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        long registrationId = ((Number) res.getBody().get("id")).longValue();
        assertThat(registrationId).isGreaterThan(1L << 32);                 // from the id generator
        assertThat(RegistrationIdGenerator.timestampOf(registrationId)).isBetween(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(1));
        assertThat(inventory.snapshot(id).stock()).isEqualTo(4);
        assertThat(inventory.snapshot(id).users()).containsExactly(4001L);
        assertThat(remainingInDatabase(id)).isEqualTo(4);
    }

    @Test
    void secondAttemptIsRejectedByRedisWithoutTakingASeat() {
        long id = publishedEvent(5);
        register(id, 4002);

        ResponseEntity<Map> again = register(id, 4002);

        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(again.getBody()).containsEntry("code", "ALREADY_REGISTERED");
        assertThat(inventory.snapshot(id).stock()).isEqualTo(4);
    }

    @Test
    void afterRedisLosesTheKeysTheFirstRequestReloadsThemFromTheDatabase() {
        long id = publishedEvent(3);
        register(id, 4003);
        inventory.remove(id);                                               // e.g. Redis restarted empty

        assertThat(register(id, 4004).getStatusCode().value()).isEqualTo(201);
        assertThat(inventory.snapshot(id).stock()).isEqualTo(1);
        assertThat(inventory.snapshot(id).users()).containsExactlyInAnyOrder(4003L, 4004L);
        assertThat(register(id, 4003).getBody()).containsEntry("code", "ALREADY_REGISTERED");
    }

    @Test
    void cancellingClosesTheGateAndCapacityChangesMoveTheStock() {
        long id = publishedEvent(5);
        Map current = client.get("/api/events/" + id, null).getBody();
        Map<String, Object> update = newEvent("Gate", "Sion", daysFromNow(2), List.of());
        update.put("capacity", 8);
        update.put("version", current.get("version"));
        client.put("/api/events/" + id, organizer, update);
        assertThat(inventory.snapshot(id).stock()).isEqualTo(8);

        client.post("/api/events/" + id + "/cancel", organizer);

        assertThat(inventory.snapshot(id)).isNull();
        assertThat(register(id, 4005).getBody()).containsEntry("code", "REGISTRATION_NOT_OPEN");
    }

    @Test
    void reconciliationRepairsADriftOnlyWhenItIsSeenTwiceInARow() {
        long id = publishedEvent(10);
        register(id, 4006);
        // Simulate drift: a lost compensation left a phantom user, and the stock is wrong.
        redis.opsForValue().set(SeatInventory.stockKey(id), "3");
        redis.opsForSet().add(SeatInventory.usersKey(id), "9999");

        Report first = reconciliation.reconcileAll();
        assertThat(first.suspected()).isGreaterThanOrEqualTo(1);
        assertThat(inventory.snapshot(id).stock()).isEqualTo(3);            // not touched yet: maybe in flight

        Report second = reconciliation.reconcileAll();
        assertThat(second.repaired()).isGreaterThanOrEqualTo(1);
        assertThat(inventory.snapshot(id).stock()).isEqualTo(9);            // back to the database's value
        assertThat(inventory.snapshot(id).users()).containsExactly(4006L);

        Report third = reconciliation.reconcileAll();
        assertThat(third.repaired()).isZero();
    }

    @Test
    void aConsistentGateIsNeverTouched() {
        long id = publishedEvent(4);
        register(id, 4007);

        reconciliation.reconcileAll();
        reconciliation.reconcileAll();

        assertThat(redis.hasKey("reconcile:suspect:" + id)).isFalse();
        assertThat(inventory.snapshot(id).stock()).isEqualTo(3);
    }

    // ---------- helpers ----------

    private long publishedEvent(int capacity) {
        Map<String, Object> body = newEvent("Gate", "Sion", daysFromNow(2), List.of());
        body.put("capacity", capacity);
        return client.createPublished(organizer, body);
    }

    private ResponseEntity<Map> register(long eventId, long userId) {
        return client.post("/api/events/" + eventId + "/registrations", tokens.forUser(userId, "USER"));
    }

    private int remainingInDatabase(long eventId) {
        return jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }
}
