package com.seatforge.booking.service;

import com.seatforge.booking.web.dto.EventSummaryResponse;
import com.seatforge.booking.web.dto.SeatResponse;
import com.seatforge.booking.web.dto.SectionSummaryResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SeatAvailabilityCacheTest {

    private final InMemoryCacheStore store = new InMemoryCacheStore();
    private final SeatAvailabilityCache cache = new SeatAvailabilityCache(
            store, JsonMapper.builder().build(), new SimpleMeterRegistry());

    private static EventSummaryResponse summary() {
        return new EventSummaryResponse(1L, 10, 7, 2, 1,
                List.of(new SectionSummaryResponse("A", 10, 7, 2, 1)));
    }

    @Test
    void summaryRoundTripsAndCanBeInvalidated() {
        cache.putSummary(1L, summary());

        assertThat(cache.getSummary(1L)).contains(summary());

        cache.invalidateSummary(1L);

        assertThat(cache.getSummary(1L)).isEmpty();
    }

    @Test
    void aCorruptSummaryIsTreatedAsAMissAndEvicted() {
        store.put("seatsummary:event:1", "{not json", Duration.ofMinutes(1));

        assertThat(cache.getSummary(1L)).isEmpty();
        assertThat(store.get("seatsummary:event:1")).isEmpty();
    }

    @Test
    void seatListsRoundTripByKey() {
        List<SeatResponse> seats = List.of(new SeatResponse(1L, 1L, "A", "1", 5, 5000, "AVAILABLE"));

        cache.putByKey("seatlist:test", seats);

        assertThat(cache.getByKey("seatlist:test")).contains(seats);
        assertThat(cache.getByKey("seatlist:missing")).isEmpty();
    }

    @Test
    void invalidatingAnUnknownEventIsHarmless() {
        cache.invalidate(99L);
        cache.invalidateSummary(99L);

        assertThat(cache.getSummary(99L)).isEmpty();
    }
}