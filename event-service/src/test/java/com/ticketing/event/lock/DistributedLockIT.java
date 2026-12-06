package com.ticketing.event.lock;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.ticketing.event.TestcontainersConfiguration;

/**
 * The failure modes of a Redis lock, on a real Redis: what happens when the lock expires while
 * the work is still running, and how Redisson's watchdog and reentrancy behave.
 * The watchdog timeout is 1 s here (30 s in production) so the test is quick.
 */
@SpringBootTest(properties = {"app.jobs.enabled=false", "app.jobs.lock-watchdog-timeout=1s"})
@Import(TestcontainersConfiguration.class)
class DistributedLockIT {

    @Autowired RedisMutex mutex;
    @Autowired StringRedisTemplate redis;
    @Autowired RedissonClient redisson;
    @Autowired RedissonJobLock redissonJobLock;

    @Test
    void handWrittenLockExpiresWhileTheHolderStillWorksButCannotDeleteTheNextHoldersLock() throws Exception {
        String key = "lock:test:" + System.nanoTime();
        String first = mutex.tryLock(key, Duration.ofMillis(300));
        assertThat(first).isNotNull();
        assertThat(mutex.tryLock(key, Duration.ofSeconds(5))).isNull();      // held: nobody else gets it

        Thread.sleep(500);                                                   // the "work" outlives the TTL
        String second = mutex.tryLock(key, Duration.ofSeconds(5));
        assertThat(second).isNotNull();                                      // someone else got in: overlap

        assertThat(mutex.unlock(key, first)).isFalse();                      // the late release is refused...
        assertThat(redis.opsForValue().get(key)).isEqualTo(second);          // ...so the second lock survives
        assertThat(mutex.unlock(key, second)).isTrue();
    }

    @Test
    void redissonWatchdogKeepsALongJobLockedFarBeyondTheWatchdogTimeout() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<Boolean> longJob = CompletableFuture.supplyAsync(() ->
                redissonJobLock.runExclusively("long-job", Duration.ZERO, () -> {
                    started.countDown();
                    sleep(3_500);                                            // 3.5 x the 1 s watchdog timeout
                }));
        started.await(5, TimeUnit.SECONDS);

        for (int i = 0; i < 3; i++) {                                        // at ~0 s, ~1.2 s, ~2.4 s
            assertThat(redissonJobLock.runExclusively("long-job", Duration.ZERO, () -> { })).isFalse();
            sleep(1_200);
        }
        assertThat(longJob.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(redissonJobLock.runExclusively("long-job", Duration.ZERO, () -> { })).isTrue();   // released
    }

    @Test
    void redissonLockIsReentrantForTheSameThread() {
        RLock lock = redisson.getLock("lock:test:reentrant:" + System.nanoTime());
        lock.lock();
        try {
            assertThat(lock.tryLock()).isTrue();          // same thread again: allowed, count goes to 2
            assertThat(lock.getHoldCount()).isEqualTo(2);
            lock.unlock();
            assertThat(lock.isLocked()).isTrue();          // still held once
        } finally {
            lock.unlock();
        }
        assertThat(lock.isLocked()).isFalse();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
