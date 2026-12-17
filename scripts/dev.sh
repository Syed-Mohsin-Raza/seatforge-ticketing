#!/usr/bin/env bash
# Starts, stops and inspects the local SeatForge stack.
#
#   scripts/dev.sh up            infrastructure + booking-api + hold-svc + payment-svc
#   scripts/dev.sh down          stop the services (infrastructure keeps running)
#   scripts/dev.sh down all      also stop the infrastructure containers
#   scripts/dev.sh status        show what is running
#   scripts/dev.sh logs <name>   follow a log: booking-api, hold-svc, payment-svc, notification-svc, frontend
#
# Optional switches (environment variables, 1 = on):
#   LOCALSTACK=1   start LocalStack, publish events to SNS, run notification-svc
#   TRACING=1      start Jaeger and export traces from booking-api and hold-svc
#   FRONTEND=1     start the Next.js dev server
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUN_DIR="$ROOT/.dev"
DB_URL="postgres://seatforge:${POSTGRES_PASSWORD:-seatforge}@localhost:5432/seatforge?sslmode=disable"
LOCALSTACK="${LOCALSTACK:-0}"
TRACING="${TRACING:-0}"
FRONTEND="${FRONTEND:-0}"

declare -A PORTS=([booking-api]=8080 [hold-svc]=9090 [payment-svc]=9091 [frontend]=3000)

listener_pid() {
  ss -ltnp "sport = :$1" 2>/dev/null | grep -o 'pid=[0-9]*' | head -n 1 | cut -d= -f2 || true
}

wait_for_port() {
  local name="$1" port="$2" seconds="${3:-180}"
  for ((i = 0; i < seconds; i++)); do
    if (echo > "/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
      echo "  $name is listening on :$port"
      return 0
    fi
    sleep 1
  done
  echo "  $name did not open :$port within ${seconds}s - see .dev/$name.log" >&2
  return 1
}

# start <name> <directory> <command...>: runs in the background, logs to .dev/<name>.log
start() {
  local name="$1" dir="$2"
  shift 2
  local port="${PORTS[$name]:-}"
  if [[ -n "$port" && -n "$(listener_pid "$port")" ]]; then
    echo "  $name already running on :$port"
    return 0
  fi
  echo "  starting $name (log: .dev/$name.log)"
  (cd "$ROOT/$dir" && nohup "$@" >"$RUN_DIR/$name.log" 2>&1 & echo $! >"$RUN_DIR/$name.pid")
}

up() {
  mkdir -p "$RUN_DIR"

  echo "Infrastructure"
  local infra=(postgres redis)
  if [[ "$LOCALSTACK" == 1 ]]; then infra+=(localstack); fi
  if [[ "$TRACING" == 1 ]]; then infra+=(jaeger); fi
  # The compose hold-svc container would clash with the local one on :9090.
  (cd "$ROOT" && docker compose stop hold-svc >/dev/null 2>&1 || true)
  (cd "$ROOT" && docker compose up -d --wait "${infra[@]}")

  echo "Services"
  local booking_env=()
  local booking_args=(./mvnw -B -ntp spring-boot:run -Dspring-boot.run.profiles=dev)
  if [[ "$TRACING" == 1 ]]; then booking_env+=(TRACING_SAMPLING_PROBABILITY=1.0); fi
  if [[ "$LOCALSTACK" != 1 ]]; then
    booking_args+=(-Dspring-boot.run.arguments=--seatforge.events.publisher=noop)
  fi
  start booking-api backend/booking-api env "${booking_env[@]}" "${booking_args[@]}"
  wait_for_port booking-api 8080 240

  local hold_env=(DATABASE_URL="$DB_URL" GRPC_PORT=9090)
  if [[ "$TRACING" == 1 ]]; then hold_env+=(OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317); fi
  start hold-svc backend/hold-svc env "${hold_env[@]}" go run ./cmd/server
  start payment-svc backend/payment-svc ./mvnw -B -ntp spring-boot:run -Dspring-boot.run.profiles=dev
  wait_for_port hold-svc 9090 120
  wait_for_port payment-svc 9091 240

  if [[ "$LOCALSTACK" == 1 ]]; then
    local queue_url=""
    for _ in $(seq 1 60); do
      queue_url="$(docker exec seatforge-localstack awslocal sqs get-queue-url \
        --queue-name seatforge-notifications --query QueueUrl --output text 2>/dev/null || true)"
      if [[ -n "$queue_url" ]]; then break; fi
      sleep 1
    done
    if [[ -z "$queue_url" ]]; then
      echo "  notification-svc skipped: the SQS queue was not found" >&2
    else
      (cd "$ROOT/backend/notification-svc" && go build -o "$RUN_DIR/notification-svc" ./cmd/consumer)
      echo "  starting notification-svc (log: .dev/notification-svc.log)"
      (cd "$ROOT/backend/notification-svc" && env \
        SEATFORGE_QUEUE_URL="$queue_url" AWS_ENDPOINT_URL=http://localhost:4566 \
        AWS_REGION=us-east-1 AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test \
        nohup "$RUN_DIR/notification-svc" >"$RUN_DIR/notification-svc.log" 2>&1 &
        echo $! >"$RUN_DIR/notification-svc.pid")
    fi
  fi

  if [[ "$FRONTEND" == 1 ]]; then
    (cd "$ROOT/frontend" && { [[ -d node_modules ]] || npm ci; })
    start frontend frontend npm run dev
    wait_for_port frontend 3000 120
  fi

  echo
  echo "Ready. API: http://localhost:8080   metrics: http://localhost:8080/actuator/prometheus"
  if [[ "$TRACING" == 1 ]]; then echo "Traces: http://localhost:16686"; fi
  if [[ "$FRONTEND" == 1 ]]; then echo "Frontend: http://localhost:3000"; fi
}

down() {
  local name pid
  for name in frontend payment-svc hold-svc booking-api; do
    pid="$(listener_pid "${PORTS[$name]}")"
    if [[ -n "$pid" ]]; then
      echo "  stopping $name (pid $pid)"
      kill "$pid" || true
    fi
  done
  if [[ -f "$RUN_DIR/notification-svc.pid" ]]; then
    kill "$(cat "$RUN_DIR/notification-svc.pid")" 2>/dev/null || true
    rm -f "$RUN_DIR/notification-svc.pid"
  fi
  if [[ "${1:-}" == "all" ]]; then
    (cd "$ROOT" && docker compose stop postgres redis localstack jaeger >/dev/null 2>&1 || true)
  fi
}

status() {
  local name pid
  for name in booking-api hold-svc payment-svc frontend; do
    pid="$(listener_pid "${PORTS[$name]}")"
    if [[ -n "$pid" ]]; then
      printf '  %-14s up    :%s (pid %s)\n' "$name" "${PORTS[$name]}" "$pid"
    else
      printf '  %-14s down  :%s\n' "$name" "${PORTS[$name]}"
    fi
  done
  (cd "$ROOT" && docker compose ps) || true
}

case "${1:-}" in
  up) up ;;
  down) down "${2:-}" ;;
  status) status ;;
  logs) tail -f "$RUN_DIR/${2:?usage: scripts/dev.sh logs <service>}.log" ;;
  *) sed -n '2,15p' "$0"; exit 1 ;;
esac