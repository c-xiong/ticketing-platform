package com.ticketing.ticket.order;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param paymentWindow   time to pay, counted from when the seat was taken (not from when this
 *                        service heard about it: a Kafka delay must not lengthen the hold)
 * @param expiryEnabled   run the expiry scan in this instance
 * @param expiryInterval  how often the scan runs; an unpaid seat goes back at most this late
 * @param expiryBatch     orders cancelled per transaction
 */
@ConfigurationProperties("app.orders")
public record OrderProperties(
        @DefaultValue("10m") Duration paymentWindow,
        @DefaultValue("true") boolean expiryEnabled,
        @DefaultValue("5s") Duration expiryInterval,
        @DefaultValue("100") int expiryBatch) {
}
