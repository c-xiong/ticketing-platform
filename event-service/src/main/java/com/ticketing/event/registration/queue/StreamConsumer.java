package com.ticketing.event.registration.queue;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * One consumer of a Redis stream, in a consumer group. The group gives each message to exactly
 * one of its consumers and remembers what was delivered but not yet acknowledged (the Pending
 * Entries List, PEL):
 *
 * <pre>
 *  XADD (Lua) ─▶ stream ─▶ XREADGROUP ... &gt;  ─▶ handle ─▶ XACK + XDEL   done
 *                                               │ throws
 *                                               ▼
 *                                   stays in the PEL (delivered, not acked)
 *                                               │ idle longer than claimIdle
 *                                               ▼
 *                    XPENDING (who, how long, how many deliveries) ─▶ XCLAIM ─▶ handle again
 *                                               │ deliveries &gt;= max, or invalid message
 *                                               ▼
 *                                  XADD dead stream + XACK + XDEL   (dead letter)
 * </pre>
 *
 * A consumer that crashes mid-message leaves it in the PEL; another consumer (or itself after a
 * restart) claims it once it has been idle long enough. So nothing is lost, but a message can
 * be handled twice: handlers must be idempotent (at-least-once delivery).
 *
 * Not a Spring bean on its own: {@link StreamConsumerRunner} creates one per instance and drives it.
 */
public class StreamConsumer {

    /** What to do with one message. */
    public interface Handler {

        /**
         * Throw to retry later. Throw {@link RegistrationMessage.InvalidMessageException} for a
         * message that can never succeed: it is dead-lettered at once.
         */
        void handle(Map<String, String> fields) throws Exception;

        /** The message is given up: undo its side effects (the seat it holds). */
        void onDead(Map<String, String> fields);

        /** Deliveries before giving up. A relay that must outlast an outage can return Integer.MAX_VALUE. */
        default int maxDeliveries(int configured) {
            return configured;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(StreamConsumer.class);
    private static final int BATCH = 50;

    private final StringRedisTemplate redis;
    private final QueueProperties props;
    private final String name;
    private final Handler handler;
    private final Counter dead;

    public StreamConsumer(StringRedisTemplate redis, QueueProperties props, String name, Handler handler,
                          MeterRegistry meters) {
        this.redis = redis;
        this.props = props;
        this.name = name;
        this.handler = handler;
        this.dead = Counter.builder("registrations.queue.dead").register(meters);
    }

    /** XGROUP CREATE stream group 0 MKSTREAM; "already exists" (BUSYGROUP) is fine. */
    public void ensureGroup() {
        try {
            redis.execute((RedisCallback<String>) connection -> connection.streamCommands().xGroupCreate(
                    props.stream().getBytes(), props.group(), ReadOffset.from("0"), true));
        } catch (RedisSystemException e) {
            String cause = NestedExceptionUtils.getMostSpecificCause(e).getMessage();   // Lettuce's error
            if (cause == null || !cause.contains("BUSYGROUP")) {
                throw e;
            }
        }
    }

    /** Read new messages ("&gt;" = never delivered to anyone in the group) and handle them. */
    public int pollOnce() {
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(props.group(), name),
                StreamReadOptions.empty().count(BATCH).block(props.block()),
                StreamOffset.create(props.stream(), ReadOffset.lastConsumed()));
        if (records == null) {
            return 0;
        }
        records.forEach(this::process);
        return records.size();
    }

    /**
     * Take over messages delivered to some consumer of the group but not acknowledged for at least
     * minIdle: their consumer crashed, or handling failed. Handle them again, or give them up.
     */
    public int claimStale(Duration minIdle) {
        int handled = 0;
        for (PendingMessage pending : redis.opsForStream().pending(props.stream(), props.group(), Range.unbounded(), BATCH)) {
            if (pending.getElapsedTimeSinceLastDelivery().compareTo(minIdle) < 0) {
                continue;
            }
            if (pending.getTotalDeliveryCount() >= handler.maxDeliveries(props.maxDeliveries())) {
                deadLetter(pending.getId(), "delivered " + pending.getTotalDeliveryCount() + " times");
                continue;
            }
            // XCLAIM: now ours, delivery count + 1. Returns nothing if another consumer was faster.
            List<MapRecord<String, Object, Object>> claimed =
                    redis.opsForStream().claim(props.stream(), props.group(), name, minIdle, pending.getId());
            claimed.forEach(this::process);
            handled += claimed.size();
        }
        return handled;
    }

    private void process(MapRecord<String, Object, Object> record) {
        Map<String, String> fields = asStrings(record.getValue());
        try {
            handler.handle(fields);
            done(record.getId());
        } catch (RegistrationMessage.InvalidMessageException e) {
            deadLetter(record.getId(), e.getMessage());
        } catch (Exception e) {
            // Not acknowledged: stays in the PEL and is claimed again after claimIdle.
            log.warn("Stream message {} failed, will retry: {}", record.getId(), e.toString());
        }
    }

    private void deadLetter(RecordId id, String reason) {
        List<MapRecord<String, Object, Object>> entry = redis.opsForStream().range(props.stream(), Range.just(id.getValue()));
        Map<String, String> fields = entry == null || entry.isEmpty() ? Map.of() : asStrings(entry.getFirst().getValue());
        Map<String, String> deadFields = new HashMap<>(fields);
        deadFields.put("originalId", id.getValue());
        deadFields.put("reason", reason);
        redis.opsForStream().add(props.deadStream(), deadFields);
        try {
            handler.onDead(fields);
        } catch (RuntimeException e) {
            log.warn("Undoing dead message {} failed: {}", id, e.toString());
        }
        done(id);
        dead.increment();
        log.warn("Stream message {} dead-lettered: {}", id, reason);
    }

    /** XACK takes it out of the PEL; XDEL frees the memory (the stream is a queue here, not a log). */
    private void done(RecordId id) {
        redis.opsForStream().acknowledge(props.stream(), props.group(), id);
        redis.opsForStream().delete(props.stream(), id);
    }

    private static Map<String, String> asStrings(Map<Object, Object> value) {
        Map<String, String> fields = new HashMap<>();
        value.forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
        return fields;
    }
}
