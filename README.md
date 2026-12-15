# SeatForge

A ticketing system built around one guarantee: **a seat can never be sold twice**. It is a polyglot
reference implementation (Java, Go, PostgreSQL, Redis, Next.js) with the correctness argument, the tests
that back it and the known gaps written down.

## How the guarantee is enforced

PostgreSQL is the source of truth. Redis is only a read cache and is never relied on for correctness.

| Layer | Mechanism | Evidence |
|---|---|---|
| Schema | One partial unique index: at most one active (`HELD` or `CONFIRMED`) booking per seat (`V104`) | `BookingInvariantsIntegrationTest` (concurrent writes against real PostgreSQL) |
| Hold | hold-svc takes `SELECT ... FOR UPDATE` on the seat row, expires stale holds with the database clock, and returns the caller's own live hold on retry | Go integration tests, 50 goroutines on one seat, `-race` |
| Transitions | Confirm, cancel and expire are single guarded `UPDATE` statements decided by row count, using the database clock | `BookingGuardedUpdatesIntegrationTest`, including confirm-vs-cancel races |
| Payment | Deterministic idempotency key; authorization is voided if confirm loses a race; duplicate confirms share one authorization | `SeatReservationServiceTest` |
| End to end | 100 users race for the same 20 seats through HTTP, booking-api, hold-svc and PostgreSQL | `same-seat-race.js`: 20 holds, 1980 conflicts, 0 invariant violations (local run, 2026-12-11) |

`load-testing/scripts/verify-invariants.sql` checks the invariants against any database and returns zero
rows when they hold.

## Architecture

```text
 Next.js frontend ──► HTTP + JWT ──► booking-api (Java 25, Spring Boot 4.1)
                                     │        │            │
                              gRPC   │  gRPC  │      JDBC  │  cache
                                     ▼        ▼            ▼          ▼
                             hold-svc (Go)  payment-svc  PostgreSQL   Redis
                                     │      (Java)         ▲  ▲
                                     └─────────────────────┘  │ schema "payment"
                                                              │
 booking-api ──publish (async, best effort)──► SNS ──► SQS ──► notification-svc (Go)
```

| Component | Technology | Responsibility |
|---|---|---|
| booking-api | Java 25, Spring Boot 4.1, JWT auth | REST API, booking lifecycle, expiry sweeper, event publishing |
| hold-svc | Go, gRPC (port 9090) | The seat reservation primitive: `ReserveSeat`, `ReleaseSeat` |
| payment-svc | Java, Spring Boot, gRPC (port 9091) | Idempotent authorize, capture and void against a mock provider |
| notification-svc | Go | Consumes booking events from SQS |
| PostgreSQL 18 | | Source of truth, shared by booking-api, hold-svc and payment-svc (schema `payment`) |
| Redis | | Cache for per-event seat-count summaries |
| frontend | Next.js | Register, browse events, hold and confirm seats |

Details: [`docs/architecture.md`](docs/architecture.md). Decisions: [`docs/adr/`](docs/adr/).

## Run it locally

Quick start: `scripts/dev.sh up` (see the header of that script for the `LOCALSTACK`, `TRACING` and `FRONTEND` switches); the manual steps below do the same thing one terminal at a time.

