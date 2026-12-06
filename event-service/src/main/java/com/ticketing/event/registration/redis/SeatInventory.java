package com.ticketing.event.registration.redis;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * The seats of open events, held in Redis so that the many requests that can't get a seat are
 * turned away without touching PostgreSQL.
 *
 * Two keys per event:
 * <pre>
 *   seat:{42}:stock   "57"            seats left (string, decremented atomically)
 *   seat:{42}:users   {1001, 1007}    users holding a seat (set)
 * </pre>
 * The {42} part is a Redis Cluster "hash tag": only the part in braces is hashed, so both keys of
 * one event always live on the same node, which a Lua script touching both of them requires.
 *
 * PostgreSQL stays the source of truth; these keys are a gate in front of it. They are loaded when
 * an event is published, expire when it starts, and are repaired by the reconciliation job.
 */
@Component
public class SeatInventory {

    public enum Reservation { RESERVED, SOLD_OUT, ALREADY_REGISTERED, NOT_LOADED }

    /**
     * Check stock, check the user, decrement, remember the user: four steps that must happen as
     * one. Redis runs a script without interleaving any other command, so no other request can
     * see the stock between our check and our decrement.
     * Returns 0 reserved, 1 sold out, 2 already registered, -1 keys not loaded.
     */
    private static final RedisScript<Long> RESERVE = RedisScript.of("""
            local stock = redis.call('GET', KEYS[1])
            if not stock then
              return -1
            end
            if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
              return 2
            end
            if tonumber(stock) <= 0 then
              return 1
            end
            redis.call('DECR', KEYS[1])
            redis.call('SADD', KEYS[2], ARGV[1])
            return 0
            """, Long.class);

    /**
     * RESERVE plus a message in a stream, in the same script: the seat is never taken without the
     * message that will write it to the database, and no message exists for a seat not taken.
     * KEYS[3] = the stream, ARGV[2] = event id. Same return codes as RESERVE.
     * (In Redis Cluster the stream would need the event's hash tag too, i.e. one stream per event
     * or per group of events; with a single node one shared stream is simpler.)
     */
    private static final RedisScript<Long> RESERVE_AND_ENQUEUE = RedisScript.of("""
            local stock = redis.call('GET', KEYS[1])
            if not stock then
              return -1
            end
            if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
              return 2
            end
            if tonumber(stock) <= 0 then
              return 1
            end
            redis.call('DECR', KEYS[1])
            redis.call('SADD', KEYS[2], ARGV[1])
            redis.call('XADD', KEYS[3], '*', 'eventId', ARGV[2], 'userId', ARGV[1])
            return 0
            """, Long.class);

