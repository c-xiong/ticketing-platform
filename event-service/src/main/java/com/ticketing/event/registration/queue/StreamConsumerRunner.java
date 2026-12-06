package com.ticketing.event.registration.queue;

import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Runs a {@link StreamConsumer} on its own thread for as long as the application runs: read new
 * messages (blocking up to app.registration.queue.block), and every claimInterval take over
 * messages left unacknowledged by crashed consumers.
 */
public class StreamConsumerRunner implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(StreamConsumerRunner.class);

    private final StreamConsumer consumer;
    private final QueueProperties props;
    private volatile boolean running;
    private Thread thread;

    public StreamConsumerRunner(StreamConsumer consumer, QueueProperties props) {
        this.consumer = consumer;
        this.props = props;
    }

    @Override
    public void start() {
        consumer.ensureGroup();
        running = true;
        thread = Thread.ofPlatform().name("registration-stream-consumer").daemon().start(this::loop);
    }

    private void loop() {
        Instant nextClaim = Instant.now();
        while (running) {
            try {
                consumer.pollOnce();
                if (Instant.now().isAfter(nextClaim)) {
                    consumer.claimStale(props.claimIdle());
                    nextClaim = Instant.now().plus(props.claimInterval());
                }
            } catch (RuntimeException e) {
                if (!running) {
                    return;                               // connection closed during shutdown
                }
                log.warn("Stream consumer error, retrying in 1 s: {}", e.toString());
                sleep(Duration.ofSeconds(1));             // e.g. Redis unavailable
            }
        }
    }

    @Override
    public void stop() {
        running = false;
        if (thread != null) {
            try {
                thread.join(props.block().plusSeconds(1).toMillis());   // let the current read return
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stop before the Redis connection factory is closed (lower phases stop later). */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1000;
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
