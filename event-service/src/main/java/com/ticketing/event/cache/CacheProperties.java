package com.ticketing.event.cache;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings under app.cache.* (see application.yml for what each one is for). */
@ConfigurationProperties("app.cache")
public record CacheProperties(
        boolean enabled,
        Duration detailTtl,
        double ttlJitter,
        Duration nullTtl,
        Duration lockTtl,
        Duration lockWait,
        int lockMaxWaits,
        Duration homepageTtl) {
}
