package com.ticketing.event.registration;

/**
 * Entry point of POST /api/events/{id}/registrations. One implementation is active, chosen by
 * app.registration.strategy:
 * <ul>
 *   <li>{@link DatabaseRegistrar} (conditional, pessimistic, optimistic): every request goes to
 *       PostgreSQL, which takes the seat. Synchronous.</li>
 *   <li>{@link com.ticketing.event.registration.redis.RedisRegistrar} (redis): a Lua script in Redis
 *       admits at most as many requests as there are seats; only those reach PostgreSQL. Synchronous.</li>
 *   <li>{@link com.ticketing.event.registration.queue.QueueingRegistrar} (redis-stream, kafka): the
 *       Lua script takes the seat and queues a message in the same step; the database row is
 *       written by a consumer. Asynchronous: the caller gets {@link RegistrationResult.Pending}.</li>
 * </ul>
 */
public interface Registrar {

    /** @throws com.ticketing.common.web.ConflictException SOLD_OUT, ALREADY_REGISTERED, REGISTRATION_NOT_OPEN */
    RegistrationResult register(long eventId, long userId);
}
