package com.ticketing.event.api;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/** One page of a keyset-paginated listing. */
public record EventPage(
        List<EventResponse> items,
        @Schema(description = "Pass as ?cursor= to get the next page; null on the last page") String nextCursor) {
}
