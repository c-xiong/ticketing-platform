package com.ticketing.event.lock;

import java.time.Duration;

/**
 * "Run this task unless someone else is already running it." Used by scheduled jobs, which fire on
 * every instance of the service, so that the work is done by only one of them at a time.
 *
 * Three implementations, all Spring beans, named by {@link #name()}:
 * <ul>
 *   <li>{@code jvm}: synchronized. Works inside one JVM only; kept to show why that's not enough.</li>
 *   <li>{@code redis}: hand-written SET NX PX + compare-and-delete Lua script.</li>
 *   <li>{@code redisson}: Redisson's RLock, reentrant, renewed by a watchdog while the holder is alive.</li>
 * </ul>
 */
public interface JobLock {

    String name();

    /**
     * @param maxHold how long the lock may be held if the holder dies without releasing it
     *                (ignored by implementations that renew the lock while the holder is alive)
     * @return true if the task ran, false if the lock was held by someone else
     */
    boolean runExclusively(String lockName, Duration maxHold, Runnable task);
}
