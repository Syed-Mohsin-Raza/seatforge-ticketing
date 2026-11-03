package com.seatforge.booking.web;

import com.seatforge.booking.repository.EventRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/events")
public class EventController {

    private final EventRepository eventRepository;

    public EventController(EventRepository eventRepository) {
        this.eventRepository = eventRepository;
    }

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list() {
        var events = eventRepository.findAll().stream()
                .map(e -> Map.<String, Object>of(
                        "id", e.getId(),
                        "name", e.getName(),
                        "venue", e.getVenue(),
                        "startsAt", e.getStartsAt().toString()
                ))
                .toList();
        return ResponseEntity.ok(events);
    }
}