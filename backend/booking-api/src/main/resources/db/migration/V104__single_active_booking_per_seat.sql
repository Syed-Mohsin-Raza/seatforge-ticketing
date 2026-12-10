-- At most one ACTIVE (HELD or CONFIRMED) booking per seat.
-- The two separate partial indexes from V1 allowed a HELD and a CONFIRMED
-- booking to coexist on one seat; a single index over both statuses does not.
-- HELD -> CONFIRMED on the same row is unaffected.
CREATE UNIQUE INDEX uq_active_booking_per_seat
    ON bookings (seat_id)
    WHERE status IN ('HELD', 'CONFIRMED');

DROP INDEX uq_active_hold_per_seat;
DROP INDEX uq_confirmed_booking_per_seat;