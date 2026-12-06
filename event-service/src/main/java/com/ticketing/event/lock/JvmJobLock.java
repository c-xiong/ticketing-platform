package com.ticketing.event.lock;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * synchronized on one monitor object per lock name. Correct inside one JVM: two threads of the same
 * instance never run the task at the same time.
 *
 * Wrong as soon as there are two instances: each JVM has its own monitor objects, so each instance
 * happily runs the task at the same time as the other. ReminderJobAcrossInstancesIT shows this.
 */
@Component
public class JvmJobLock implements JobLock {

    private final Map<String, Object> monitors = new ConcurrentHashMap<>();

    @Override
    public String name() {
        return "jvm";
    }

    @Override
    public boolean runExclusively(String lockName, Duration maxHold, Runnable task) {
        Object monitor = monitors.computeIfAbsent(lockName, k -> new Object());
        synchronized (monitor) {
            task.run();
        }
        return true;
    }
}
