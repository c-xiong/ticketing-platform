package com.ticketing.ticket.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Closes payment windows: a scan of the partial index on pending orders, every few seconds.
 *
 * No distributed lock: the UPDATE takes its rows with FOR UPDATE SKIP LOCKED, so instances that
 * run it at the same time cancel different orders, never the same one twice. An order is
 * cancelled at most one interval after its deadline.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "app.orders.expiry-enabled", havingValue = "true", matchIfMissing = true)
class OrderExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(OrderExpiryJob.class);

    private final OrderService orders;
    private final OrderProperties props;

    OrderExpiryJob(OrderService orders, OrderProperties props) {
        this.orders = orders;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${app.orders.expiry-interval:5s}", initialDelayString = "${app.orders.expiry-interval:5s}")
    void run() {
        try {
            // A full batch may mean more are due: one transaction per batch, until the backlog is gone.
            while (orders.expireDue() == props.expiryBatch()) {
                // next batch
            }
        } catch (Exception e) {
            log.warn("Order expiry scan failed, retrying next round: {}", e.toString());
        }
    }
}
