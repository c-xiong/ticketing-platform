package com.ticketing.event.lock;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The hand-written Redis lock ({@link RedisMutex}) used as a job lock. Shared by all instances
 * because it lives in Redis.
 *
 * Its weak spot is the fixed TTL: if the task runs longer than maxHold, the key expires, another
 * instance takes the lock, and both run at once. The release still can't delete the other
 * instance's lock (the token check), but the overlap has already happened. Choose maxHold well
 * above the longest run, or use {@link RedissonJobLock}, which renews the lock while it runs.
 */
@Component
public class RedisJobLock implements JobLock {

    private static final Logger log = LoggerFactory.getLogger(RedisJobLock.class);

    private final RedisMutex mutex;

    public RedisJobLock(RedisMutex mutex) {
        this.mutex = mutex;
    }

    @Override
    public String name() {
        return "redis";
    }

    @Override
    public boolean runExclusively(String lockName, Duration maxHold, Runnable task) {
        String key = "lock:job:" + lockName;
        String token = mutex.tryLock(key, maxHold);
        if (token == null) {
            return false;   // another instance is running it
        }
        try {
            task.run();
            return true;
        } finally {
            if (!mutex.unlock(key, token)) {
                log.warn("Lock {} expired before the job finished (maxHold {}); another instance may have run it too",
                        key, maxHold);
            }
        }
    }
}
