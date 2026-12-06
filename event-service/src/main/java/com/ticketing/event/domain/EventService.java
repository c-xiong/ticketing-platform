package com.ticketing.event.domain;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.common.web.ConflictException;
import com.ticketing.common.web.ResourceNotFoundException;
import com.ticketing.event.api.EventPage;
import com.ticketing.event.api.EventRequests.CreateEventRequest;
import com.ticketing.event.api.EventRequests.UpdateEventRequest;
import com.ticketing.event.api.EventResponse;
import com.ticketing.event.cache.EventDetailCache;
import com.ticketing.event.cache.EventDetailCache.Lookup;
import com.ticketing.event.cache.HomepageCache;
import com.ticketing.event.registration.SeatRepository;
import com.ticketing.event.registration.redis.SeatInventoryLoader;
import com.ticketing.event.search.Cursor;
import com.ticketing.event.search.EventSearchCriteria;
import com.ticketing.event.search.EventSearchRepository;

/**
 * Use cases for events. Authorization by role happens in SecurityConfig; this class adds the
 * per-resource checks (is this YOUR event?) and optimistic-lock handling.
 *
 * Caching: the public reads (one event, the homepage list) go through Redis. Every write deletes
 * the cached event after its transaction commits. Writes and registration never read from the
 * cache: decisions are made on the database row.
 */
@Service
public class EventService {

    /** Page size of the homepage list (GET /api/events without any parameter). */
    public static final int HOMEPAGE_SIZE = 20;

    private final EventRepository events;
    private final EventSearchRepository search;
    private final SeatRepository seats;
    private final EventDetailCache detailCache;
    private final HomepageCache homepageCache;
    private final SeatInventoryLoader seatGate;
    private final Clock clock;

    EventService(EventRepository events, EventSearchRepository search, SeatRepository seats,
                 EventDetailCache detailCache, HomepageCache homepageCache, SeatInventoryLoader seatGate,
                 Clock clock) {
        this.events = events;
        this.search = search;
        this.seats = seats;
        this.detailCache = detailCache;
        this.homepageCache = homepageCache;
        this.seatGate = seatGate;
        this.clock = clock;
    }

    // ---------- reads ----------

    public EventPage searchPublished(String city, String tag, Instant from, Instant to, String cursor, int size) {
        boolean homepage = city == null && tag == null && from == null && to == null && cursor == null
                && size == HOMEPAGE_SIZE;
        if (homepage) {
            // Everyone's first request: served from the cache, rebuilt at most once per homepage-ttl.
            return homepageCache.get(() -> searchFromDatabase(null, null, null, null, null, HOMEPAGE_SIZE));
        }
        return searchFromDatabase(city, tag, from, to, cursor, size);
    }

    private EventPage searchFromDatabase(String city, String tag, Instant from, Instant to, String cursor, int size) {
        EventSearchCriteria criteria = new EventSearchCriteria(
                blankToNull(city), Tags.normalize(blankToNull(tag)), from != null ? from : clock.instant(), to);
        Cursor after = cursor == null ? null : Cursor.decode(cursor);

        // Ask for one extra row: if it comes back, there is a next page. No COUNT(*) needed.
        List<EventResponse> rows = search.search(criteria, after, size + 1);
        boolean hasMore = rows.size() > size;
        List<EventResponse> page = hasMore ? rows.subList(0, size) : rows;
        String next = hasMore ? new Cursor(page.getLast().startsAt(), page.getLast().id()).encode() : null;
        return new EventPage(List.copyOf(page), next);
    }

    /**
     * GET /api/events/{id}. Public events come from the cache. A draft is only shown to its owner,
     * and that (rare) read goes to the database; for everyone else it is a 404, exactly like an id
     * that doesn't exist, and both answers are cached, so probing ids never reaches the database.
     */
    public EventResponse getForReader(long id, Long userId) {
        Lookup lookup = detailCache.get(id, () -> events.findById(id)
                .map(e -> e.isVisibleTo(null) ? new Lookup.Found(EventResponse.from(e)) : new Lookup.Draft(e.getOwnerId()))
                .orElseGet(Lookup.Missing::new));
        return switch (lookup) {
            case Lookup.Found f -> f.event();
            case Lookup.Draft d when userId != null && d.ownerId() == userId -> EventResponse.from(getVisible(id, userId));
            default -> throw new ResourceNotFoundException("Event", id);
        };
    }

