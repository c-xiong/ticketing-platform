package com.ticketing.event.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.ticketing.event.cache.EventDetailCache.Lookup;
import com.ticketing.event.lock.RedisMutex;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/** Unit tests without Redis: TTL jitter and the fallback when Redis is down. */
class EventDetailCacheTest {

    static final CacheProperties PROPS = new CacheProperties(true, Duration.ofMinutes(30), 0.2,
            Duration.ofMinutes(2), Duration.ofSeconds(3), Duration.ofMillis(50), 20, Duration.ofSeconds(60));

    @Test
    void jitterSpreadsTtlsBetweenBaseAndBasePlus20Percent() {
        Random random = new Random(42);
        Duration base = Duration.ofMinutes(30);
        long distinct = java.util.stream.IntStream.range(0, 1000)
                .mapToObj(i -> EventDetailCache.withJitter(base, 0.2, random))
                .peek(ttl -> assertThat(ttl).isBetween(base, base.multipliedBy(12).dividedBy(10)))
                .distinct().count();
        assertThat(distinct).isGreaterThan(900);   // keys written together expire at different moments
    }

    @Test
    @SuppressWarnings("unchecked")
    void whenRedisIsDownReadsGoToTheDatabase() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenThrow(new RedisConnectionFailureException("connection refused"));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        EventDetailCache cache = new EventDetailCache(redis, new RedisMutex(redis), JsonMapper.builder().build(),
                PROPS, meters);
        AtomicInteger loads = new AtomicInteger();

        Lookup result = cache.get(1, () -> {
            loads.incrementAndGet();
            return new Lookup.Missing();
        });

        assertThat(result).isInstanceOf(Lookup.Missing.class);
        assertThat(loads.get()).isEqualTo(1);                                    // loader ran once, not twice
        assertThat(meters.get("cache.errors").counter().count()).isEqualTo(1);
    }
}
