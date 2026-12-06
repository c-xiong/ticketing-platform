package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import com.ticketing.event.TestJwtConfiguration.TestTokens;
import com.ticketing.event.registration.queue.QueueProperties;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The kafka strategy end to end: Lua → Redis stream (outbox) → relay → Kafka → listener → database.
 * Everything runs for real: Testcontainers PostgreSQL, Redis and Kafka (KRaft).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.registration.strategy=kafka", "app.jobs.enabled=false",
        "app.registration.queue.block=200ms", "app.registration.queue.claim-interval=1s"})
@Import({TestcontainersConfiguration.class, KafkaTestConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class KafkaRegistrationIT {

    @LocalServerPort int port;
    @Autowired TestTokens tokens;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ConsumerFactory<String, String> consumers;
    @Autowired QueueProperties props;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcClient jdbc;
    @Autowired MeterRegistry meters;

    EventTestClient client;
    String organizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(2501, "ORGANIZER");
    }

    @Test
    void registrationsTravelThroughTheStreamAndKafkaIntoTheDatabase() {
        long id = publishedEvent(10);

        for (long user = 7001; user <= 7005; user++) {
            assertThat(register(id, user)).isEqualTo(202);
        }

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(rows(id)).isEqualTo(5));
        assertThat(remainingInDatabase(id)).isEqualTo(5);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(redis.opsForStream().size(props.stream())).as("relayed and acknowledged").isZero());
        assertThat(client.get("/api/events/" + id + "/registrations/me", tokens.forUser(7001, "USER")).getBody())
                .containsEntry("status", "REGISTERED");
    }

    @Test
    void aDuplicateKafkaRecordIsWrittenOnlyOnce() throws Exception {
        long id = publishedEvent(5);
        register(id, 7101);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(rows(id)).isEqualTo(1));
        double before = processed("already_written");

        // The relay sent it, crashed before acknowledging the stream entry, and sent it again.
        kafka.send(props.topic(), Long.toString(id), "{\"eventId\":" + id + ",\"userId\":7101}").get(10, TimeUnit.SECONDS);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(processed("already_written")).isEqualTo(before + 1));
        assertThat(rows(id)).isEqualTo(1);
        assertThat(remainingInDatabase(id)).isEqualTo(4);
    }

    @Test
    void aPoisonRecordGoesToTheDeadLetterTopicAndTheListenerMovesOn() throws Exception {
        long id = publishedEvent(5);
        String poison = "this is not json " + System.nanoTime();

        kafka.send(props.topic(), Long.toString(id), poison).get(10, TimeUnit.SECONDS);
        register(id, 7201);                                      // same key, so same partition, after the poison

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(rows(id)).isEqualTo(1));
        assertThat(deadLetters()).contains(poison);
    }

    // ---------- helpers ----------

    private List<String> deadLetters() {
        List<String> values = new ArrayList<>();
        try (var consumer = consumers.createConsumer("dlt-reader-" + System.nanoTime(), "dlt-reader")) {
            consumer.subscribe(List.of(props.deadTopic()));
            long until = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < until) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    values.add(record.value());
                }
                if (!values.isEmpty()) {
                    break;
                }
            }
        }
        return values;
    }

    private long publishedEvent(int capacity) {
        Map<String, Object> body = newEvent("Kafka", "Neuchatel", daysFromNow(3), List.of());
        body.put("capacity", capacity);
        return client.createPublished(organizer, body);
    }

    private int register(long eventId, long userId) {
        return client.post("/api/events/" + eventId + "/registrations", tokens.forUser(userId, "USER"))
                .getStatusCode().value();
    }

    private int rows(long eventId) {
        return jdbc.sql("SELECT count(*) FROM registrations WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private int remainingInDatabase(long eventId) {
        return jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private double processed(String outcome) {
        var counter = meters.find("registrations.queue.processed").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }
}