Prerequisites: Java 25, Go (version in `backend/hold-svc/go.mod`), Docker with Compose, Node 22, `jq` and
[k6](https://k6.io) for the smoke test and load tests. `protoc` is only needed if you change a `.proto`.

```bash
# 1. Infrastructure (LocalStack provides SNS and SQS)
docker compose up -d postgres redis localstack

# 2. booking-api (dev profile: Flyway migrates and seeds 100,000 seats)
cd backend/booking-api
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
#    without LocalStack: append -Dspring-boot.run.arguments=--seatforge.events.publisher=noop

# 3. hold-svc (new terminal)
cd backend/hold-svc
DATABASE_URL='postgres://seatforge:seatforge@localhost:5432/seatforge?sslmode=disable' GRPC_PORT=9090 go run ./cmd/server

# 4. payment-svc (new terminal; confirming a booking needs it)
cd backend/payment-svc
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev

# 5. notification-svc (optional; needs LocalStack)
cd backend/notification-svc
export SEATFORGE_QUEUE_URL="$(docker exec seatforge-localstack awslocal sqs get-queue-url \
  --queue-name seatforge-notifications --query QueueUrl --output text)"
export AWS_ENDPOINT_URL=http://localhost:4566
go run ./cmd/consumer

# 6. frontend (optional)
cd frontend && npm install && npm run dev      # http://localhost:3000
```

### Smoke test

```bash
TOKEN=$(curl -s -X POST localhost:8080/api/v1/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"demo@example.test","password":"demo-password-123"}' | jq -r .token)

curl -s -X POST localhost:8080/api/v1/bookings/holds \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"seatId":100}'
```

Another user holding seat 100 gets `409 Conflict`. Confirm with `POST /api/v1/bookings/{id}/confirm`.

## Tests

```bash
# booking-api and payment-svc (Testcontainers needs Docker)
cd backend/booking-api && ./mvnw verify
cd backend/payment-svc && ./mvnw verify

# hold-svc
cd backend/hold-svc && go test -race ./...
docker compose up -d postgres
DATABASE_URL='postgres://seatforge:seatforge@localhost:5432/seatforge?sslmode=disable' make test-integration
```

The hold-svc integration tests create a throwaway database per test from booking-api's real Flyway
migrations, so they never touch your dev data. Two Java tests remain `@Disabled`; the invariants they
targeted are covered by the tests in the table above. CI runs everything in
[`.github/workflows/ci.yml`](.github/workflows/ci.yml).

Load and correctness runs against the full stack: see [`load-testing/README.md`](load-testing/README.md).

## Observability

- **Metrics** (Micrometer): `seatforge_holds_total`, `seatforge_confirms_total` and `seatforge_cancels_total`
  (tag `outcome`), `seatforge_holds_expired_total`, `seatforge_events_submitted_total`,
  `seatforge_events_dropped_total`, `seatforge_events_published_total{result}`,
  `seatforge_events_queue_depth`, and `seatforge_grpc_client_duration_seconds` (tags `target`, `method`, `code`),
  plus the standard `http_server_requests_*`. `/actuator/prometheus` is closed unless
  `seatforge.security.metrics-public=true` (on in the `dev` profile only).
- **Correlation:** every response carries `X-Request-Id`; booking-api logs it (`[req=...]`) and forwards it to
  hold-svc as `x-request-id`, which logs it on every call.
- **Structured logs:** set `LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash` for JSON logs from the Java services;
  hold-svc already logs JSON.
- **Tracing:** off by default. To see one hold as a single trace across booking-api and hold-svc:

  ```bash
  docker compose --profile tracing up -d jaeger          # UI: http://localhost:16686
  # booking-api
  TRACING_SAMPLING_PROBABILITY=1.0 ./mvnw spring-boot:run -Dspring-boot.run.profiles=dev \
    -Dspring-boot.run.arguments=--seatforge.events.publisher=noop
  # hold-svc
  OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317 DATABASE_URL=... GRPC_PORT=9090 go run ./cmd/server
  ```

  Not yet: traces from payment-svc, database spans, and metrics from payment-svc and hold-svc.

## Repository layout

```text
seatforge-ticketing/
├── backend/
│   ├── booking-api/        Java, Spring Boot 4.1
│   ├── hold-svc/           Go, gRPC (generated code in internal/pb is committed)
│   ├── payment-svc/        Java, Spring Boot, gRPC
│   └── notification-svc/   Go, SQS consumer
├── frontend/               Next.js
├── infra/localstack/       SNS/SQS bootstrap for local development
├── load-testing/           k6 scenarios and SQL helpers
├── docs/                   architecture.md and adr/
├── agent/                  reserved (see Roadmap)
└── docker-compose.yml
```

## Status

Implemented: guarded booking lifecycle, JWT auth, payment authorize/capture/void with idempotency, async
event delivery, frontend, CI.

Planned: payment reconciliation job, transactional outbox for events, OpenTelemetry, AWS deployment
(ADR-0006, still a proposal), an optional read-only seat-finding agent that can never mutate booking state.

## Known limitations

- **No refunds.** Cancelling a `CONFIRMED` booking is rejected (409) until payment-svc can refund.
- **Reconciliation covers the common cases only.** A job voids or captures stale authorizations (ADR-0003), but
  `CAPTURE_FAILED` payments and ambiguous cases need manual attention, and it assumes one payment-svc instance.
- **Events are best-effort.** They are published asynchronously after commit with a bounded queue and no outbox,
  so they can be lost (ADR-0004).
- **Service-to-service gRPC is plaintext and unauthenticated**, and service addresses are static.
- **Not deployed.** ADR-0006 describes the target; nothing runs in AWS yet.
- **Mock payment provider.** No real money movement.
- **Local numbers only.** Load figures come from a single machine; ADR-0002's older numbers predate auth.
