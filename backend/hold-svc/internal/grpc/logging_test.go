package grpc

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"testing"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

func runInterceptor(t *testing.T, ctx context.Context, handlerErr error) map[string]any {
	t.Helper()

	var buf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&buf, nil))
	info := &grpc.UnaryServerInfo{FullMethod: "/seatforge.hold.v1.HoldService/ReserveSeat"}
	handler := func(ctx context.Context, req any) (any, error) { return nil, handlerErr }

	_, err := LoggingInterceptor(logger)(ctx, nil, info, handler)
	if status.Code(err) != status.Code(handlerErr) {
		t.Fatalf("interceptor must pass the handler's error through, got %v", err)
	}

	var line map[string]any
	if err := json.Unmarshal(buf.Bytes(), &line); err != nil {
		t.Fatalf("expected one JSON log line, got %q: %v", buf.String(), err)
	}
	return line
}

func TestLoggingInterceptor_LogsOutcomeAndRequestID(t *testing.T) {
	ctx := metadata.NewIncomingContext(context.Background(), metadata.Pairs("x-request-id", "req-123"))

	line := runInterceptor(t, ctx, status.Error(codes.AlreadyExists, "seat already held"))

	if line["request_id"] != "req-123" {
		t.Fatalf("expected request_id req-123, got %v", line["request_id"])
	}
	if line["code"] != "AlreadyExists" {
		t.Fatalf("expected code AlreadyExists, got %v", line["code"])
	}
	if line["level"] != "INFO" {
		t.Fatalf("a seat conflict is an expected outcome and must log at INFO, got %v", line["level"])
	}
	if line["method"] != "/seatforge.hold.v1.HoldService/ReserveSeat" {
		t.Fatalf("unexpected method %v", line["method"])
	}
}

func TestLoggingInterceptor_UnexpectedErrorsLogAtError(t *testing.T) {
	line := runInterceptor(t, context.Background(), status.Error(codes.Internal, "boom"))

	if line["level"] != "ERROR" {
		t.Fatalf("an internal error must log at ERROR, got %v", line["level"])
	}
	if line["request_id"] != "" {
		t.Fatalf("a call without the header must log an empty request_id, got %v", line["request_id"])
	}
}

func TestLoggingInterceptor_SuccessLogsAtInfo(t *testing.T) {
	line := runInterceptor(t, context.Background(), nil)

	if line["code"] != "OK" || line["level"] != "INFO" {
		t.Fatalf("expected OK at INFO, got %v at %v", line["code"], line["level"])
	}
}
