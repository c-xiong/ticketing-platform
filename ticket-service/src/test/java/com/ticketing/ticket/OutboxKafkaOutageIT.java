package com.ticketing.ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.kafka.KafkaContainer;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.RegistrationHeld;
import com.ticketing.ticket.order.Order;
import com.ticketing.ticket.order.OrderService;
import com.ticketing.ticket.payment.PaymentNotification;
import com.ticketing.ticket.payment.WebhookSignature;

import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka goes away for a while: confirming an order still works (it only needs the database), the
 * TicketConfirmed message waits in the outbox, and it is published once Kafka is back.
 *
 * The broker container is paused, not stopped: its port stays the same, as for a broker that
 * hangs or a network partition, and the producer's timeouts are what notice it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.orders.expiry-enabled=false",
                "app.outbox.send-timeout=3s",
                "spring.kafka.producer.properties.max.block.ms=2000",
                "spring.kafka.producer.properties.request.timeout.ms=2000",
                "spring.kafka.producer.properties.delivery.timeout.ms=3000"})
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class OutboxKafkaOutageIT {

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired OrderService orderService;
    @Autowired WebhookSignature signature;
    @Autowired JsonMapper json;
    @Autowired KafkaContainer kafka;

    @Test
    @SuppressWarnings("rawtypes")
    void eventsWrittenWhileKafkaIsDownArePublishedWhenItIsBack() {
        TicketTestSupport api = new TicketTestSupport(port, signature, json, kafka.getBootstrapServers());
        long registrationId = TicketTestSupport.nextRegistrationId();
        Order order = orderService.open(new RegistrationHeld(registrationId, 9, 777, "Opera", 4000, "CHF",
                Instant.now())).orElseThrow();
        // Kafka is up and the relay works: nothing waiting.
        await().atMost(Duration.ofSeconds(20)).until(() -> unpublished() == 0);

        kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId()).exec();
        try {
            ResponseEntity<Map> res = api.webhook(new PaymentNotification(order.id(), "pay_outage", 4000, "CHF",
                    "SUCCEEDED"), UUID.randomUUID().toString());

            // The payment is accepted while Kafka is unreachable ...
            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat(res.getBody()).containsEntry("outcome", "CONFIRMED");
            // ... and its message stays in the outbox through several failed relay rounds.
            await().pollDelay(Duration.ofSeconds(8)).atMost(Duration.ofSeconds(10)).until(() -> true);
            assertThat(unpublished()).isEqualTo(1);
        } finally {
            kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(60)).until(() -> unpublished() == 0);
        List<ConsumerRecord<String, String>> records = api.records(TicketingEvents.TICKET_EVENTS,
                Long.toString(registrationId), 1, Duration.ofSeconds(30));
        assertThat(records).extracting(TicketTestSupport::type).contains("TicketConfirmed");
    }

    private int unpublished() {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Integer.class).single();
    }
}
