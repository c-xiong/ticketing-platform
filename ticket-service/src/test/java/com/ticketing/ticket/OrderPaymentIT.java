package com.ticketing.ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;

import com.ticketing.common.events.TicketingEvents;
import com.ticketing.common.events.TicketingEvents.RegistrationHeld;
import com.ticketing.ticket.TestJwtConfiguration.TestTokens;
import com.ticketing.ticket.order.Order;
import com.ticketing.ticket.order.OrderRepository;
import com.ticketing.ticket.order.OrderService;
import com.ticketing.ticket.order.OrderStatus;
import com.ticketing.ticket.payment.PaymentNotification;
import com.ticketing.ticket.payment.WebhookSignature;

import tools.jackson.databind.json.JsonMapper;

/**
 * The order's life against a real PostgreSQL and Kafka: opened from a held seat, paid through the
 * signed webhook, expired by the scan, and every payment that can't be kept refunded.
 * The expiry scan is switched off so each test decides when it runs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.orders.expiry-enabled=false", "app.payments.simulator-enabled=true"})
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class OrderPaymentIT {

    static final long PRICE = 2500;

    @LocalServerPort int port;
    @Autowired TestTokens tokens;
    @Autowired JdbcClient jdbc;
    @Autowired OrderService orderService;
    @Autowired OrderRepository orders;
    @Autowired WebhookSignature signature;
    @Autowired JsonMapper json;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired KafkaContainer kafkaContainer;

    TicketTestSupport api;

    @BeforeEach
    void setUp() {
        api = new TicketTestSupport(port, signature, json, kafkaContainer.getBootstrapServers());
    }

    @Test
    void aHeldSeatOpensOneOrderEvenIfTheMessageIsDeliveredTwice() {
        long registrationId = TicketTestSupport.nextRegistrationId();
        Instant heldAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        RegistrationHeld held = new RegistrationHeld(registrationId, 7, 901, "Jazz Night", PRICE, "CHF", heldAt);

        sendHeld(held);
        sendHeld(held);   // a redelivery (new messageId, same registration)

        await().atMost(Duration.ofSeconds(20)).until(() -> orders.findByRegistration(registrationId).isPresent());
        await().pollDelay(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(count("SELECT count(*) FROM orders WHERE registration_id = " + registrationId)).isEqualTo(1);
        Order order = orders.findByRegistration(registrationId).orElseThrow();
        assertThat(order.status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(order.amountCents()).isEqualTo(PRICE);
        // The window counts from when the seat was taken, not from when the message arrived.
        assertThat(order.expiresAt()).isEqualTo(heldAt.plus(Duration.ofMinutes(10)));
    }

    @Test
    void aPaymentInTimeConfirmsTheOrderAndPublishesTicketConfirmed() {
        Order order = openOrder(Instant.now());

        ResponseEntity<Map> res = api.webhook(paid(order), UUID.randomUUID().toString());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).containsEntry("outcome", "CONFIRMED").containsEntry("replayed", false);
        assertThat(reload(order).status()).isEqualTo(OrderStatus.CONFIRMED);
        List<ConsumerRecord<String, String>> records = api.records(TicketingEvents.TICKET_EVENTS,
                Long.toString(order.registrationId()), 1, Duration.ofSeconds(20));
        assertThat(records).extracting(TicketTestSupport::type).containsExactly("TicketConfirmed");
    }

    @Test
    void theTraceOfThePaymentContinuesThroughTheOutboxIntoKafka() {
        Order order = openOrder(Instant.now());
        String traceId = UUID.randomUUID().toString().replace("-", "");          // 32 hex digits
        String callerSpan = "00f067aa0ba902b7";

        api.tracedWebhook(paid(order), UUID.randomUUID().toString(), "00-" + traceId + "-" + callerSpan + "-01");

        // The row remembers the request's trace...
        String stored = jdbc.sql("SELECT trace_parent FROM outbox WHERE message_key = :key")
                .param("key", Long.toString(order.registrationId())).query(String.class).single();
        assertThat(stored).startsWith("00-" + traceId + "-").doesNotContain(callerSpan);   // a span of ours
        // ...and the record the relay published later, from another thread, is still in that trace,
        // so consumers continue it.
        ConsumerRecord<String, String> record = api.records(TicketingEvents.TICKET_EVENTS,
                Long.toString(order.registrationId()), 1, Duration.ofSeconds(20)).getFirst();
        String header = new String(record.headers().lastHeader("traceparent").value(), StandardCharsets.UTF_8);
        assertThat(header).startsWith("00-" + traceId + "-");
    }

    @Test
    void aRetriedWebhookHasNoSecondEffectEvenWhenTheRetriesRace() throws Exception {
        Order order = openOrder(Instant.now());
        String key = UUID.randomUUID().toString();
        PaymentNotification n = paid(order);

        // The provider retries (timeouts on its side): five deliveries of one notification at once.
        ExecutorService pool = Executors.newFixedThreadPool(5);
        List<Future<ResponseEntity<Map>>> results = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            results.add(pool.submit((Callable<ResponseEntity<Map>>) () -> api.webhook(n, key)));
        }
        pool.shutdown();

        int replayed = 0;
        for (Future<ResponseEntity<Map>> f : results) {
            ResponseEntity<Map> res = f.get();
            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat(res.getBody()).containsEntry("outcome", "CONFIRMED");
            replayed += Boolean.TRUE.equals(res.getBody().get("replayed")) ? 1 : 0;
        }
        assertThat(replayed).isEqualTo(4);
        assertThat(count("SELECT count(*) FROM payments WHERE idempotency_key = '" + key + "'")).isEqualTo(1);
        assertThat(outboxTypes(order)).containsExactly("TicketConfirmed");
    }

    @Test
    void aPaymentAfterTheDeadlineIsRefundedEvenBeforeTheScanRan() {
        Order order = openOrder(Instant.now().minus(Duration.ofMinutes(11)));   // window closed a minute ago

        ResponseEntity<Map> res = api.webhook(paid(order), UUID.randomUUID().toString());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).containsEntry("outcome", "REFUNDED_ORDER_EXPIRED");
        Order now = reload(order);
        assertThat(now.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(now.cancelReason()).isEqualTo(Order.PAYMENT_TIMEOUT);
        // The seat goes back (OrderCancelled) and the money too (PaymentRefunded); never a ticket.
        assertThat(outboxTypes(order)).containsExactly("OrderCancelled", "PaymentRefunded");
    }

    @Test
    void theScanCancelsOnlyOrdersPastTheirDeadlineAndALatePaymentIsThenRefunded() {
        Order due = openOrder(Instant.now().minus(Duration.ofMinutes(11)));
        Order notYet = openOrder(Instant.now());

        await().atMost(Duration.ofSeconds(5)).until(() -> {
            orderService.expireDue();
            return reload(due).status() == OrderStatus.CANCELLED;
        });
        assertThat(reload(notYet).status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(outboxTypes(due)).containsExactly("OrderCancelled");

        ResponseEntity<Map> late = api.webhook(paid(due), UUID.randomUUID().toString());
        assertThat(late.getBody()).containsEntry("outcome", "REFUNDED_ORDER_EXPIRED");
        assertThat(reload(due).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(outboxTypes(due)).containsExactly("OrderCancelled", "PaymentRefunded");
    }

    @Test
    void aSecondPaymentForAPaidOrderIsRefunded() {
        Order order = openOrder(Instant.now());
        api.webhook(paid(order), UUID.randomUUID().toString());

        ResponseEntity<Map> second = api.webhook(
                new PaymentNotification(order.id(), "pay_second", PRICE, "CHF", "SUCCEEDED"), UUID.randomUUID().toString());

        assertThat(second.getBody()).containsEntry("outcome", "REFUNDED_ALREADY_PAID");
        assertThat(outboxTypes(order)).containsExactly("TicketConfirmed", "PaymentRefunded");
    }

    @Test
    void aWrongAmountIsRefundedAndAFailedPaymentChangesNothing() {
        Order order = openOrder(Instant.now());

        ResponseEntity<Map> failed = api.webhook(
                new PaymentNotification(order.id(), "pay_f", PRICE, "CHF", "FAILED"), UUID.randomUUID().toString());
        ResponseEntity<Map> wrong = api.webhook(
                new PaymentNotification(order.id(), "pay_w", PRICE - 1, "CHF", "SUCCEEDED"), UUID.randomUUID().toString());

        assertThat(failed.getBody()).containsEntry("outcome", "PAYMENT_FAILED");
        assertThat(wrong.getBody()).containsEntry("outcome", "REFUNDED_AMOUNT_MISMATCH");
        assertThat(reload(order).status()).isEqualTo(OrderStatus.PENDING_PAYMENT);   // still payable
    }

    @Test
    void anUnsignedOrTamperedWebhookIsRejectedAndChangesNothing() {
        Order order = openOrder(Instant.now());
        String body = api.body(paid(order));
        String tampered = body.replace("\"amountCents\":" + PRICE, "\"amountCents\":1");

        assertThat(api.rawWebhook(body, null, "k1").getStatusCode().value()).isEqualTo(401);
        assertThat(api.rawWebhook(body, "sha256=00", "k2").getStatusCode().value()).isEqualTo(401);
        assertThat(api.rawWebhook(tampered, signature.sign(body), "k3").getStatusCode().value()).isEqualTo(401);
        assertThat(api.rawWebhook(body, signature.sign(body), "").getStatusCode().value()).isEqualTo(400);

        assertThat(reload(order).status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(count("SELECT count(*) FROM payments WHERE order_id = " + order.id())).isZero();
    }

    @Test
    void usersSeeAndPayOnlyTheirOwnOrders() {
        Order order = openOrder(Instant.now());
        String owner = tokens.forUser(order.userId(), "USER");
        String someoneElse = tokens.forUser(order.userId() + 1, "USER");

        assertThat(api.get("/api/orders/" + order.id(), owner).getStatusCode().value()).isEqualTo(200);
        assertThat(api.get("/api/orders/" + order.id(), someoneElse).getStatusCode().value()).isEqualTo(404);
        assertThat(api.get("/api/orders/" + order.id(), null).getStatusCode().value()).isEqualTo(401);
        assertThat(api.post("/api/orders/" + order.id() + "/pay", someoneElse).getStatusCode().value()).isEqualTo(404);
        assertThat(api.getList("/api/orders/mine", owner).getBody()).hasSize(1);

        ResponseEntity<Map> paid = api.post("/api/orders/" + order.id() + "/pay", owner);

        assertThat(paid.getBody()).containsEntry("outcome", "CONFIRMED");
        assertThat(api.get("/api/orders/" + order.id(), owner).getBody()).containsEntry("status", "CONFIRMED");
    }

    // ---------- helpers ----------

    /** An order for a new registration and user, as if the seat was taken at {@code heldAt}. */
    private Order openOrder(Instant heldAt) {
        long registrationId = TicketTestSupport.nextRegistrationId();
        return orderService.open(new RegistrationHeld(registrationId, 7, 100_000 + registrationId % 100_000,
                "Jazz Night", PRICE, "CHF", heldAt)).orElseThrow();
    }

    private static PaymentNotification paid(Order order) {
        return new PaymentNotification(order.id(), "pay_" + UUID.randomUUID(), order.amountCents(), order.currency(),
                PaymentNotification.SUCCEEDED);
    }

    private void sendHeld(RegistrationHeld held) {
        var record = new ProducerRecord<String, String>(TicketingEvents.REGISTRATION_EVENTS,
                Long.toString(held.registrationId()), json.writeValueAsString(held));
        record.headers().add(TicketingEvents.TYPE_HEADER, "RegistrationHeld".getBytes(StandardCharsets.UTF_8));
        record.headers().add(TicketingEvents.MESSAGE_ID_HEADER,
                UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        kafka.send(record).join();
    }

    private Order reload(Order order) {
        return orders.findById(order.id()).orElseThrow();
    }

    /** The messages written for this order's purchase, oldest first. */
    private List<String> outboxTypes(Order order) {
        return jdbc.sql("SELECT type FROM outbox WHERE message_key = :key ORDER BY seq")
                .param("key", Long.toString(order.registrationId()))
                .query(String.class).list();
    }

    private int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }
}
