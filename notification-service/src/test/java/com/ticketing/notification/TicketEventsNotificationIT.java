package com.ticketing.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.PaymentRefunded;
import com.ticketing.common.events.TicketingEvents.TicketConfirmed;
import com.ticketing.notification.TestJwtConfiguration.TestTokens;

import tools.jackson.databind.json.JsonMapper;

/** One notification per message, however often Kafka delivers it; unreadable messages don't block the rest. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TicketEventsNotificationIT.Containers.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class TicketEventsNotificationIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {

        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:18-alpine");
        }

        @Bean
        @ServiceConnection
        KafkaContainer kafka() {
            return new KafkaContainer("apache/kafka:4.1.0");
        }
    }

    @LocalServerPort int port;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;
    @Autowired TestTokens tokens;

    @Test
    void aRedeliveredMessageIsSentOnceAndEachNewMessageOnce() {
        long user = 6001;
        String messageId = UUID.randomUUID().toString();
        var confirmed = new TicketConfirmed(1, 501, 9, user, "Jazz Night", 2500, "CHF", Instant.now());

        send("TicketConfirmed", messageId, json.writeValueAsString(confirmed));
        send("TicketConfirmed", messageId, json.writeValueAsString(confirmed));   // redelivery
        send("PaymentRefunded", UUID.randomUUID().toString(), json.writeValueAsString(
                new PaymentRefunded(1, 501, 9, user, "Jazz Night", "pay_2", 2500, "CHF", "REFUNDED_ALREADY_PAID",
                        Instant.now())));

        await().atMost(Duration.ofSeconds(20)).until(() -> count(user) == 2);
        await().pollDelay(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(count(user)).isEqualTo(2);

        ResponseEntity<List> mine = RestClient.create("http://localhost:" + port).get()
                .uri("/api/notifications/mine")
                .headers(h -> h.setBearerAuth(tokens.forUser(user, "USER")))
                .retrieve().toEntity(List.class);
        List<Map> body = mine.getBody();
        assertThat(body).extracting(m -> m.get("kind")).containsExactlyInAnyOrder("TicketConfirmed", "PaymentRefunded");
        assertThat(body).extracting(m -> (String) m.get("body")).anyMatch(text -> text.contains("CHF 25.00"));
    }

    @Test
    void aMessageWithoutIdGoesToTheDeadLetterTopicAndTheNextOneIsStillSent() {
        long user = 6002;
        var confirmed = new TicketConfirmed(2, 502, 9, user, "Opera", 4000, "CHF", Instant.now());

        send("TicketConfirmed", null, json.writeValueAsString(confirmed));   // no messageId: can't deduplicate
        send("TicketConfirmed", UUID.randomUUID().toString(), json.writeValueAsString(confirmed));

        await().atMost(Duration.ofSeconds(20)).until(() -> count(user) == 1);
    }

    private void send(String type, String messageId, String value) {
        var record = new ProducerRecord<String, String>(TicketingEvents.TICKET_EVENTS, "501", value);
        record.headers().add(TicketingEvents.TYPE_HEADER, type.getBytes(StandardCharsets.UTF_8));
        if (messageId != null) {
            record.headers().add(TicketingEvents.MESSAGE_ID_HEADER, messageId.getBytes(StandardCharsets.UTF_8));
        }
        kafka.send(record).join();
    }

    private int count(long userId) {
        return jdbc.sql("SELECT count(*) FROM notifications WHERE user_id = :u").param("u", userId)
                .query(Integer.class).single();
    }
}
