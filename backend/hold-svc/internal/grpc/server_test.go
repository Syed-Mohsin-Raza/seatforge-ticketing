package grpc

import (
	"errors"
	"fmt"
	"testing"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/Syed-Mohsin-Raza/seatforge-ticketing/backend/hold-svc/internal/hold"
)

func TestMapError(t *testing.T) {
	tests := []struct {
		name string
		err  error
		want codes.Code
	}{
		{"seat not found", fmt.Errorf("%w: seat_id=1", hold.ErrSeatNotFound), codes.NotFound},
		{"already held", fmt.Errorf("%w: seat_id=1", hold.ErrSeatAlreadyHeld), codes.AlreadyExists},
		{"already booked", fmt.Errorf("%w: seat_id=1", hold.ErrSeatAlreadyBooked), codes.AlreadyExists},
		{"invalid request", fmt.Errorf("%w: seat_id must be positive", hold.ErrInvalidRequest), codes.InvalidArgument},
		{"unexpected", errors.New("boom"), codes.Internal},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			if got := status.Code(mapError(tc.err)); got != tc.want {
				t.Fatalf("expected %s, got %s", tc.want, got)
			}
		})
	}
}
