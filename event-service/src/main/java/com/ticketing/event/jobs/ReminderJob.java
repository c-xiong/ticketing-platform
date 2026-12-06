package com.ticketing.event.jobs;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.event.lock.JobLock;

/**
 * Runs the reminder job on a schedule. Every instance has this scheduler, so every instance fires
 * at about the same time; the job lock decides which one does the work.
 */
@Component
public class ReminderJob {

    static final String LOCK_NAME = "event-reminders";
    /** The hand-written lock's TTL: far above a normal run, so it only matters if an instance dies. */
    static final Duration MAX_HOLD = Duration.ofMinutes(5);

    private final ReminderService reminders;
    private final Map<String, JobLock> locks;
    private final String defaultLock;

    ReminderJob(ReminderService reminders, List<JobLock> locks, @Value("${app.jobs.lock:redisson}") String defaultLock) {
        this.reminders = reminders;
        this.locks = locks.stream().collect(Collectors.toMap(JobLock::name, Function.identity()));
        this.defaultLock = defaultLock;
        if (!this.locks.containsKey(defaultLock)) {
            throw new IllegalArgumentException("Unknown app.jobs.lock " + defaultLock + "; one of " + this.locks.keySet());
        }
    }

    /** Scheduled only when app.jobs.enabled=true (see JobsConfig); tests call runWith directly. */
    @Scheduled(fixedDelayString = "${app.jobs.reminder-interval:60s}", initialDelayString = "${app.jobs.reminder-interval:60s}")
    public void run() {
        runWith(defaultLock);
    }

    /** @return true if this instance ran the job, false if another instance held the lock */
    public boolean runWith(String lockName) {
        return locks.get(lockName).runExclusively(LOCK_NAME, MAX_HOLD, reminders::sendDue);
    }
}
