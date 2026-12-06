package com.ticketing.common.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.common.events.TicketingEvents;

/**
 * Publishes outbox rows to Kafka and marks them published.
 *
 * Each round, in one transaction: lock up to batchSize unpublished rows (FOR UPDATE SKIP LOCKED,
 * so several instances can run the relay without sending the same row twice at the same time),
 * send them, wait for the broker's acknowledgements, and mark the rows that were confirmed.
 * Rows are marked only up to the first failure, so a later message of the same key is never
 * marked while an earlier one is still pending.
 *
 * Delivery is at-least-once: a crash after sending and before the commit sends those rows again,
 * which is why every message carries a messageId and every consumer is idempotent. While Kafka is
 * down nothing is marked; the rows wait in the table and go out when it is back.
 */
public class OutboxRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final OutboxProperties props;
    private final OutboxTracing tracing;
    private ScheduledExecutorService executor;
    private volatile boolean running;
    private Instant lastCleanup = Instant.EPOCH;

    public OutboxRelay(JdbcClient jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka,
                       OutboxProperties props, OutboxTracing tracing) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.kafka = kafka;
        this.props = props;
        this.tracing = tracing;
    }

    private record Row(UUID id, String topic, String key, String type, String payload, String traceParent) { }

    /** One round. @return how many rows were published */
    public int relayOnce() {
        Integer published = tx.execute(status -> {
            List<Row> rows = jdbc.sql("""
                            SELECT id, topic, message_key, type, payload::text AS payload, trace_parent
                              FROM outbox
                             WHERE published_at IS NULL
                             ORDER BY seq
                             LIMIT :limit
                               FOR UPDATE SKIP LOCKED
                            """)
                    .param("limit", props.batchSize())
                    .query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("topic"),
                            rs.getString("message_key"), rs.getString("type"), rs.getString("payload"),
                            rs.getString("trace_parent")))
                    .list();
            if (rows.isEmpty()) {
                return 0;
            }
            // Send the whole batch first (the producer pipelines it), then collect the acknowledgements in order.
            List<CompletableFuture<?>> sends = new ArrayList<>();
            for (Row row : rows) {
                // Within the trace of the request that wrote the row; Kafka's instrumentation then
                // puts that context into the record's headers for the consumers.
                sends.add(tracing.inTrace(row.traceParent(), "outbox publish " + row.type(), () -> send(row)));
            }
            List<UUID> confirmed = new ArrayList<>();
            long deadline = System.nanoTime() + props.sendTimeout().toNanos();
            for (int i = 0; i < rows.size(); i++) {
                try {
                    sends.get(i).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    confirmed.add(rows.get(i).id());
                } catch (Exception e) {
                    log.warn("Outbox: publishing {} {} failed, will retry: {}", rows.get(i).type(),
                            rows.get(i).id(), e.toString());
                    break;
                }
            }
            if (!confirmed.isEmpty()) {
                jdbc.sql("UPDATE outbox SET published_at = now() WHERE id IN (:ids)")
                        .param("ids", confirmed)
                        .update();
            }
            return confirmed.size();
        });
        return published == null ? 0 : published;
    }

    private CompletableFuture<?> send(Row row) {
        var record = new ProducerRecord<String, String>(row.topic(), row.key(), row.payload());
        record.headers().add(TicketingEvents.TYPE_HEADER, row.type().getBytes(StandardCharsets.UTF_8));
        record.headers().add(TicketingEvents.MESSAGE_ID_HEADER, row.id().toString().getBytes(StandardCharsets.UTF_8));
        try {
            return kafka.send(record);
        } catch (Exception e) {
            // send() itself throws when the producer can't get metadata within max.block.ms (broker down).
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Drops published rows older than the retention period. */
    public int cleanUp() {
        return jdbc.sql("DELETE FROM outbox WHERE published_at < :before")
                .param("before", java.sql.Timestamp.from(Instant.now().minus(props.retention())))
                .update();
    }

    private void tick() {
        try {
            // A full batch means there may be more: keep going until the backlog is drained.
            while (running && relayOnce() == props.batchSize()) {
                // next round immediately
            }
            if (Instant.now().isAfter(lastCleanup.plusSeconds(3600))) {
                lastCleanup = Instant.now();
                cleanUp();
            }
        } catch (Exception e) {
            log.warn("Outbox relay round failed: {}", e.toString());
        }
    }

    @Override
    public void start() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform()
                .name("outbox-relay").daemon().unstarted(r));
        running = true;
        long period = props.pollInterval().toMillis();
        executor.scheduleWithFixedDelay(this::tick, period, period, TimeUnit.MILLISECONDS);
    }

    @Override
    public void stop() {
        running = false;
        executor.shutdown();
        try {
            executor.awaitTermination(props.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Late start, early stop: the database and Kafka clients are up the whole time it runs. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1000;
    }
}
