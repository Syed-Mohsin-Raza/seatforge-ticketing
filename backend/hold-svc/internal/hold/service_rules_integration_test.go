//go:build integration

package hold

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/Syed-Mohsin-Raza/seatforge-ticketing/backend/hold-svc/internal/pb"
)

func TestIntegration_ReserveSeat_ExpiredHoldIsTakenOver(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)
	ctx := context.Background()

	first, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "user-a", HoldDurationSeconds: 60,
	})
	if err != nil {
		t.Fatalf("first reserve: %v", err)
	}

	// Time passes: the hold is now in the past, but no sweeper has touched it.
	if _, err := database.ExecContext(ctx,
		`UPDATE bookings SET hold_expires_at = now() - interval '1 second' WHERE id = $1`,
		first.BookingId); err != nil {
		t.Fatalf("expire hold: %v", err)
	}

	second, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "user-b", HoldDurationSeconds: 60,
	})
	if err != nil {
		t.Fatalf("an expired hold must not block the seat, got: %v", err)
	}
	if second.BookingId == first.BookingId {
		t.Fatal("expected a new booking for the new holder")
	}

	var oldStatus string
	var oldVersion int64
	if err := database.QueryRowContext(ctx,
		`SELECT status, version FROM bookings WHERE id = $1`,
		first.BookingId).Scan(&oldStatus, &oldVersion); err != nil {
		t.Fatalf("read old booking: %v", err)
	}
	if oldStatus != "EXPIRED" || oldVersion != 1 {
		t.Fatalf("expected old hold EXPIRED at version 1, got %s at version %d", oldStatus, oldVersion)
	}
	if got := countByStatus(t, database, seatID, "HELD"); got != 1 {
		t.Fatalf("expected exactly 1 HELD row, got %d", got)
	}
}

func TestIntegration_ReserveSeat_OtherUserRejectedWhileHoldIsActive(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)
	ctx := context.Background()

	if _, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "user-a", HoldDurationSeconds: 60,
	}); err != nil {
		t.Fatalf("first reserve: %v", err)
	}

	_, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "user-b", HoldDurationSeconds: 60,
	})
	if !errors.Is(err, ErrSeatAlreadyHeld) {
		t.Fatalf("expected ErrSeatAlreadyHeld, got %v", err)
	}
}

func TestIntegration_ReserveSeat_SameUserRetryReturnsExistingHold(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)
	ctx := context.Background()
	req := &pb.ReserveSeatRequest{SeatId: seatID, UserId: "user-a", HoldDurationSeconds: 60}

	first, err := svc.ReserveSeat(ctx, req)
	if err != nil {
		t.Fatalf("first reserve: %v", err)
	}
	second, err := svc.ReserveSeat(ctx, req)
	if err != nil {
		t.Fatalf("a retry by the holder must succeed, got: %v", err)
	}

	if second.BookingId != first.BookingId {
		t.Fatalf("expected the same booking, got %d then %d", first.BookingId, second.BookingId)
	}
	if second.ExpiresAtEpochMs != first.ExpiresAtEpochMs {
		t.Fatalf("a retry must not extend the hold: %d vs %d", first.ExpiresAtEpochMs, second.ExpiresAtEpochMs)
	}
	if got := countAllBookings(t, database); got != 1 {
		t.Fatalf("expected 1 booking row, got %d", got)
	}
}

func TestIntegration_ReserveSeat_SameUserConcurrentRetriesShareOneHold(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)

	const workers = 20
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	var (
		mu   sync.Mutex
		ids  []int64
		errs []string
		wg   sync.WaitGroup
	)
	start := make(chan struct{})

	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			resp, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
				SeatId: seatID, UserId: "user-a", HoldDurationSeconds: 60,
			})
			mu.Lock()
			defer mu.Unlock()
			if err != nil {
				errs = append(errs, err.Error())
				return
			}
			ids = append(ids, resp.BookingId)
		}()
	}
	close(start)
	wg.Wait()

	if len(errs) > 0 {
		t.Fatalf("every retry by the holder must succeed; %d failed, first: %s", len(errs), errs[0])
	}
	for _, id := range ids {
		if id != ids[0] {
			t.Fatalf("retries returned different bookings: %d and %d", ids[0], id)
		}
	}
	if got := countAllBookings(t, database); got != 1 {
		t.Fatalf("expected 1 booking row, got %d", got)
	}
}

