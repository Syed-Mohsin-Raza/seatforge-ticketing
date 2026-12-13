package com.seatforge.booking.service;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Locale;

/** Business-level counters. Outcomes are enums so tag values stay a small, fixed set. */
@Component
public class BookingMetrics {

    public enum HoldOutcome { CREATED, CONFLICT, NOT_FOUND, UNAVAILABLE, ERROR }

    public enum ConfirmOutcome {
        CONFIRMED, ALREADY_CONFIRMED, NOT_HELD, HOLD_EXPIRED,
        PAYMENT_DECLINED, PAYMENT_UNAVAILABLE, PAYMENT_ERROR,
        DUPLICATE_WON, LOST_RACE
    }

    public enum CancelOutcome { CANCELLED, ALREADY_CANCELLED, REJECTED, LOST_RACE }

    private final MeterRegistry registry;

    public BookingMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void hold(HoldOutcome outcome) {
        count("seatforge.holds", outcome.name());
    }

    public void confirm(ConfirmOutcome outcome) {
        count("seatforge.confirms", outcome.name());
    }

    public void cancel(CancelOutcome outcome) {
        count("seatforge.cancels", outcome.name());
    }

    public void holdsExpired(int expired) {
        if (expired > 0) {
            registry.counter("seatforge.holds.expired").increment(expired);
        }
    }

    private void count(String meter, String outcome) {
        registry.counter(meter, "outcome", outcome.toLowerCase(Locale.ROOT)).increment();
    }
}