    /** userId is null for anonymous callers. Someone else's draft is reported as 404, not 403: don't reveal it exists. */
    @Transactional(readOnly = true)
    public Event getVisible(long id, Long userId) {
        Event event = events.findById(id).orElseThrow(() -> new ResourceNotFoundException("Event", id));
        if (!event.isVisibleTo(userId)) {
            throw new ResourceNotFoundException("Event", id);
        }
        return event;
    }

    @Transactional(readOnly = true)
    public List<Event> listMine(long userId) {
        return events.findTop100ByOwnerIdOrderByStartsAtAsc(userId);
    }

    // ---------- writes ----------

    @Transactional
    public Event create(long ownerId, CreateEventRequest req) {
        Event event = events.save(new Event(ownerId, req.title(), req.description(), req.city(),
                req.startsAt(), req.capacity(), req.tags()));
        event.setPriceCents(req.priceOrFree());
        seats.create(event.getId(), event.getCapacity());   // same transaction: both rows or neither
        // An earlier GET of this id may have cached "missing"; drop it so the owner sees the draft.
        detailCache.evictAfterCommit(event.getId());
        return event;
    }

    /**
     * Optimistic locking in two layers:
     * 1. The client sends the version it edited. If it's not the current one, someone saved in
     *    between, so reject instead of silently overwriting their change (lost update).
     * 2. Between our read and our write another transaction may still commit. Hibernate's
     *    "UPDATE ... WHERE id = ? AND version = ?" then matches 0 rows and throws; we map that to 409 too.
     */
    @Transactional
    public Event update(long id, long userId, UpdateEventRequest req) {
        Event event = loadOwned(id, userId);
        if (event.getVersion() != req.version()) {
            throw new ConflictException("Event was modified by someone else (your version " + req.version()
                    + ", current " + event.getVersion() + "); reload and try again");
        }
        int capacityChange = req.capacity() - event.getCapacity();
        event.updateDetails(req.title(), req.description(), req.city(), req.startsAt(), req.capacity(), req.tags());
        if (req.priceCents() != null) {
            event.setPriceCents(req.priceCents());
        }
        // Move the free-seat counter by the same amount; refuse to go below the seats already taken.
        if (capacityChange != 0 && !seats.adjustRemaining(id, capacityChange)) {
            throw new ConflictException("Capacity cannot be lower than the number of people already registered");
        }
        if (event.getStatus() == EventStatus.PUBLISHED) {
            seatGate.updateAfterCommit(id, capacityChange, event.getStartsAt());   // keep the Redis gate in step
        }
        return flushAndEvict(event);
    }

    @Transactional
    public Event publish(long id, long userId) {
        Event event = loadOwned(id, userId);
        event.publish();
        seatGate.loadAfterCommit(id);       // registration opens: put the seats into Redis
        return flushAndEvict(event);
    }

    @Transactional
    public Event cancel(long id, long userId) {
        Event event = loadOwned(id, userId);
        event.cancel();
        seatGate.removeAfterCommit(id);     // registration closes
        return flushAndEvict(event);
    }

    @Transactional
    public void delete(long id, long userId) {
        Event event = loadOwned(id, userId);
        event.assertDeletable();
        events.delete(event);
        detailCache.evictAfterCommit(id);
    }

    /** Visible-but-not-yours is 403 (you can see it, you may not change it). */
    private Event loadOwned(long id, long userId) {
        Event event = getVisible(id, userId);
        if (!event.isOwnedBy(userId)) {
            throw new AccessDeniedException("Only the organizer who created this event can change it");
        }
        return event;
    }

    /**
     * Write now (inside the transaction) so a version conflict surfaces here, where we can
     * translate it. Then schedule the cache delete for after the commit (update DB, then delete cache).
     */
    private Event flushAndEvict(Event event) {
        try {
            Event saved = events.saveAndFlush(event);
            detailCache.evictAfterCommit(saved.getId());
            return saved;
        } catch (ObjectOptimisticLockingFailureException e) {
            throw new ConflictException("Event was modified concurrently; reload and try again");
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
