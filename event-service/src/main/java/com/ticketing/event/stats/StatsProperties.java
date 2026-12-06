package com.ticketing.event.stats;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under app.stats.*.
 *
 * @param enabled        record views at all (reads work the same either way)
 * @param trendingWindow how far back the trending ranking looks; counted in whole hours
 * @param trendingTtl    how long a computed ranking is reused before the hourly buckets are merged again
 * @param visitorDays    how many daily unique-visitor sketches are kept per event
 */
@ConfigurationProperties("app.stats")
public record StatsProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("24h") Duration trendingWindow,
        @DefaultValue("30s") Duration trendingTtl,
        @DefaultValue("7") int visitorDays) {

    public StatsProperties {
        if (trendingWindow.toHours() < 1) {
            throw new IllegalArgumentException("app.stats.trending-window must be at least one hour");
        }
        if (visitorDays < 1) {
            throw new IllegalArgumentException("app.stats.visitor-days must be at least 1");
        }
    }

    int windowHours() {
        return (int) trendingWindow.toHours();
    }
}
