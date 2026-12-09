-- Run after any load test or manual session. ZERO ROWS means every invariant holds.
-- Usage:
--   docker exec -i seatforge-postgres psql -U seatforge -d seatforge \
--     -v ON_ERROR_STOP=1 < load-testing/scripts/verify-invariants.sql

SELECT 'more than one CONFIRMED booking on a seat' AS violation, seat_id, count(*) AS n
FROM bookings
WHERE status = 'CONFIRMED'
GROUP BY seat_id
HAVING count(*) > 1

UNION ALL

SELECT 'more than one HELD booking on a seat', seat_id, count(*)
FROM bookings
WHERE status = 'HELD'
GROUP BY seat_id
HAVING count(*) > 1

UNION ALL

SELECT 'HELD and CONFIRMED booking on the same seat', seat_id, count(*)
FROM bookings
WHERE status IN ('HELD', 'CONFIRMED')
GROUP BY seat_id
HAVING count(DISTINCT status) > 1

UNION ALL

SELECT 'booking event differs from its seat''s event', b.seat_id, count(*)
FROM bookings b
JOIN seats s ON s.id = b.seat_id
WHERE b.event_id <> s.event_id
GROUP BY b.seat_id;