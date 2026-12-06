package com.ticketing.common.messaging;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import tools.jackson.databind.json.JsonMapper;

/**
 * The transactional outbox: instead of publishing to Kafka, business code inserts the message into
 * the outbox table in its own transaction. The row commits if and only if the business change
 * commits, so there is no "saved but not published" or "published but rolled back". The
 * {@link OutboxRelay} publishes the rows afterwards.
 */
public class Outbox {

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final OutboxTracing tracing;

    public Outbox(JdbcClient jdbc, JsonMapper json, OutboxTracing tracing) {
        this.jdbc = jdbc;
        this.json = json;
        this.tracing = tracing;
    }

    /**
     * Must run inside the transaction of the change it announces; outside one it would be a plain
     * dual write again, so that is refused.
     *
     * @return the message id, sent as the "messageId" header (consumers deduplicate on it)
     */
    public UUID append(String topic, String key, Object event) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox.append must run in the transaction of the business change");
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO outbox (id, topic, message_key, type, payload, trace_parent)
                        VALUES (:id, :topic, :key, :type, CAST(:payload AS jsonb), :traceParent)
                        """)
                .param("id", id)
                .param("topic", topic)
                .param("key", key)
                .param("type", event.getClass().getSimpleName())
                .param("payload", json.writeValueAsString(event))
                .param("traceParent", tracing.currentTraceParent())   // so the publish joins this trace
                .update();
        return id;
    }
}
