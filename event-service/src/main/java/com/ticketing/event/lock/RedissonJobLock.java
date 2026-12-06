package com.ticketing.event.lock;

import java.time.Duration;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

/**
 * Redisson's RLock: the default job lock.
 *
 * Compared with the hand-written lock it adds:
 * <ul>
 *   <li><b>Watchdog:</b> tryLock() without a lease time keeps the lock alive while this process is
 *       alive, renewing it every watchdog-timeout / 3. A long job can't lose its lock halfway; if
 *       the process dies, renewal stops and the lock expires after watchdog-timeout.</li>
 *   <li><b>Reentrancy:</b> the same thread can lock again (a hash of holder -> count, not a string).</li>
 *   <li>Waiting with pub/sub instead of polling, fair locks, multi-locks (not used here).</li>
 * </ul>
 */
@Component
public class RedissonJobLock implements JobLock {

    private final RedissonClient redisson;

    public RedissonJobLock(RedissonClient redisson) {
        this.redisson = redisson;
    }

    @Override
    public String name() {
        return "redisson";
    }

    @Override
    public boolean runExclusively(String lockName, Duration maxHold, Runnable task) {
        RLock lock = redisson.getLock("lock:job:" + lockName);
        if (!lock.tryLock()) {            // don't wait: if another instance runs the job, skip this round
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
