package com.ticketing.event.api;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.common.web.ResourceNotFoundException;
import com.ticketing.event.domain.EventRepository;
import com.ticketing.event.domain.EventStatus;

@RestController
@RequestMapping("/api/events")
public class EventController {

    private final EventRepository events;

    EventController(EventRepository events) {
        this.events = events;
    }

    @GetMapping
    List<EventResponse> listPublished() {
        return events.findTop20ByStatusOrderByStartsAtAsc(EventStatus.PUBLISHED).stream()
                .map(EventResponse::from)
                .toList();
    }

    @GetMapping("/{id}")
    EventResponse get(@PathVariable long id) {
        return events.findById(id)
                .map(EventResponse::from)
                .orElseThrow(() -> new ResourceNotFoundException("Event", id));
    }
}
