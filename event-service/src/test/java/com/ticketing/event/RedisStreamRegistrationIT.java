package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.ticketing.event.TestJwtConfiguration.TestTokens;
import com.ticketing.event.registration.queue.QueueProperties;
import com.ticketing.event.registration.queue.RegistrationMessage;
import com.ticketing.event.registration.queue.RegistrationWriter;
import com.ticketing.event.registration.queue.StreamConsumer;
import com.ticketing.event.registration.redis.SeatInventory;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Asynchronous registration through a Redis stream. The background consumer is off: each test
 * drives {@link StreamConsumer} by hand, so "a consumer crashed here" can be staged exactly.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.registration.strategy=redis-stream", "app.jobs.enabled=false",
        "app.registration.queue.consumer-enabled=false", "app.registration.queue.block=10ms"})
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class RedisStreamRegistrationIT {

    @LocalServerPort int port;
    @Autowired TestTokens tokens;
    @Autowired StreamConsumer consumer;
    @Autowired QueueProperties props;
    @Autowired StringRedisTemplate redis;
    @Autowired SeatInventory inventory;
    @Autowired RegistrationWriter writer;
    @Autowired JdbcClient jdbc;
    @Autowired MeterRegistry meters;

    EventTestClient client;
    String organizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(2401, "ORGANIZER");
        redis.delete(List.of(props.stream(), props.deadStream()));   // every test starts with an empty queue
        consumer.ensureGroup();
    }

    @Test
    void theRequestIsAcceptedAtOnceAndTheConsumerWritesTheRowLater() {
        long id = publishedEvent(5);

        ResponseEntity<Map> res = register(id, 5001);

        assertThat(res.getStatusCode().value()).isEqualTo(202);
        assertThat(res.getBody()).containsEntry("status", "PENDING");
        assertThat(res.getHeaders().getLocation()).hasToString("/api/events/" + id + "/registrations/me");
        assertThat(status(id, 5001)).containsEntry("status", "PENDING");
        assertThat(rows(id)).isZero();
        assertThat(redis.opsForStream().size(props.stream())).isEqualTo(1);

        assertThat(consumer.pollOnce()).isEqualTo(1);

        assertThat(status(id, 5001)).containsEntry("status", "REGISTERED");
        assertThat(rows(id)).isEqualTo(1);
        assertThat(remainingInDatabase(id)).isEqualTo(4);
        assertThat(redis.opsForStream().size(props.stream())).as("acknowledged and deleted").isZero();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void aMessageLeftByACrashedConsumerIsTakenOverFromThePendingList() {
        long id = publishedEvent(5);
        register(id, 5002);
        // Another instance reads the message and dies before acknowledging it.
        var stolen = redis.opsForStream().read(Consumer.from(props.group(), "crashed-instance"),
                StreamReadOptions.empty().count(10), StreamOffset.create(props.stream(), ReadOffset.lastConsumed()));
        assertThat(stolen).hasSize(1);
        assertThat(pendingCount()).isEqualTo(1);

        assertThat(consumer.pollOnce()).as("not new any more: no one else gets it from '>'").isZero();
        assertThat(rows(id)).isZero();

        assertThat(consumer.claimStale(Duration.ZERO)).isEqualTo(1);

        assertThat(rows(id)).isEqualTo(1);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void aRedeliveredMessageIsWrittenOnlyOnce() {
        long id = publishedEvent(5);
        register(id, 5003);
        consumer.pollOnce();
        double before = processed("already_written");
        // The same message again: the first consumer wrote the row, then crashed before XACK.
        redis.opsForStream().add(props.stream(), Map.of("eventId", Long.toString(id), "userId", "5003"));

        assertThat(consumer.pollOnce()).isEqualTo(1);

        assertThat(rows(id)).isEqualTo(1);
        assertThat(remainingInDatabase(id)).isEqualTo(4);
        assertThat(processed("already_written")).isEqualTo(before + 1);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void aPoisonMessageIsDeadLetteredAtOnceAndDoesNotHoldUpTheOthers() {
        long id = publishedEvent(5);
        redis.opsForStream().add(props.stream(), Map.of("eventId", "not-a-number", "userId", "x"));
        register(id, 5004);

        assertThat(consumer.pollOnce()).isEqualTo(2);

        var dead = redis.opsForStream().range(props.deadStream(), org.springframework.data.domain.Range.unbounded());
        assertThat(dead).hasSize(1);
        assertThat(dead.getFirst().getValue()).containsEntry("eventId", "not-a-number").containsKey("reason");
        assertThat(rows(id)).isEqualTo(1);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void aMessageThatKeepsFailingIsRetriedThenDeadLetteredAndItsSeatGivenBack() {
        long id = publishedEvent(5);
        QueueProperties failingQueue = new QueueProperties("stream:test-failing", "stream:test-failing:dead", "g",
                false, Duration.ofMillis(10), Duration.ZERO, Duration.ZERO, 3, "unused");
        redis.delete(List.of(failingQueue.stream(), failingQueue.deadStream()));
        StreamConsumer failing = new StreamConsumer(redis, failingQueue, "c1", new StreamConsumer.Handler() {
            @Override
            public void handle(Map<String, String> fields) {
                throw new IllegalStateException("database unavailable");   // a transient failure, every time
            }

            @Override
            public void onDead(Map<String, String> fields) {
                writer.abandon(RegistrationMessage.fromFields(fields));
            }
        }, meters);
        failing.ensureGroup();
        assertThat(inventory.reserve(id, 5005)).isEqualTo(SeatInventory.Reservation.RESERVED);
        redis.opsForStream().add(failingQueue.stream(), Map.of("eventId", Long.toString(id), "userId", "5005"));

        failing.pollOnce();                          // delivery 1 fails
        failing.claimStale(Duration.ZERO);           // delivery 2 fails
        failing.claimStale(Duration.ZERO);           // delivery 3 fails
        assertThat(redis.opsForStream().size(failingQueue.deadStream())).isZero();
        failing.claimStale(Duration.ZERO);           // 3 deliveries reached: give up

        assertThat(redis.opsForStream().size(failingQueue.deadStream())).isEqualTo(1);
        assertThat(inventory.holds(id, 5005)).isFalse();
        assertThat(inventory.snapshot(id).stock()).as("seat given back").isEqualTo(5);
        assertThat(status(id, 5005)).containsEntry("status", "REJECTED").containsEntry("reason", "FAILED");
    }

    @Test
    void aRegistrationQueuedBeforeTheEventWasCancelledIsRejected() {
        long id = publishedEvent(5);
        assertThat(register(id, 5006).getStatusCode().value()).isEqualTo(202);
        client.post("/api/events/" + id + "/cancel", organizer);

        consumer.pollOnce();

        assertThat(rows(id)).isZero();
        assertThat(status(id, 5006)).containsEntry("status", "REJECTED")
                .containsEntry("reason", "REGISTRATION_NOT_OPEN");
    }

    @Test
    void manyUsersRaceForFewSeatsAndExactlyThatManyRowsAreWritten() throws Exception {
        long id = publishedEvent(20);

        List<ResponseEntity<Map>> results = race(id, 100);

        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 202)).hasSize(20);
        assertThat(results.stream().filter(r -> r.getStatusCode().value() == 409).map(r -> r.getBody().get("code")))
                .hasSize(80).allMatch("SOLD_OUT"::equals);
        while (consumer.pollOnce() > 0) {
            // drain the queue
        }
        assertThat(rows(id)).isEqualTo(20);
        assertThat(remainingInDatabase(id)).isZero();
    }

    // ---------- helpers ----------

    private long publishedEvent(int capacity) {
        Map<String, Object> body = newEvent("Queue", "Fribourg", daysFromNow(3), List.of());
        body.put("capacity", capacity);
        return client.createPublished(organizer, body);
    }

    private ResponseEntity<Map> register(long eventId, long userId) {
        return client.post("/api/events/" + eventId + "/registrations", tokens.forUser(userId, "USER"));
    }

    private Map status(long eventId, long userId) {
        return client.get("/api/events/" + eventId + "/registrations/me", tokens.forUser(userId, "USER")).getBody();
    }

    private List<ResponseEntity<Map>> race(long eventId, int users) throws Exception {
        List<String> userTokens = new ArrayList<>();
        for (int i = 0; i < users; i++) {
            userTokens.add(tokens.forUser(60_000L + i, "USER"));
        }
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(users);
        try {
            List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
            for (String token : userTokens) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return client.post("/api/events/" + eventId + "/registrations", token);
                }));
            }
            start.countDown();
            List<ResponseEntity<Map>> results = new ArrayList<>();
            for (Future<ResponseEntity<Map>> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private int rows(long eventId) {
        return jdbc.sql("SELECT count(*) FROM registrations WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private int remainingInDatabase(long eventId) {
        return jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private long pendingCount() {
        return redis.opsForStream().pending(props.stream(), props.group()).getTotalPendingMessages();
    }

    private double processed(String outcome) {
        var counter = meters.find("registrations.queue.processed").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }
}
