# Architecture

## Data model (PostgreSQL)

- `events`, `seats(event_id, section, row_label, seat_number, price_cents)`
- `bookings(event_id, seat_id, user_id, status, hold_expires_at, payment_authorization_id, version)` with
  `status` in `HELD | CONFIRMED | EXPIRED | CANCELLED` and a unique partial index
  `uq_active_booking_per_seat ON bookings(seat_id) WHERE status IN ('HELD','CONFIRMED')`
- `users(public_id, email, password_hash)`
- schema `payment`: payments with an idempotency key (owned by payment-svc)

Migrations live in booking-api (Flyway). hold-svc and payment-svc read the schema and never migrate booking tables.

## Flows

**Hold** (`POST /api/v1/bookings/holds`): booking-api calls hold-svc `ReserveSeat`. In one transaction hold-svc locks
the seat row, expires any stale hold using the database clock, returns the caller's own live hold if one exists, rejects
if another user's hold or a confirmed booking exists, and otherwise inserts a `HELD` row whose expiry the database computes.

**Confirm**: booking-api authorizes payment (idempotency key `booking-{id}-auth`), then runs one guarded `UPDATE` that
sets `CONFIRMED` only if the booking is still `HELD`, owned by the caller and unexpired on the database clock. If that
guard fails: a concurrent duplicate confirm already won, so return it without voiding; otherwise void the authorization
(best effort) and answer 409. Capture follows, best effort.

**Cancel**: one guarded `UPDATE` that only affects `HELD` bookings. Confirmed bookings cannot be cancelled yet.

**Expiry**: a sweeper selects candidate holds, then expires each with its own guarded `UPDATE` so one conflict never
affects the others.

**Events**: after a state change commits, booking-api hands the event to a bounded async publisher that sends it to
SNS; SQS delivers it to notification-svc. Failures are logged and dropped.

## Failure behaviour

| Failure | Result |
|---|---|
| Payment declined | 402; booking stays `HELD` |
| payment-svc or hold-svc unreachable or timed out | 503; nothing is assumed about the outcome, retry is safe |
| Hold expires during payment | Guard fails, authorization voided, 409 |
| Two confirms race | One transitions the row; the other returns the same booking and does not void |
| SNS/SQS down | Request unaffected; events lost with a log line |
| Redis down | Reads fall back to PostgreSQL; correctness is unaffected |
| booking-api dies between authorize and confirm | payment-svc's reconciliation job voids or captures the authorization after the grace period |

## Authentication

JWT (HS256) issued by booking-api; the signing secret must be Base64-encoded random bytes of at least 32 bytes.
A booking owned by someone else is reported as 404.
