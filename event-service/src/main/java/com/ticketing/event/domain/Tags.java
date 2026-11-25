package com.ticketing.event.domain;

import java.util.List;
import java.util.Locale;

/** Tags are stored lowercase, trimmed and without duplicates, so "Music" and "music " match. */
public final class Tags {

    private Tags() {
    }

    public static String[] normalize(List<String> tags) {
        if (tags == null) {
            return new String[0];
        }
        return tags.stream()
                .map(t -> t.trim().toLowerCase(Locale.ROOT))
                .filter(t -> !t.isEmpty())
                .distinct()
                .toArray(String[]::new);
    }

    public static String normalize(String tag) {
        return tag == null ? null : tag.trim().toLowerCase(Locale.ROOT);
    }
}
