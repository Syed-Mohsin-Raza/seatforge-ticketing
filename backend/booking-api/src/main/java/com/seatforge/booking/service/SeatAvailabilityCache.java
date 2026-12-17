package com.seatforge.booking.service;

import com.seatforge.booking.web.dto.EventSummaryResponse;
import com.seatforge.booking.web.dto.SeatResponse;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class SeatAvailabilityCache {

    private static final Logger log = LoggerFactory.getLogger(SeatAvailabilityCache.class);
    private static final Duration BASE_TTL = Duration.ofSeconds(60);
    private static final Duration JITTER_MAX = Duration.ofSeconds(15);
    private static final Duration TTL = Duration.ofSeconds(60);

    private final CacheStore store;
    private final JsonMapper jsonMapper;
    private final Counter cacheHits;
    private final Counter cacheMisses;
    private final Counter cacheInvalidations;
    private final Counter cacheWrites;
    private final Counter summaryHits;
    private final Counter summaryMisses;

    public SeatAvailabilityCache(CacheStore store,
                                 JsonMapper jsonMapper,
                                 MeterRegistry meterRegistry) {
        this.store = store;
        this.jsonMapper = jsonMapper;
        this.cacheHits = meterRegistry.counter("seat.cache.hits");
        this.cacheMisses = meterRegistry.counter("seat.cache.misses");
        this.cacheInvalidations = meterRegistry.counter("seat.cache.invalidations");
        this.cacheWrites = meterRegistry.counter("seat.cache.writes");
        this.summaryHits = meterRegistry.counter("seat.cache.summary.hits");
        this.summaryMisses = meterRegistry.counter("seat.cache.summary.misses");
    }

    private Duration ttlWithJitter() {
        long jitterMillis = ThreadLocalRandom.current().nextLong(JITTER_MAX.toMillis() + 1);
        return BASE_TTL.plusMillis(jitterMillis);
    }

    public void invalidate(Long eventId) {
        store.delete(key(eventId));
        cacheInvalidations.increment();
    }

    public void recordHit() {
        cacheHits.increment();
    }

    public void recordMiss() {
        cacheMisses.increment();
    }

    private String key(Long eventId) {
        return "seatlist:event:" + eventId;
    }

    public Optional<EventSummaryResponse> getSummary(Long eventId) {
        String key = summaryKey(eventId);
        Optional<String> json = store.get(key);
        if (json.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(jsonMapper.readValue(json.get(), EventSummaryResponse.class));
        } catch (Exception e) {
            log.warn("Summary cache deserialization failed for event {}, evicting key", eventId, e);
            store.delete(key);
            return Optional.empty();
        }
    }

    public void putSummary(Long eventId, EventSummaryResponse summary) {
        try {
            String json = jsonMapper.writeValueAsString(summary);
            store.put(summaryKey(eventId), json, ttlWithJitter());
            cacheWrites.increment();
        } catch (Exception e) {
            log.warn("Summary cache serialization failed for event {}, skipping cache", eventId, e);
        }
    }

    public void invalidateSummary(Long eventId) {
        store.delete(summaryKey(eventId));
        cacheInvalidations.increment();
    }

    private String summaryKey(Long eventId) {
        return "seatsummary:event:" + eventId;
    }

    public void recordSummaryHit() {
        summaryHits.increment();
    }

    public void recordSummaryMiss() {
        summaryMisses.increment();
    }

    public Optional<List<SeatResponse>> getByKey(String key) {
        Optional<String> json = store.get(key);
        if (json.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(jsonMapper.readValue(
                    json.get(),
                    jsonMapper.getTypeFactory().constructCollectionType(List.class, SeatResponse.class)));
        } catch (Exception e) {
            log.warn("Cache deserialization failed for key {}, evicting", key, e);
            store.delete(key);
            return Optional.empty();
        }
    }

    public void putByKey(String key, List<SeatResponse> seats) {
        try {
            String json = jsonMapper.writeValueAsString(seats);
            store.put(key, json, TTL);
            cacheWrites.increment();
        } catch (Exception e) {
            log.warn("Cache serialization failed for key {}", key, e);
        }
    }
}