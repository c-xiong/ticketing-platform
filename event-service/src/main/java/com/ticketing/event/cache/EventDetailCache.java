package com.ticketing.event.cache;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.ticketing.event.api.EventResponse;
import com.ticketing.event.lock.RedisMutex;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cache-aside for GET /api/events/{id}: read the cache; on a miss read the database and put the
 * result in the cache. Writers update the database and then delete the key (see {@link #evictAfterCommit}).
 *
 * The three classic failure modes are handled here:
 * <ul>
 *   <li>Penetration (ids that don't exist, so every request misses and hits the database):
 *       "not found" is cached too, as an empty string with a short TTL.</li>
 *   <li>Breakdown (a hot key expires and hundreds of requests reload it at once): only the holder
 *       of a Redis mutex reloads; the others wait briefly and read the fresh value.</li>
 *   <li>Avalanche (many keys expire at the same moment): every TTL gets random jitter.</li>
 * </ul>
 * If Redis is down or slow, reads go to the database: the cache makes reads faster, it is never
 * needed for them to work.
 */
@Component
public class EventDetailCache {

    /** What the cache knows about an id. Drafts are cached as "draft of owner X", without content. */
    public sealed interface Lookup {
        record Found(EventResponse event) implements Lookup { }
        record Draft(long ownerId) implements Lookup { }
        record Missing() implements Lookup { }
    }

    private static final Logger log = LoggerFactory.getLogger(EventDetailCache.class);
    private static final String MISSING = "";            // cached "no such event" (penetration)
    private static final String DRAFT_PREFIX = "draft:";  // cached "draft of owner X"

    private final StringRedisTemplate redis;
    private final RedisMutex mutex;
    private final JsonMapper json;
    private final CacheProperties props;
    private final Counter hits;
    private final Counter misses;
    private final Counter errors;

    EventDetailCache(StringRedisTemplate redis, RedisMutex mutex, JsonMapper json, CacheProperties props,
                     MeterRegistry meters) {
        this.redis = redis;
        this.mutex = mutex;
        this.json = json;
        this.props = props;
        // Same names as Spring's own cache metrics: hit rate = hit / (hit + miss).
        this.hits = Counter.builder("cache.gets").tag("cache", "event-detail").tag("result", "hit").register(meters);
        this.misses = Counter.builder("cache.gets").tag("cache", "event-detail").tag("result", "miss").register(meters);
        this.errors = Counter.builder("cache.errors").tag("cache", "event-detail").register(meters);
    }

    public static String key(long id) {
        return "event:detail:" + id;
    }

    /** @param loader reads the database; called at most once per call, and only on a miss. */
    public Lookup get(long id, Supplier<Lookup> loader) {
        if (!props.enabled()) {
            return loader.get();
        }
        String key = key(id);
        String lockKey = "lock:" + key;
        try {
            for (int waits = 0; ; waits++) {
                String cached = redisGet(key);
                if (cached != null) {
                    hits.increment();
                    return decode(cached);
                }
                String token = redisTryLock(lockKey);
                if (token != null) {
                    try {
                        // Double check: the previous holder may have filled the cache just before we got the lock.
                        String again = redisGet(key);
                        if (again != null) {
                            hits.increment();
                            return decode(again);
                        }
                        misses.increment();
                        Lookup loaded = loader.get();   // database errors propagate to the caller as usual
                        put(key, loaded);
                        return loaded;
                    } finally {
                        unlockQuietly(lockKey, token);
                    }
                }
                if (waits >= props.lockMaxWaits()) {
                    // Waited long enough (the holder may be slow or dead): read the database ourselves.
                    misses.increment();
                    return loader.get();
                }
                Thread.sleep(props.lockWait());
            }
        } catch (CacheUnavailable e) {
            errors.increment();
            log.warn("Cache unavailable, reading the database: {}", e.getCause().getMessage());
            return loader.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return loader.get();
        }
    }

    /**
     * Delete the key, but only after the surrounding transaction has committed. Deleting earlier
     * would let a concurrent reader load the OLD row (not yet committed over) and cache it again.
     */
    public void evictAfterCommit(long id) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(id);
                }
            });
        } else {
            evict(id);
        }
    }

    public void evict(long id) {
        try {
            redis.delete(key(id));
        } catch (DataAccessException e) {
            // The entry stays until its TTL runs out: stale for at most detail-ttl. Logged, not fatal.
            errors.increment();
            log.warn("Could not evict {} from the cache: {}", key(id), e.getMessage());
        }
    }

    /** TTL plus a random 0..jitter fraction of it, so keys written together don't all expire together. */
    static Duration withJitter(Duration base, double jitter, RandomGenerator random) {
        long extra = (long) (base.toMillis() * jitter * random.nextDouble());
        return base.plusMillis(extra);
    }

    // ---------- internals ----------

    private void put(String key, Lookup value) {
        try {
            switch (value) {
                case Lookup.Found f -> redis.opsForValue().set(key, json.writeValueAsString(f.event()),
                        withJitter(props.detailTtl(), props.ttlJitter(), ThreadLocalRandom.current()));
                case Lookup.Draft d -> redis.opsForValue().set(key, DRAFT_PREFIX + d.ownerId(), props.nullTtl());
                case Lookup.Missing m -> redis.opsForValue().set(key, MISSING, props.nullTtl());
            }
        } catch (DataAccessException e) {
            errors.increment();
            log.warn("Could not write {} to the cache: {}", key, e.getMessage());
        }
    }

    private Lookup decode(String cached) {
        if (cached.equals(MISSING)) {
            return new Lookup.Missing();
        }
        if (cached.startsWith(DRAFT_PREFIX)) {
            return new Lookup.Draft(Long.parseLong(cached.substring(DRAFT_PREFIX.length())));
        }
        return new Lookup.Found(json.readValue(cached, EventResponse.class));
    }

    /** Marks a Redis failure, so it is not confused with a database failure inside the loader. */
    private static final class CacheUnavailable extends RuntimeException {
        CacheUnavailable(DataAccessException cause) {
            super(cause);
        }
    }

    private String redisGet(String key) {
        try {
            return redis.opsForValue().get(key);
        } catch (DataAccessException e) {
            throw new CacheUnavailable(e);
        }
    }

    private String redisTryLock(String lockKey) {
        try {
            return mutex.tryLock(lockKey, props.lockTtl());
        } catch (DataAccessException e) {
            throw new CacheUnavailable(e);
        }
    }

    private void unlockQuietly(String lockKey, String token) {
        try {
            mutex.unlock(lockKey, token);
        } catch (DataAccessException e) {
            log.warn("Could not release {}; it expires by itself: {}", lockKey, e.getMessage());
        }
    }
}
