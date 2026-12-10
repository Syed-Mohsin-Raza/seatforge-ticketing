package hold

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5/pgconn"

	"github.com/Syed-Mohsin-Raza/seatforge-ticketing/backend/hold-svc/internal/pb"
)

var (
	ErrSeatNotFound      = errors.New("seat not found")
	ErrSeatAlreadyHeld   = errors.New("seat already held")
	ErrSeatAlreadyBooked = errors.New("seat already confirmed")
)

// pgUniqueViolation is PostgreSQL's SQLSTATE for unique_violation.
const pgUniqueViolation = "23505"

type Service struct {
	db *sql.DB
}

func NewService(db *sql.DB) *Service {
	return &Service{db: db}
}

// ReserveSeat creates a hold, or returns the caller's own live hold.
//
// Protocol (all inside one READ COMMITTED transaction):
//  1. Lock the seat row. Every reservation for the seat is serialised here.
//  2. Expire any stale HELD booking for the seat, using the database clock.
//  3. Look at the remaining active booking, if any:
//     CONFIRMED          -> ErrSeatAlreadyBooked
//     HELD by the caller -> return it unchanged (idempotent retry)
//     HELD by someone else -> ErrSeatAlreadyHeld
//  4. Otherwise insert a new HELD booking whose expiry is computed by the database.
//
// The partial unique index on active bookings is the last line of defence if a
// writer that does not take the seat lock ever races this code.
func (s *Service) ReserveSeat(ctx context.Context, req *pb.ReserveSeatRequest) (*pb.ReserveSeatResponse, error) {
	if err := validateReserve(req); err != nil {
		return nil, err
	}
	requestedSeat := req.GetSeatId()
	userID := req.GetUserId()
	seconds := req.GetHoldDurationSeconds()

	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelReadCommitted})
	if err != nil {
		return nil, fmt.Errorf("begin tx: %w", err)
	}
	defer tx.Rollback()

	// 1. Serialise reservations for this seat.
	var seatID, eventID int64
	err = tx.QueryRowContext(ctx,
		`SELECT id, event_id FROM seats WHERE id = $1 FOR UPDATE`,
		requestedSeat).Scan(&seatID, &eventID)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, fmt.Errorf("%w: seat_id=%d", ErrSeatNotFound, requestedSeat)
	}
	if err != nil {
		return nil, fmt.Errorf("lock seat: %w", err)
	}

	// 2. Expire stale holds. clock_timestamp() (not now()) because now() is the
	// transaction start time, which goes stale while we wait for the seat lock.
	// version is bumped so a concurrent JPA update of the old row fails its @Version check.
	if _, err := tx.ExecContext(ctx,
		`UPDATE bookings
		 SET status = 'EXPIRED', updated_at = clock_timestamp(), version = version + 1
		 WHERE seat_id = $1 AND status = 'HELD' AND hold_expires_at <= clock_timestamp()`,
		seatID); err != nil {
		return nil, fmt.Errorf("expire stale holds: %w", err)
	}

	// 3. Inspect the remaining active booking, if any.
	var (
		activeID      int64
		activeUser    string
		activeStatus  string
		activeExpires sql.NullTime
	)
	err = tx.QueryRowContext(ctx,
		`SELECT id, user_id, status, hold_expires_at
		 FROM bookings
		 WHERE seat_id = $1 AND status IN ('HELD', 'CONFIRMED')
		 LIMIT 1`,
		seatID).Scan(&activeID, &activeUser, &activeStatus, &activeExpires)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		// The seat is free: fall through to the insert.
	case err != nil:
		return nil, fmt.Errorf("check existing: %w", err)
	case activeStatus == "CONFIRMED":
		return nil, fmt.Errorf("%w: seat_id=%d", ErrSeatAlreadyBooked, seatID)
	case activeUser == userID:
		// Idempotent retry: the caller already holds this seat. Return the same
		// hold without extending it.
		if err := tx.Commit(); err != nil {
			return nil, fmt.Errorf("commit: %w", err)
		}
		var expiresMs int64
		if activeExpires.Valid {
			expiresMs = activeExpires.Time.UnixMilli()
		}
		return &pb.ReserveSeatResponse{
			BookingId:        activeID,
			Status:           "HELD",
			ExpiresAtEpochMs: expiresMs,
		}, nil
	default:
		return nil, fmt.Errorf("%w: seat_id=%d", ErrSeatAlreadyHeld, seatID)
	}

	// 4. Insert the hold; the database computes the expiry.
	var bookingID int64
	var expiresAt time.Time
	err = tx.QueryRowContext(ctx,
		`INSERT INTO bookings (event_id, seat_id, user_id, status, hold_expires_at, created_at, updated_at, version)
		 VALUES ($1, $2, $3, 'HELD', clock_timestamp() + ($4::int * interval '1 second'), now(), now(), 0)
		 RETURNING id, hold_expires_at`,
		eventID, seatID, userID, seconds).Scan(&bookingID, &expiresAt)
	if err != nil {
		var pgErr *pgconn.PgError
		if errors.As(err, &pgErr) && pgErr.Code == pgUniqueViolation {
			return nil, fmt.Errorf("%w: seat_id=%d", ErrSeatAlreadyHeld, seatID)
		}
		return nil, fmt.Errorf("insert booking: %w", err)
	}

	if err := tx.Commit(); err != nil {
		return nil, fmt.Errorf("commit: %w", err)
	}

	return &pb.ReserveSeatResponse{
		BookingId:        bookingID,
		Status:           "HELD",
		ExpiresAtEpochMs: expiresAt.UnixMilli(),
	}, nil
}

// ReleaseSeat cancels a HELD booking. CONFIRMED bookings are deliberately not
// releasable here: cancelling them needs an ownership check and a payment
// void, which belong to booking-api.
func (s *Service) ReleaseSeat(ctx context.Context, req *pb.ReleaseSeatRequest) (*pb.ReleaseSeatResponse, error) {
	if req.GetBookingId() <= 0 {
		return nil, fmt.Errorf("%w: booking_id must be positive", ErrInvalidRequest)
	}

	result, err := s.db.ExecContext(ctx,
		`UPDATE bookings
		 SET status = 'CANCELLED', updated_at = now(), version = version + 1
		 WHERE id = $1 AND status = 'HELD'`,
		req.GetBookingId())
	if err != nil {
		return nil, fmt.Errorf("release: %w", err)
	}

	rows, err := result.RowsAffected()
	if err != nil {
		return nil, fmt.Errorf("rows affected: %w", err)
	}

	return &pb.ReleaseSeatResponse{Released: rows > 0}, nil
}

func validateReserve(req *pb.ReserveSeatRequest) error {
	userID := req.GetUserId()
	switch {
	case req.GetSeatId() <= 0:
		return fmt.Errorf("%w: seat_id must be positive", ErrInvalidRequest)
	case strings.TrimSpace(userID) == "":
		return fmt.Errorf("%w: user_id is required", ErrInvalidRequest)
	case utf8.RuneCountInString(userID) > MaxUserIDLength:
		return fmt.Errorf("%w: user_id must be at most %d characters", ErrInvalidRequest, MaxUserIDLength)
	case req.GetHoldDurationSeconds() < 1 || req.GetHoldDurationSeconds() > MaxHoldSeconds:
		return fmt.Errorf("%w: hold_duration_seconds must be between 1 and %d", ErrInvalidRequest, MaxHoldSeconds)
	}
	return nil
}
