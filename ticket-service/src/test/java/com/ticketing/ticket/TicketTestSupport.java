package com.ticketing.ticket;

import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.ticket.payment.PaymentNotification;
import com.ticketing.ticket.payment.WebhookSignature;

import tools.jackson.databind.json.JsonMapper;

/** HTTP calls, signed webhooks and Kafka reads shared by the ticket-service tests. */
@SuppressWarnings("rawtypes")
final class TicketTestSupport {

    /** Unique registration ids across tests that share one database and topic. */
    private static final AtomicLong NEXT_REGISTRATION = new AtomicLong(System.nanoTime() % 1_000_000_000L);

    private final RestClient http;
    private final WebhookSignature signature;
    private final JsonMapper json;
    private final String bootstrapServers;

    TicketTestSupport(int port, WebhookSignature signature, JsonMapper json, String bootstrapServers) {
        this.http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })
                .build();
        this.signature = signature;
        this.json = json;
        this.bootstrapServers = bootstrapServers;
    }

    static long nextRegistrationId() {
        return NEXT_REGISTRATION.incrementAndGet();
    }

    String body(PaymentNotification n) {
        return json.writeValueAsString(n);
    }

    /** Posts a notification the way the provider does: signed body, Idempotency-Key header. */
    ResponseEntity<Map> webhook(PaymentNotification n, String idempotencyKey) {
        String body = body(n);
        return rawWebhook(body, signature.sign(body), idempotencyKey);
    }

    /** As the provider would call it from inside a trace of its own (W3C traceparent header). */
    ResponseEntity<Map> tracedWebhook(PaymentNotification n, String idempotencyKey, String traceParent) {
        String body = body(n);
        return rawWebhook(body, signature.sign(body), idempotencyKey, traceParent);
    }

    ResponseEntity<Map> rawWebhook(String body, String signatureHeader, String idempotencyKey) {
        return rawWebhook(body, signatureHeader, idempotencyKey, null);
    }

    private ResponseEntity<Map> rawWebhook(String body, String signatureHeader, String idempotencyKey,
                                           String traceParent) {
        return http.post().uri("/api/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> {
                    if (signatureHeader != null) {
                        h.set(WebhookSignature.HEADER, signatureHeader);
                    }
                    if (traceParent != null) {
                        h.set("traceparent", traceParent);
                    }
                    h.set("Idempotency-Key", idempotencyKey);
                })
                .body(body)
                .retrieve().toEntity(Map.class);
    }

    ResponseEntity<Map> get(String path, String token) {
        return http.get().uri(path).headers(h -> bearer(h, token)).retrieve().toEntity(Map.class);
    }

    ResponseEntity<List> getList(String path, String token) {
        return http.get().uri(path).headers(h -> bearer(h, token)).retrieve().toEntity(List.class);
    }

    ResponseEntity<Map> post(String path, String token) {
        return http.post().uri(path).headers(h -> bearer(h, token)).retrieve().toEntity(Map.class);
    }

    /** Every record on {@code topic} with this key, read from the beginning, once at least {@code atLeast} are there. */
    List<ConsumerRecord<String, String>> records(String topic, String key, int atLeast, Duration timeout) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = new KafkaConsumer<>(props, new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of(topic));
            List<ConsumerRecord<String, String>> found = new ArrayList<>();
            await().atMost(timeout).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(r -> {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                });
                return found.size() >= atLeast;
            });
            return found;
        }
    }

    static String type(ConsumerRecord<?, ?> record) {
        return new String(record.headers().lastHeader(TicketingEvents.TYPE_HEADER).value(), StandardCharsets.UTF_8);
    }

    private static void bearer(HttpHeaders headers, String token) {
        if (token != null) {
            headers.setBearerAuth(token);
        }
    }
}
