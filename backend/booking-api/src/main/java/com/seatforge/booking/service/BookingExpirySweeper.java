package com.seatforge.booking.service;

import com.seatforge.booking.domain.BookingStatus;
import com.seatforge.booking.repository.BookingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Expires holds whose time is up. Each booking is expired by its own guarded UPDATE
 * (see BookingRepository.expireIfStillExpired), so a booking that was confirmed,
 * cancelled or re-held in the meantime is skipped without affecting the others.
 */
@Component
public class BookingExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(BookingExpirySweeper.class);

    private final BookingRepository bookingRepository;
    private final SeatAvailabilityCache cache;
    private final BookingMetrics metrics;

    public BookingExpirySweeper(BookingRepository bookingRepository,
                                SeatAvailabilityCache cache,
                                BookingMetrics metrics) {
        this.bookingRepository = bookingRepository;
        this.cache = cache;
        this.metrics = metrics;
    }

    @Scheduled(
            fixedDelayString = "${seatforge.sweeper.delay-ms:60000}",
            initialDelayString = "${seatforge.sweeper.initial-delay-ms:10000}")
    public void expireStaleHolds() {
        List<Object[]> candidates =
                bookingRepository.findExpiredHoldRefs(BookingStatus.HELD, Instant.now());
        if (candidates.isEmpty()) {
            return;
        }

        Set<Long> affectedEventIds = new HashSet<>();
        int expired = 0;
        for (Object[] ref : candidates) {
            long bookingId = ((Number) ref[0]).longValue();
            long eventId = ((Number) ref[1]).longValue();
            try {
                if (bookingRepository.expireIfStillExpired(bookingId) == 1) {
                    expired++;
                    affectedEventIds.add(eventId);
                }
            } catch (Exception e) {
                log.warn("Could not expire booking {}; it will be retried on the next run: {}",
                        bookingId, e.getMessage());
            }
        }

        affectedEventIds.forEach(eventId -> {
            cache.invalidate(eventId);
            cache.invalidateSummary(eventId);
        });
        metrics.holdsExpired(expired);
        log.info("Expired {} of {} candidate holds, invalidated {} event caches",
                expired, candidates.size(), affectedEventIds.size());
    }
}