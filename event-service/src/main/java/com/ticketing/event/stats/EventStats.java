package com.ticketing.event.stats;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * View statistics in Redis, kept apart from the source of truth: losing them loses popularity
 * figures, never an event or a registration.
 *
 * <ul>
 *   <li><b>Trending</b>: one sorted set per hour, {@code events:hot:yyyyMMddHH}, member = event id,
 *       score = views in that hour. The ranking for the last N hours is the ZUNIONSTORE of the N
 *       buckets (scores add up), stored briefly so that requests in between reuse it. Hourly buckets
 *       make the window slide: an hour's views drop out when its bucket leaves the window, and the
 *       bucket itself expires shortly after.</li>
 *   <li><b>Unique visitors</b>: one HyperLogLog per event and day, {@code event:{id}:uv:yyyyMMdd}.
 *       At most 12 KB however many visitors, with about 0.81 % standard error; PFCOUNT over several
 *       days counts a visitor who came on two days once.</li>
 *   <li><b>Views</b>: a plain counter per event and day, {@code event:{id}:pv:yyyyMMdd}.</li>
 * </ul>
 *
 * Recording is one pipelined round trip. A Redis failure is counted and ignored: a read must not
 * fail because its view couldn't be counted.
 */
@Component
public class EventStats {

    private static final Logger log = LoggerFactory.getLogger(EventStats.class);
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyyMMddHH").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    static final String TRENDING_KEY = "events:hot:window";

    private final StringRedisTemplate redis;
    private final StatsProperties props;
    private final Clock clock;
    private final Counter errors;

    EventStats(StringRedisTemplate redis, StatsProperties props, Clock clock, MeterRegistry meters) {
        this.redis = redis;
        this.props = props;
        this.clock = clock;
        this.errors = Counter.builder("stats.errors").description("Redis failures while recording or reading view statistics")
                .register(meters);
    }

    public static String hourKey(Instant at) {
        return "events:hot:" + HOUR.format(at);
    }

    public static String visitorsKey(long eventId, Instant at) {
        return "event:" + eventId + ":uv:" + DAY.format(at);
    }

    public static String viewsKey(long eventId, Instant at) {
        return "event:" + eventId + ":pv:" + DAY.format(at);
    }

    /** @param visitor who looked: "u:&lt;user id&gt;" or "ip:&lt;address&gt;". */
    public void recordView(long eventId, String visitor) {
        if (!props.enabled()) {
            return;
        }
        Instant now = clock.instant();
        String hot = hourKey(now);
        String uv = visitorsKey(eventId, now);
        String pv = viewsKey(eventId, now);
        Duration hotTtl = props.trendingWindow().plusHours(1);
        Duration dayTtl = Duration.ofDays(props.visitorDays() + 1L);
        try {
            // Six commands, one round trip: the pipeline sends them all before reading any reply.
            redis.executePipelined(new SessionCallback<Object>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Object execute(RedisOperations<K, V> operations) {
                    RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                    ops.opsForZSet().incrementScore(hot, Long.toString(eventId), 1);
                    ops.expire(hot, hotTtl);
                    ops.opsForHyperLogLog().add(uv, visitor);
                    ops.expire(uv, dayTtl);
                    ops.opsForValue().increment(pv);
                    ops.expire(pv, dayTtl);
                    return null;   // executePipelined returns the replies; a callback must return null
                }
            });
        } catch (RuntimeException e) {   // whatever goes wrong here, the read itself still succeeds
            errors.increment();
            log.debug("Could not record a view of event {}: {}", eventId, e.getMessage());
        }
    }

    /** A ranked event id with its views in the window. */
    public record Ranked(long eventId, long views) { }

    /**
     * Most viewed event ids in the window, highest first; may include events that are no longer
     * public (the caller filters). Empty if Redis is unavailable.
     */
    public List<Ranked> trending(int limit) {
        try {
            if (!Boolean.TRUE.equals(redis.hasKey(TRENDING_KEY))) {
                merge();
            }
            Set<TypedTuple<String>> top = redis.opsForZSet().reverseRangeWithScores(TRENDING_KEY, 0, limit - 1);
            List<Ranked> ranked = new ArrayList<>();
            if (top != null) {
                for (TypedTuple<String> t : top) {
                    ranked.add(new Ranked(Long.parseLong(Objects.requireNonNull(t.getValue())),
                            Math.round(Objects.requireNonNullElse(t.getScore(), 0.0))));
                }
            }
            return ranked;
        } catch (DataAccessException e) {
            errors.increment();
            log.warn("Trending ranking unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    /** Recompute the ranking now (the next call to trending uses it). */
    void merge() {
        Instant now = clock.instant();
        List<String> buckets = new ArrayList<>();
        for (int h = 0; h < props.windowHours(); h++) {
            buckets.add(hourKey(now.minus(Duration.ofHours(h))));
        }
        // ZUNIONSTORE: sums the scores of each member across the buckets; missing keys count as empty.
        // Two requests may both recompute; each store is atomic, so readers see one complete result.
        redis.opsForZSet().unionAndStore(buckets.getFirst(), buckets.subList(1, buckets.size()), TRENDING_KEY);
        redis.expire(TRENDING_KEY, props.trendingTtl());
    }

    /** Views and unique visitors of one event: today, and over the last visitorDays days (UTC). */
    public record Counts(long viewsToday, long uniqueVisitorsToday, long views, long uniqueVisitors, int days) { }

    public Counts counts(long eventId) {
        Instant now = clock.instant();
        int days = props.visitorDays();
        List<String> uvKeys = new ArrayList<>();
        List<String> pvKeys = new ArrayList<>();
        for (int d = 0; d < days; d++) {
            Instant day = now.minus(Duration.ofDays(d));
            uvKeys.add(visitorsKey(eventId, day));
            pvKeys.add(viewsKey(eventId, day));
        }
        try {
            List<String> views = redis.opsForValue().multiGet(pvKeys);
            long viewsToday = parse(views == null ? null : views.getFirst());
            long viewsTotal = views == null ? 0 : views.stream().mapToLong(EventStats::parse).sum();
            long uvToday = redis.opsForHyperLogLog().size(uvKeys.getFirst());
            // PFCOUNT with several keys estimates the size of their union: a returning visitor counts once.
            long uvTotal = redis.opsForHyperLogLog().size(uvKeys.toArray(String[]::new));
            return new Counts(viewsToday, uvToday, viewsTotal, uvTotal, days);
        } catch (DataAccessException e) {
            errors.increment();
            throw new StatsUnavailableException(e);
        }
    }

    private static long parse(String value) {
        return value == null ? 0 : Long.parseLong(value);
    }

    /** Statistics can't be read right now (answered 503). */
    public static class StatsUnavailableException extends ResponseStatusException {
        StatsUnavailableException(Throwable cause) {
            super(HttpStatus.SERVICE_UNAVAILABLE, "Statistics are temporarily unavailable", cause);
        }
    }
}
