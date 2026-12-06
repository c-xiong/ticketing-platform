package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.OrderCancelled;
import com.ticketing.common.events.TicketingEvents.RegistrationHeld;
import com.ticketing.common.events.TicketingEvents.TicketConfirmed;
import com.ticketing.event.TestJwtConfiguration.TestTokens;
import com.ticketing.event.registration.redis.SeatInventory;

import tools.jackson.databind.json.JsonMapper;

/**
 * event-service's side of a paid registration, against a real Kafka: the seat is held and
 * announced through the outbox; the order's outcome comes back from ticket-service and either
 * makes the registration final or gives the seat back (database and Redis gate).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.registration.strategy=redis", "app.jobs.enabled=false", "app.ticket-events.enabled=true"})
@Import({TestcontainersConfiguration.class, KafkaTestConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class PaidRegistrationIT {

    static final long ORGANIZER = 2801;

    @LocalServerPort int port;
    @Autowired TestTokens tokens;
    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired KafkaContainer kafkaContainer;
    @Autowired JsonMapper json;

    EventTestClient client;
    String organizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(ORGANIZER, "ORGANIZER");
    }

    @Test
    void registeringForAPaidEventHoldsTheSeatAndAnnouncesItThroughTheOutbox() {
        long eventId = paidEvent(3, 2500);

        ResponseEntity<Map> res = register(eventId, 5001);

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(res.getBody()).containsEntry("status", "PENDING_PAYMENT");
        long registrationId = ((Number) res.getBody().get("id")).longValue();
        assertThat(remaining(eventId)).isEqualTo(2);

        ConsumerRecord<String, String> record = awaitRecord(TicketingEvents.REGISTRATION_EVENTS,
                Long.toString(registrationId));
        RegistrationHeld held = json.readValue(record.value(), RegistrationHeld.class);
        assertThat(held.eventId()).isEqualTo(eventId);
        assertThat(held.userId()).isEqualTo(5001);
        assertThat(held.priceCents()).isEqualTo(2500);
        assertThat(held.currency()).isEqualTo("CHF");
        assertThat(header(record, TicketingEvents.TYPE_HEADER)).isEqualTo("RegistrationHeld");
        assertThat(header(record, TicketingEvents.MESSAGE_ID_HEADER)).isNotBlank();
        // The relay marked the row once Kafka acknowledged it.
        await().atMost(Duration.ofSeconds(10)).until(() -> unpublishedOutboxRows() == 0);
    }

    @Test
    void anOrderCancelledGivesTheSeatBackOnceEvenIfDeliveredTwice() {
        long eventId = paidEvent(2, 1000);
        long registrationId = registrationId(register(eventId, 5011));
        assertThat(redis.opsForSet().isMember(SeatInventory.usersKey(eventId), "5011")).isTrue();

        OrderCancelled cancelled = new OrderCancelled(77, registrationId, eventId, 5011, "Paid", "PAYMENT_TIMEOUT",
                Instant.now());
        publish("OrderCancelled", registrationId, cancelled);
        publish("OrderCancelled", registrationId, cancelled);   // redelivery, as at-least-once allows

        await().atMost(Duration.ofSeconds(15)).until(() -> registrationCount(eventId) == 0);
        // Settle: the second message must not hand out a seat that was never taken.
        await().pollDelay(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(remaining(eventId)).isEqualTo(2);
        assertThat(redis.opsForValue().get(SeatInventory.stockKey(eventId))).isEqualTo("2");
        assertThat(redis.opsForSet().isMember(SeatInventory.usersKey(eventId), "5011")).isFalse();
        // The seat is free again, for anyone, including the same user.
        assertThat(register(eventId, 5011).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void ticketConfirmedMakesItFinalAndALateCancelDoesNotRemoveIt() {
        long eventId = paidEvent(2, 1000);
        long registrationId = registrationId(register(eventId, 5021));

        publish("TicketConfirmed", registrationId,
                new TicketConfirmed(78, registrationId, eventId, 5021, "Paid", 1000, "CHF", Instant.now()));
        await().atMost(Duration.ofSeconds(15)).until(() -> "CONFIRMED".equals(status(registrationId)));

        publish("OrderCancelled", registrationId,
                new OrderCancelled(78, registrationId, eventId, 5021, "Paid", "PAYMENT_TIMEOUT", Instant.now()));
        await().pollDelay(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(status(registrationId)).isEqualTo("CONFIRMED");
        assertThat(remaining(eventId)).isEqualTo(1);
    }

    @Test
    void anUnreadableTicketEventGoesToTheDeadLetterTopicAndLaterOnesStillApply() {
        long eventId = paidEvent(2, 1000);
        long registrationId = registrationId(register(eventId, 5031));

        var poison = new ProducerRecord<String, String>(TicketingEvents.TICKET_EVENTS, Long.toString(registrationId),
                "{not json");
        poison.headers().add(TicketingEvents.TYPE_HEADER, "TicketConfirmed".getBytes(StandardCharsets.UTF_8));
        kafka.send(poison).join();
        publish("TicketConfirmed", registrationId,
                new TicketConfirmed(79, registrationId, eventId, 5031, "Paid", 1000, "CHF", Instant.now()));

        await().atMost(Duration.ofSeconds(20)).until(() -> "CONFIRMED".equals(status(registrationId)));
        ConsumerRecord<String, String> dead = awaitRecord(TicketingEvents.TICKET_EVENTS + ".DLT",
                Long.toString(registrationId));
        assertThat(dead.value()).isEqualTo("{not json");
    }

    @Test
    void freeEventsConfirmAtOnceAndAnnounceNothing() {
        Map<String, Object> body = newEvent("Free", "Bern", daysFromNow(3), List.of());
        long eventId = client.createPublished(organizer, body);
        int before = outboxRows();

        ResponseEntity<Map> res = register(eventId, 5041);

        assertThat(res.getBody()).containsEntry("status", "CONFIRMED");
        assertThat(outboxRows()).isEqualTo(before);
    }

    @Test
    void thePriceCannotChangeOncePublished() {
        long eventId = paidEvent(5, 1000);
        Map event = client.get("/api/events/" + eventId, organizer).getBody();
        Map<String, Object> update = new java.util.HashMap<>(Map.of("title", "Paid", "city", "Basel",
                "startsAt", event.get("startsAt"), "capacity", 5, "version", event.get("version"),
                "priceCents", 2000));

        assertThat(client.put("/api/events/" + eventId, organizer, update).getStatusCode().value()).isEqualTo(409);
        update.put("priceCents", 1000);   // unchanged is fine
        assertThat(client.put("/api/events/" + eventId, organizer, update).getStatusCode().value()).isEqualTo(200);
    }

    // ---------- helpers ----------

    private long paidEvent(int capacity, long priceCents) {
        Map<String, Object> body = newEvent("Paid", "Basel", daysFromNow(3), List.of());
        body.put("capacity", capacity);
        body.put("priceCents", priceCents);
        return client.createPublished(organizer, body);
    }

    private ResponseEntity<Map> register(long eventId, long userId) {
        return client.post("/api/events/" + eventId + "/registrations", tokens.forUser(userId, "USER"));
    }

    private static long registrationId(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        return ((Number) res.getBody().get("id")).longValue();
    }

    /** Plays ticket-service: a message on ticket-events, with the headers its outbox relay sets. */
    private void publish(String type, long registrationId, Object payload) {
        var record = new ProducerRecord<String, String>(TicketingEvents.TICKET_EVENTS, Long.toString(registrationId),
                json.writeValueAsString(payload));
        record.headers().add(TicketingEvents.TYPE_HEADER, type.getBytes(StandardCharsets.UTF_8));
        record.headers().add(TicketingEvents.MESSAGE_ID_HEADER,
                UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        kafka.send(record).join();
    }

    private ConsumerRecord<String, String> awaitRecord(String topic, String key) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaContainer.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = new KafkaConsumer<>(props, new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of(topic));
            List<ConsumerRecord<String, String>> found = new ArrayList<>();
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(r -> {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                });
                return !found.isEmpty();
            });
            return found.getFirst();
        }
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        return new String(record.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    private int remaining(long eventId) {
        return jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private int registrationCount(long eventId) {
        return jdbc.sql("SELECT count(*) FROM registrations WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private String status(long registrationId) {
        return jdbc.sql("SELECT status FROM registrations WHERE id = :id").param("id", registrationId)
                .query(String.class).optional().orElse(null);
    }

    private int outboxRows() {
        return jdbc.sql("SELECT count(*) FROM outbox").query(Integer.class).single();
    }

    private int unpublishedOutboxRows() {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Integer.class).single();
    }
}
