package com.ticketing.event.search;

import java.time.Instant;

/**
 * Filters for the public listing. Null means "no filter", except {@code from}, which defaults
 * to now (upcoming events only).
 */
public record EventSearchCriteria(String city, String tag, Instant from, Instant to) {
}
