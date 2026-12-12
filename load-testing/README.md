# Load and correctness testing

All scenarios call the real HTTP API with registered users (JWT). Numbers are from one local
machine, so use them to compare configurations, not as capacity figures.

## Prerequisites

PostgreSQL and Redis from `docker compose up -d postgres redis`, booking-api running with the `dev`
profile (it migrates and seeds 100,000 seats), and hold-svc running (see the root README). Without
LocalStack, start booking-api with `--seatforge.events.publisher=noop`.

## Scenarios

### `same-seat-race.js`: correctness under contention

`USERS` users race for the same seats, in the same order. The only correct outcome for `S` seats is
exactly `S` created holds and `S * (USERS - 1)` conflicts.

```bash
SEATS=$(docker exec seatforge-postgres psql -U seatforge -d seatforge -Atc "
  SELECT string_agg(id::text, ',') FROM (
    SELECT s.id FROM seats s
    WHERE NOT EXISTS (SELECT 1 FROM bookings b WHERE b.seat_id = s.id AND b.status IN ('HELD','CONFIRMED'))
    ORDER BY s.id LIMIT 20) t;")
k6 run -e SEAT_IDS="$SEATS" -e USERS=100 load-testing/scenarios/same-seat-race.js
```

The thresholds fail the run if any response is unexpected or the number of created holds is not exactly
the number of seats.

### `distinct-seat-holds.js`: hold throughput without contention

Each user holds its own slice of seats, so every request creates a hold and publishes one event.

```bash
SEATS=$(docker exec seatforge-postgres psql -U seatforge -d seatforge -Atc \
  "SELECT string_agg(id::text, ',') FROM (SELECT id FROM seats ORDER BY id LIMIT 500) t;")
k6 run -e SEAT_IDS="$SEATS" -e USERS=20 load-testing/scenarios/distinct-seat-holds.js
```

Run a warm-up first and compare medians across several runs. A single cold run is not comparable.

## After every run

```bash
docker exec -i seatforge-postgres psql -U seatforge -d seatforge -v ON_ERROR_STOP=1 \
  < load-testing/scripts/verify-invariants.sql        # expect (0 rows)
docker exec -i seatforge-postgres psql -U seatforge -d seatforge \
  < load-testing/scripts/reset-db.sql                 # clears bookings between runs
```

## Removed scenarios

`gRpc-hold-load*.js`, `seat-stampede.js` and `stampede-before.js` were written for the anonymous API (before
ADR-0005) and send no `Authorization` header, so every request returns 401 today. The numbers in
ADR-0002 came from them and predate JWT auth, V104 and the hold-svc validation changes.
