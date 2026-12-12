package com.seatforge.payment.reconciliation;

import java.util.Optional;

/** Read-only view of booking state. An empty result means the booking row does not exist. */
public interface BookingStateReader {

    Optional<BookingSnapshot> find(long bookingId);
}