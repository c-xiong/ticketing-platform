package com.ticketing.event.jobs;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.event.lock.JobLock;
import com.ticketing.event.registration.queue.QueueProperties;
import com.ticketing.event.registration.redis.SeatInventory;
import com.ticketing.event.registration.redis.SeatInventory.Snapshot;
import com.ticketing.event.registration.redis.SeatInventoryLoader;
import com.ticketing.event.registration.redis.SeatInventoryLoader.Truth;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Compares the Redis seat gate with PostgreSQL (the truth) for every loaded event, and repairs
 * Redis when they disagree.
 *
 * A difference is not always an error: between "Lua reserved the seat" and "the database row
 * committed" a registration is in flight, and for that moment Redis is ahead. So a mismatch is
 * only repaired when it is seen in two consecutive runs; the first sighting marks the event as
 * suspect (a key in Redis, so it works whichever instance runs the job next).
 *
 * Only with the Redis-gated strategies. Runs on every instance; the job lock lets one of them do it.
 */
@Component
@ConditionalOnExpression("'${app.registration.strategy:conditional}' matches 'redis|redis-stream|kafka'")
public class SeatReconciliationJob {

    public record Report(int checked, int suspected, int repaired) { }

    static final String LOCK_NAME = "seat-reconciliation";
    private static final Duration SUSPECT_TTL = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(SeatReconciliationJob.class);

    private final SeatInventory inventory;
    private final SeatInventoryLoader loader;
    private final StringRedisTemplate redis;
    private final Map<String, JobLock> locks;
    private final String lockName;
    private final Counter repairs;
    private final QueueProperties queue;

    SeatReconciliationJob(SeatInventory inventory, SeatInventoryLoader loader, StringRedisTemplate redis,
                          List<JobLock> locks, @Value("${app.jobs.lock:redisson}") String lockName,
                          MeterRegistry meters, QueueProperties queue) {
        this.queue = queue;
        this.inventory = inventory;
        this.loader = loader;
        this.redis = redis;
        this.locks = locks.stream().collect(Collectors.toMap(JobLock::name, Function.identity()));
        this.lockName = lockName;
        this.repairs = Counter.builder("seats.reconciliation.repairs").register(meters);
    }

    @Scheduled(fixedDelayString = "${app.jobs.reconciliation-interval:30s}",
            initialDelayString = "${app.jobs.reconciliation-interval:30s}")
    public void run() {
        locks.get(lockName).runExclusively(LOCK_NAME, Duration.ofMinutes(5), this::reconcileAll);
    }

    public Report reconcileAll() {
        // Asynchronous strategies: while messages wait in the stream, Redis is legitimately ahead
        // of the database. Repairing then would undo seats that are about to be written, so only
        // look, don't repair. (With Kafka, messages already relayed but not yet consumed are not
        // visible here; a repair in that window is still safe, because the database decides.)
        Long queued = redis.opsForStream().size(queue.stream());
        boolean queueBusy = queued != null && queued > 0;
        int checked = 0;
        int suspected = 0;
        int repaired = 0;
        for (long eventId : inventory.loadedEvents()) {
            checked++;
            switch (reconcile(eventId, queueBusy)) {
                case CONSISTENT -> { }
                case SUSPECT -> suspected++;
                case REPAIRED -> repaired++;
            }
        }
        if (suspected + repaired > 0) {
            log.info("Seat reconciliation: {} events checked, {} suspect, {} repaired", checked, suspected, repaired);
        }
        return new Report(checked, suspected, repaired);
    }

    enum Outcome { CONSISTENT, SUSPECT, REPAIRED }

    Outcome reconcile(long eventId, boolean queueBusy) {
        String suspectKey = "reconcile:suspect:" + eventId;
        Snapshot inRedis = inventory.snapshot(eventId);
        Truth inDatabase = loader.truth(eventId);
        boolean same = inRedis != null && inDatabase != null
                && inRedis.stock() == inDatabase.remaining()
                && inRedis.users().equals(inDatabase.users());
        if (same) {
            redis.delete(suspectKey);
            return Outcome.CONSISTENT;
        }
        // First sighting: maybe a registration in flight. Remember it and look again next run.
        if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(suspectKey, "1", SUSPECT_TTL)) || queueBusy) {
            return Outcome.SUSPECT;
        }
        log.warn("Seat gate of event {} disagrees with the database twice in a row (redis: stock {} users {}; "
                + "database: remaining {} users {}); reloading it from the database", eventId,
                inRedis == null ? "-" : inRedis.stock(), inRedis == null ? "-" : inRedis.users().size(),
                inDatabase == null ? "-" : inDatabase.remaining(), inDatabase == null ? "-" : inDatabase.users().size());
        loader.reload(eventId);
        redis.delete(suspectKey);
        repairs.increment();
        return Outcome.REPAIRED;
    }
}