    /** Give a seat back. Idempotent: only a user who holds a seat can return one, and only once. */
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('SREM', KEYS[2], ARGV[1]) == 1 then
              if redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('INCR', KEYS[1])
              end
              return 1
            end
            return 0
            """, Long.class);

    /**
     * Replace both keys with the given state. ARGV[1] = force (1/0), ARGV[2] = stock,
     * ARGV[3] = ttl millis, ARGV[4..] = user ids. Without force, an existing stock key is kept.
     */
    private static final RedisScript<Long> LOAD = RedisScript.of("""
            if ARGV[1] == '0' and redis.call('EXISTS', KEYS[1]) == 1 then
              return 0
            end
            redis.call('DEL', KEYS[1], KEYS[2])
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            for i = 4, #ARGV do
              redis.call('SADD', KEYS[2], ARGV[i])
            end
            if #ARGV >= 4 then
              redis.call('PEXPIRE', KEYS[2], ARGV[3])
            end
            return 1
            """, Long.class);

    /** Capacity changed by the organizer: move the stock by the same amount, if the event is loaded. */
    private static final RedisScript<Long> ADJUST = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
              return redis.call('INCRBY', KEYS[1], ARGV[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    SeatInventory(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public static String stockKey(long eventId) {
        return "seat:{" + eventId + "}:stock";
    }

    public static String usersKey(long eventId) {
        return "seat:{" + eventId + "}:users";
    }

    public Reservation reserve(long eventId, long userId) {
        return toReservation(redis.execute(RESERVE, keys(eventId), Long.toString(userId)));
    }

    /** Reserve and, only if reserved, append {eventId, userId} to the stream, atomically. */
    public Reservation reserveAndEnqueue(long eventId, long userId, String stream) {
        return toReservation(redis.execute(RESERVE_AND_ENQUEUE,
                List.of(stockKey(eventId), usersKey(eventId), stream), Long.toString(userId), Long.toString(eventId)));
    }

    private static Reservation toReservation(Long code) {
        return switch (code == null ? -1 : code.intValue()) {
            case 0 -> Reservation.RESERVED;
            case 1 -> Reservation.SOLD_OUT;
            case 2 -> Reservation.ALREADY_REGISTERED;
            default -> Reservation.NOT_LOADED;
        };
    }

    /** @return true if this call gave the seat back, false if the user held none (already released). */
    public boolean release(long eventId, long userId) {
        Long released = redis.execute(RELEASE, keys(eventId), Long.toString(userId));
        return released != null && released == 1;
    }

    /**
     * @param force replace existing keys (repair); false = only if not loaded yet (first load)
     * @param ttl   until the event starts: after that the keys disappear and registration is closed
     */
    public void load(long eventId, int remaining, Collection<Long> userIds, Duration ttl, boolean force) {
        List<String> args = new ArrayList<>();
        args.add(force ? "1" : "0");
        args.add(Integer.toString(remaining));
        args.add(Long.toString(Math.max(ttl.toMillis(), 1)));
        userIds.forEach(id -> args.add(Long.toString(id)));
        redis.execute(LOAD, keys(eventId), args.toArray());
    }

    public void adjust(long eventId, int delta) {
        redis.execute(ADJUST, keys(eventId), Integer.toString(delta));
    }

    public void remove(long eventId) {
        redis.delete(keys(eventId));
    }

    /** Both keys disappear when the event starts (registration closes with them). */
    public void expireAt(long eventId, java.time.Instant startsAt) {
        keys(eventId).forEach(key -> redis.expireAt(key, startsAt));
    }

    /** Does the user hold a seat in Redis (registered, or queued to be written)? */
    public boolean holds(long eventId, long userId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(usersKey(eventId), Long.toString(userId)));
    }

    /** Drop the user's seat without returning stock: used when the database disagrees (sold out there). */
    public void forget(long eventId, long userId) {
        redis.opsForSet().remove(usersKey(eventId), Long.toString(userId));
    }

    /** Current Redis view of an event, or null if it isn't loaded. */
    public Snapshot snapshot(long eventId) {
        String stock = redis.opsForValue().get(stockKey(eventId));
        if (stock == null) {
            return null;
        }
        Set<String> members = redis.opsForSet().members(usersKey(eventId));
        Set<Long> users = members == null ? Set.of()
                : members.stream().map(Long::parseLong).collect(Collectors.toUnmodifiableSet());
        return new Snapshot(Integer.parseInt(stock), users);
    }

    /** Ids of every event whose seats are loaded (SCAN, not KEYS: it doesn't block Redis). */
    public List<Long> loadedEvents() {
        List<Long> ids = new ArrayList<>();
        try (var cursor = redis.scan(org.springframework.data.redis.core.ScanOptions.scanOptions()
                .match("seat:{*}:stock").count(500).build())) {
            cursor.forEachRemaining(key -> ids.add(Long.parseLong(key.substring(6, key.indexOf('}')))));
        }
        return ids;
    }

    public record Snapshot(int stock, Set<Long> users) { }

    private static List<String> keys(long eventId) {
        return List.of(stockKey(eventId), usersKey(eventId));
    }
}
