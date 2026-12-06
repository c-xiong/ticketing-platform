package com.ticketing.event.cache;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import com.ticketing.event.api.EventPage;
import com.ticketing.event.lock.RedisMutex;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * The homepage list (first page of upcoming events, no filters): the hottest key of all, since
 * every visitor requests it. It uses LOGICAL expiration instead of a Redis TTL:
 *
 * the value carries its own "fresh until" time and the key itself practically never disappears.
 * When it is past that time, exactly one request (the one that gets the mutex) rebuilds it in the
 * background, and every request, including that one, gets the old list immediately. Nobody ever
 * waits for the database, at the price of serving a list that may be up to one rebuild old.
 * Fine for a list; not fine for something like a seat count.
 */
@Component
public class HomepageCache implements DisposableBean {

    /** What is stored in Redis: the page plus its logical expiry time. */
    record Entry(Instant freshUntil, EventPage page) { }

    static final String KEY = "event:homepage";
    private static final String LOCK_KEY = "lock:" + KEY;
    private static final Duration PHYSICAL_TTL = Duration.ofDays(1);   // only so an abandoned key goes away
    private static final Logger log = LoggerFactory.getLogger(HomepageCache.class);

    private final StringRedisTemplate redis;
    private final RedisMutex mutex;
    private final JsonMapper json;
    private final CacheProperties props;
    private final Clock clock;
    private final ThreadPoolTaskExecutor rebuilder;
    private final Counter fresh;
    private final Counter stale;
    private final Counter cold;

    HomepageCache(StringRedisTemplate redis, RedisMutex mutex, JsonMapper json, CacheProperties props, Clock clock,
                  MeterRegistry meters) {
        this.redis = redis;
        this.mutex = mutex;
        this.json = json;
        this.props = props;
        this.clock = clock;
        // One background thread, small bounded queue: there is only one rebuild at a time anyway,
        // and an unbounded queue would hide a problem. Not a Spring bean on purpose: an Executor
        // bean would replace Spring Boot's default task executor.
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("homepage-rebuild-");
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(2);
        executor.initialize();
        this.rebuilder = executor;
        this.fresh = Counter.builder("cache.gets").tag("cache", "homepage").tag("result", "hit").register(meters);
        this.stale = Counter.builder("cache.stale").tag("cache", "homepage").register(meters);
        this.cold = Counter.builder("cache.gets").tag("cache", "homepage").tag("result", "miss").register(meters);
    }

    public EventPage get(Supplier<EventPage> loader) {
        if (!props.enabled()) {
            return loader.get();
        }
        String raw;
        try {
            raw = redis.opsForValue().get(KEY);
        } catch (DataAccessException e) {
            log.warn("Cache unavailable, reading the database: {}", e.getMessage());
            return loader.get();
        }
        if (raw == null) {
            // Cold start (first request ever, or Redis was flushed): load now and store it.
            cold.increment();
            EventPage page = loader.get();
            store(page);
            return page;
        }
        Entry entry = json.readValue(raw, Entry.class);
        fresh.increment();   // a hit either way: the caller is answered from the cache
        if (entry.freshUntil().isBefore(clock.instant())) {
            stale.increment();
            refreshInBackground(loader);
        }
        return entry.page();
    }

    /** At most one rebuild at a time across all instances: the mutex lives in Redis, not in this JVM. */
    private void refreshInBackground(Supplier<EventPage> loader) {
        String token;
        try {
            token = mutex.tryLock(LOCK_KEY, props.lockTtl());
        } catch (DataAccessException e) {
            return;   // can't coordinate now; the next request tries again
        }
        if (token == null) {
            return;   // someone else is already rebuilding
        }
        try {
            rebuilder.execute(() -> {
                try {
                    store(loader.get());
                } catch (RuntimeException e) {
                    log.warn("Homepage rebuild failed; the old list stays: {}", e.getMessage());
                } finally {
                    mutex.unlock(LOCK_KEY, token);
                }
            });
        } catch (RuntimeException e) {   // executor queue full: let the lock expire, try again later
            log.warn("Homepage rebuild not scheduled: {}", e.getMessage());
        }
    }

    @Override
    public void destroy() {
        rebuilder.shutdown();
    }

    private void store(EventPage page) {
        try {
            Entry entry = new Entry(clock.instant().plus(props.homepageTtl()), page);
            redis.opsForValue().set(KEY, json.writeValueAsString(entry), PHYSICAL_TTL);
        } catch (DataAccessException e) {
            log.warn("Could not store the homepage list: {}", e.getMessage());
        }
    }
}
