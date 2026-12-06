package com.ticketing.common.messaging;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param enabled       the service has an outbox table and writes to it
 * @param relayEnabled  this instance runs the relay (tests switch it off to look at the table)
 * @param pollInterval  how often the relay looks for unpublished rows
 * @param batchSize     rows per transaction
 * @param sendTimeout   how long to wait for Kafka to confirm one batch
 * @param retention     published rows are deleted after this long (kept meanwhile for debugging)
 */
@ConfigurationProperties("app.outbox")
public record OutboxProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("true") boolean relayEnabled,
        @DefaultValue("500ms") Duration pollInterval,
        @DefaultValue("100") int batchSize,
        @DefaultValue("10s") Duration sendTimeout,
        @DefaultValue("7d") Duration retention) {
}
