package grpc

import (
	"context"
	"log/slog"
	"time"

	"go.opentelemetry.io/otel/trace"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

const requestIDHeader = "x-request-id"

// LoggingInterceptor writes one structured line per unary call: method, status code, latency,
// the request id forwarded by booking-api and, when the call is part of a trace, the trace id.
// Expected business outcomes log at INFO, anything else at ERROR.
func LoggingInterceptor(logger *slog.Logger) grpc.UnaryServerInterceptor {
	return func(ctx context.Context, req any, info *grpc.UnaryServerInfo, handler grpc.UnaryHandler) (any, error) {
		start := time.Now()
		resp, err := handler(ctx, req)

		code := status.Code(err)
		level := slog.LevelInfo
		switch code {
		case codes.OK, codes.AlreadyExists, codes.NotFound, codes.InvalidArgument:
		default:
			level = slog.LevelError
		}

		attrs := []slog.Attr{
			slog.String("method", info.FullMethod),
			slog.String("code", code.String()),
			slog.Int64("duration_ms", time.Since(start).Milliseconds()),
			slog.String("request_id", requestID(ctx)),
		}
		if spanContext := trace.SpanContextFromContext(ctx); spanContext.HasTraceID() {
			attrs = append(attrs, slog.String("trace_id", spanContext.TraceID().String()))
		}

		logger.LogAttrs(ctx, level, "grpc request", attrs...)
		return resp, err
	}
}

func requestID(ctx context.Context) string {
	md, ok := metadata.FromIncomingContext(ctx)
	if !ok {
		return ""
	}
	if values := md.Get(requestIDHeader); len(values) > 0 {
		return values[0]
	}
	return ""
}
