package com.ticketing.event.stats;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.event.api.EventResponse;
import com.ticketing.event.domain.Event;
import com.ticketing.event.domain.EventRepository;
import com.ticketing.event.domain.EventService;
import com.ticketing.event.domain.EventStatus;

/** Joins the Redis statistics with the events they are about. */
@Service
public class StatsService {

    /** Ranked ids may belong to events cancelled since; read a few extra so the page is still full. */
    private static final int SPARE = 20;

    private final EventStats stats;
    private final EventRepository events;
    private final EventService eventService;

    StatsService(EventStats stats, EventRepository events, EventService eventService) {
        this.stats = stats;
        this.events = events;
        this.eventService = eventService;
    }

    public record TrendingEvent(EventResponse event, long views) { }

    public record EventStatsResponse(long eventId, long viewsToday, long uniqueVisitorsToday,
                                     long views, long uniqueVisitors, int days) { }

    /** Most viewed published events of the window, in ranking order. One query for all of them. */
    @Transactional(readOnly = true)
    public List<TrendingEvent> trending(int size) {
        List<EventStats.Ranked> ranked = stats.trending(size + SPARE);
        if (ranked.isEmpty()) {
            return List.of();
        }
        Map<Long, Event> byId = events.findAllById(ranked.stream().map(EventStats.Ranked::eventId).toList())
                .stream().collect(Collectors.toMap(Event::getId, Function.identity()));
        return ranked.stream()
                .filter(r -> byId.containsKey(r.eventId()) && byId.get(r.eventId()).getStatus() == EventStatus.PUBLISHED)
                .limit(size)
                .map(r -> new TrendingEvent(EventResponse.from(byId.get(r.eventId())), r.views()))
                .toList();
    }

    /** Only the organizer who owns the event sees its figures. */
    public EventStatsResponse forOwner(long eventId, long userId) {
        Event event = eventService.getVisible(eventId, userId);   // 404 for unknown ids and others' drafts
        if (!event.isOwnedBy(userId)) {
            throw new AccessDeniedException("Only the organizer who created this event can see its statistics");
        }
        EventStats.Counts c = stats.counts(eventId);
        return new EventStatsResponse(eventId, c.viewsToday(), c.uniqueVisitorsToday(), c.views(), c.uniqueVisitors(), c.days());
    }
}
