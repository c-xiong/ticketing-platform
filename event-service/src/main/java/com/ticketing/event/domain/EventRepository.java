package com.ticketing.event.domain;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

/** Writes and single-row reads go through JPA (needed for @Version); list searches use EventSearchRepository. */
public interface EventRepository extends JpaRepository<Event, Long> {

    /** "My events": all statuses, soonest first. Uses ix_events_owner_starts. */
    List<Event> findTop100ByOwnerIdOrderByStartsAtAsc(long ownerId);
}
