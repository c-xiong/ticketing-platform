package com.ticketing.event.lock;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * A minimal hand-written lock in Redis. Used so that only one request rebuilds an expired cache
 * entry, and (as one of the job locks) so that only one instance runs a scheduled job.
 *
 * Not reentrant, and no automatic renewal: if the work takes longer than the TTL, the lock is
 * gone while the work is still running. {@link RedissonJobLock} handles that with a watchdog.
 *
 * Acquire: SET key token NX PX ttl. NX = only if the key does not exist, so exactly one caller
 * wins; PX = the key expires by itself, so a crashed holder cannot block everyone forever.
 *
 * Release: delete the key only if it still holds OUR token. A plain DEL could delete a lock that
 * has already expired and been taken by someone else. The compare and the delete must be one
 * atomic step, which is why they run as one Lua script inside Redis.
 */
@Component
public class RedisMutex {

    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public RedisMutex(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** @return a token to pass to {@link #unlock}, or null if someone else holds the lock. */
    public String tryLock(String key, Duration ttl) {
        String token = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(key, token, ttl);
        return Boolean.TRUE.equals(acquired) ? token : null;
    }

    /** @return false if the lock had already expired (and may now belong to someone else). */
    public boolean unlock(String key, String token) {
        Long deleted = redis.execute(RELEASE, List.of(key), token);
        return deleted != null && deleted == 1;
    }
}