func TestIntegration_ReserveSeat_RejectsInvalidRequests(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)

	cases := []struct {
		name string
		req  *pb.ReserveSeatRequest
	}{
		{"zero seat id", &pb.ReserveSeatRequest{SeatId: 0, UserId: "u", HoldDurationSeconds: 60}},
		{"negative seat id", &pb.ReserveSeatRequest{SeatId: -1, UserId: "u", HoldDurationSeconds: 60}},
		{"empty user id", &pb.ReserveSeatRequest{SeatId: seatID, UserId: "", HoldDurationSeconds: 60}},
		{"blank user id", &pb.ReserveSeatRequest{SeatId: seatID, UserId: "   ", HoldDurationSeconds: 60}},
		{"user id too long", &pb.ReserveSeatRequest{SeatId: seatID, UserId: strings.Repeat("x", MaxUserIDLength+1), HoldDurationSeconds: 60}},
		{"zero duration", &pb.ReserveSeatRequest{SeatId: seatID, UserId: "u", HoldDurationSeconds: 0}},
		{"negative duration", &pb.ReserveSeatRequest{SeatId: seatID, UserId: "u", HoldDurationSeconds: -5}},
		{"duration over the cap", &pb.ReserveSeatRequest{SeatId: seatID, UserId: "u", HoldDurationSeconds: MaxHoldSeconds + 1}},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := svc.ReserveSeat(context.Background(), tc.req)
			if !errors.Is(err, ErrInvalidRequest) {
				t.Fatalf("expected ErrInvalidRequest, got %v", err)
			}
		})
	}

	if got := countAllBookings(t, database); got != 0 {
		t.Fatalf("invalid requests must not create bookings, found %d", got)
	}
}

func TestIntegration_ReleaseSeat_OnlyReleasesHeldBookings(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)
	ctx := context.Background()

	held, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "user-a", HoldDurationSeconds: 60,
	})
	if err != nil {
		t.Fatalf("reserve: %v", err)
	}
	released, err := svc.ReleaseSeat(ctx, &pb.ReleaseSeatRequest{BookingId: held.BookingId})
	if err != nil || !released.Released {
		t.Fatalf("releasing a HELD booking must succeed, got released=%v err=%v", released.GetReleased(), err)
	}

	// The cancelled hold frees the seat for someone else.
	next, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "user-b", HoldDurationSeconds: 60,
	})
	if err != nil {
		t.Fatalf("reserve after release: %v", err)
	}

	// Once confirmed, a release must be a no-op.
	if _, err := database.ExecContext(ctx,
		`UPDATE bookings SET status = 'CONFIRMED', hold_expires_at = NULL,
		        version = version + 1, updated_at = now()
		 WHERE id = $1`, next.BookingId); err != nil {
		t.Fatalf("confirm booking: %v", err)
	}
	released, err = svc.ReleaseSeat(ctx, &pb.ReleaseSeatRequest{BookingId: next.BookingId})
	if err != nil {
		t.Fatalf("release of a confirmed booking: %v", err)
	}
	if released.Released {
		t.Fatal("a CONFIRMED booking must not be releasable through hold-svc")
	}
	if got := countByStatus(t, database, seatID, "CONFIRMED"); got != 1 {
		t.Fatalf("expected the booking to stay CONFIRMED, got %d CONFIRMED rows", got)
	}
}

// ---- helpers ---------------------------------------------------------------

func countByStatus(t *testing.T, database *sql.DB, seatID int64, status string) int {
	t.Helper()
	var n int
	if err := database.QueryRowContext(context.Background(),
		`SELECT count(*) FROM bookings WHERE seat_id = $1 AND status = $2`,
		seatID, status).Scan(&n); err != nil {
		t.Fatalf("count %s bookings: %v", status, err)
	}
	return n
}

func countAllBookings(t *testing.T, database *sql.DB) int {
	t.Helper()
	var n int
	if err := database.QueryRowContext(context.Background(),
		`SELECT count(*) FROM bookings`).Scan(&n); err != nil {
		t.Fatalf("count bookings: %v", err)
	}
	return n
}
