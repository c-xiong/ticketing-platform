package com.ticketing.event.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.ticketing.event.TestcontainersConfiguration;
import com.ticketing.event.lock.JobLock;
import com.ticketing.event.lock.JvmJobLock;
import com.ticketing.event.lock.RedisJobLock;
import com.ticketing.event.lock.RedisMutex;
import com.ticketing.event.lock.RedissonJobLock;

/**
 * Two instances of the service run the reminder job at the same moment.
 *
 * An "instance" here is what differs between two JVMs: its own lock object (its own monitors, its
 * own Redisson client) and its own ReminderService. The database and Redis are shared, as they
 * are between real instances. Sending a reminder takes 100 ms, like a call to an email provider.
 */
@SpringBootTest(properties = "app.jobs.enabled=false")
@Import(TestcontainersConfiguration.class)
class ReminderJobAcrossInstancesIT {

    @Autowired JdbcClient jdbc;
    @Autowired Clock clock;
    @Autowired StringRedisTemplate redis;
    @Autowired DataRedisConnectionDetails redisDetails;

    final List<RedissonClient> clients = new ArrayList<>();

    @AfterEach
    void closeClients() {
        clients.forEach(RedissonClient::shutdown);
    }

    @Test
    void synchronizedDoesNotStopTheSecondInstanceSoRemindersAreSentTwice() throws Exception {
        List<Long> events = dueEvents(3);

        runOnBothInstancesAtOnce(new JvmJobLock(), new JvmJobLock());   // one JvmJobLock per JVM

        assertThat(remindersSent(events)).isGreaterThan(3);   // duplicates: both instances sent
    }

    @Test
    void handWrittenRedisLockLetsOnlyOneInstanceSend() throws Exception {
        List<Long> events = dueEvents(3);

        runOnBothInstancesAtOnce(new RedisJobLock(new RedisMutex(redis)), new RedisJobLock(new RedisMutex(redis)));

        assertThat(remindersSent(events)).isEqualTo(3);       // exactly one reminder per event
    }

    @Test
    void redissonLockLetsOnlyOneInstanceSend() throws Exception {
        List<Long> events = dueEvents(3);

        runOnBothInstancesAtOnce(new RedissonJobLock(newRedissonClient()), new RedissonJobLock(newRedissonClient()));

        assertThat(remindersSent(events)).isEqualTo(3);
    }

    // ---------- helpers ----------

    private void runOnBothInstancesAtOnce(JobLock lockOfA, JobLock lockOfB) throws Exception {
        ReminderJob a = new ReminderJob(reminderService("A"), List.of(lockOfA), lockOfA.name());
        ReminderJob b = new ReminderJob(reminderService("B"), List.of(lockOfB), lockOfB.name());
        CyclicBarrier bothReady = new CyclicBarrier(2);   // the schedulers of both instances fire together
        CompletableFuture<Void> runA = CompletableFuture.runAsync(() -> { await(bothReady); a.run(); });
        CompletableFuture<Void> runB = CompletableFuture.runAsync(() -> { await(bothReady); b.run(); });
        CompletableFuture.allOf(runA, runB).get(30, TimeUnit.SECONDS);
    }

    private ReminderService reminderService(String instanceId) {
        return new ReminderService(jdbc, clock, instanceId, Duration.ofMillis(100));
    }

    private RedissonClient newRedissonClient() {
        Config config = new Config();
        config.useSingleServer().setAddress(
                "redis://" + redisDetails.getStandalone().getHost() + ":" + redisDetails.getStandalone().getPort());
        RedissonClient client = Redisson.create(config);
        clients.add(client);
        return client;
    }

    /** Published events starting in a few hours: due for a reminder. */
    private List<Long> dueEvents(int count) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(jdbc.sql("""
                            INSERT INTO events (owner_id, title, city, starts_at, capacity, status)
                            VALUES (1, 'Reminder test', 'Lausanne', now() + interval '3 hours', 10, 'PUBLISHED')
                            RETURNING id
                            """)
                    .query(Long.class).single());
        }
        return ids;
    }

    private int remindersSent(List<Long> events) {
        return jdbc.sql("SELECT count(*) FROM event_reminders WHERE event_id IN (:ids)")
                .param("ids", events)
                .query(Integer.class).single();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
