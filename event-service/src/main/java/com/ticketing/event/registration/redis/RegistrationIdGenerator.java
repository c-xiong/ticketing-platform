package com.ticketing.event.registration.redis;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Globally unique, roughly time-ordered 64-bit ids, shared by every instance:
 *
 * <pre>
 *  0 | 31 bits: seconds since 2026-01-01 UTC | 32 bits: sequence within the day (Redis INCR)
 * </pre>
 *
 * The sequence comes from one Redis counter per day ({@code id:registration:20261206}), which
 * INCR increments atomically for all instances. Seconds in the high bits make ids increase over
 * time (good for B-tree inserts) and the daily key keeps each counter small; 2^32 ids per day.
 * 31 bits of seconds last about 68 years.
 *
 * Alternatives: database sequences (another round trip to the database, which this path avoids),
 * UUIDs (128 bits, random order), Snowflake (no Redis call, but every instance needs a unique
 * worker id and a sane clock).
 */
@Component
public class RegistrationIdGenerator {

    static final long EPOCH_SECOND = Instant.parse("2026-01-01T00:00:00Z").getEpochSecond();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final StringRedisTemplate redis;
    private final Clock clock;

    RegistrationIdGenerator(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public long next() {
        Instant now = clock.instant();
        long seconds = now.getEpochSecond() - EPOCH_SECOND;
        String key = "id:registration:" + DAY.format(now);
        Long sequence = redis.opsForValue().increment(key);
        if (sequence != null && sequence == 1) {
            redis.expire(key, Duration.ofDays(2));   // yesterday's counter is never needed again
        }
        return seconds << 32 | sequence;
    }

    /** For logs and debugging: when was this id generated? */
    public static Instant timestampOf(long id) {
        return Instant.ofEpochSecond(EPOCH_SECOND + (id >>> 32));
    }
}
