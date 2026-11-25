package com.ticketing.event.domain;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface EventRepository extends JpaRepository<Event, Long> {

    /** Derived query: Spring Data builds the SQL from the method name. */
    List<Event> findTop20ByStatusOrderByStartsAtAsc(EventStatus status);
}
