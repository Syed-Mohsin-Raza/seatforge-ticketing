//go:build integration

package hold

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/Syed-Mohsin-Raza/seatforge-ticketing/backend/hold-svc/internal/db"
	"github.com/Syed-Mohsin-Raza/seatforge-ticketing/backend/hold-svc/internal/pb"
)

// These tests run against a real PostgreSQL. Each test gets its own throwaway
// database, created from booking-api's real Flyway migration files, so the
// schema under test is the schema that ships. Run with:
//
//	DATABASE_URL=... go test -race -count=1 -tags integration -run TestIntegration -v ./internal/hold/

func TestIntegration_ReserveSeat_ConcurrentSingleSeat_ExactlyOneWinner(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)

	const workers = 50
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	var (
		mu         sync.Mutex
		wins       int
		rejected   int
		unexpected []string
		wg         sync.WaitGroup
	)
	start := make(chan struct{})

	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func(userID string) {
			defer wg.Done()
			<-start
			_, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
				SeatId:              seatID,
				UserId:              userID,
				HoldDurationSeconds: 60,
			})

			mu.Lock()
			defer mu.Unlock()
			switch {
			case err == nil:
				wins++
			case errors.Is(err, ErrSeatAlreadyHeld):
				rejected++
			default:
				unexpected = append(unexpected, err.Error())
			}
		}(fmt.Sprintf("user-%d", i))
	}

	close(start)
	wg.Wait()

	if len(unexpected) > 0 {
		t.Fatalf("losers must fail with ErrSeatAlreadyHeld; got %d other errors, first: %s",
			len(unexpected), unexpected[0])
	}
	if wins != 1 {
		t.Fatalf("expected exactly 1 winner, got %d", wins)
	}
	if rejected != workers-1 {
		t.Fatalf("expected %d rejections, got %d", workers-1, rejected)
	}

	var held, total int
	err := database.QueryRowContext(context.Background(),
		`SELECT count(*) FILTER (WHERE status = 'HELD'), count(*) FROM bookings WHERE seat_id = $1`,
		seatID).Scan(&held, &total)
	if err != nil {
		t.Fatalf("verify rows: %v", err)
	}
	if held != 1 || total != 1 {
		t.Fatalf("expected 1 HELD row and 1 row in total, got held=%d total=%d", held, total)
	}
}

func TestIntegration_ReserveSeat_ConfirmedSeatIsRejected(t *testing.T) {
	database := newTestDB(t)
	seatID := seedSeat(t, database)
	svc := NewService(database)
	ctx := context.Background()

	resp, err := svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "owner", HoldDurationSeconds: 60,
	})
	if err != nil {
		t.Fatalf("first reserve: %v", err)
	}

	if _, err := database.ExecContext(ctx,
		`UPDATE bookings SET status = 'CONFIRMED', hold_expires_at = NULL,
		        version = version + 1, updated_at = now()
		 WHERE id = $1`, resp.BookingId); err != nil {
		t.Fatalf("confirm booking: %v", err)
	}

	_, err = svc.ReserveSeat(ctx, &pb.ReserveSeatRequest{
		SeatId: seatID, UserId: "someone-else", HoldDurationSeconds: 60,
	})
	if !errors.Is(err, ErrSeatAlreadyBooked) {
		t.Fatalf("expected ErrSeatAlreadyBooked, got %v", err)
	}
}

func TestIntegration_ReserveSeat_UnknownSeat(t *testing.T) {
	database := newTestDB(t)
	svc := NewService(database)

	_, err := svc.ReserveSeat(context.Background(), &pb.ReserveSeatRequest{
		SeatId: 999_999_999, UserId: "u", HoldDurationSeconds: 60,
	})
	if !errors.Is(err, ErrSeatNotFound) {
		t.Fatalf("expected ErrSeatNotFound, got %v", err)
	}
}

// ---- helpers ---------------------------------------------------------------

// newTestDB creates an isolated database on the server named by DATABASE_URL,
// applies booking-api's migrations to it, and drops it when the test ends.
func newTestDB(t *testing.T) *sql.DB {
	t.Helper()

	baseURL := os.Getenv("DATABASE_URL")
	if baseURL == "" {
		t.Fatal("DATABASE_URL is not set: integration tests must not skip silently. " +
			"Start the compose postgres and export DATABASE_URL.")
	}

	ctx := context.Background()
	admin, err := db.Open(ctx, baseURL)
	if err != nil {
		t.Fatalf("open admin connection: %v", err)
	}

	name := fmt.Sprintf("seatforge_it_%d", time.Now().UnixNano())
	if _, err := admin.ExecContext(ctx, "CREATE DATABASE "+name); err != nil {
		admin.Close()
		t.Fatalf("create database %s: %v", name, err)
	}
	// Cleanups run last-in-first-out: the test database closes before the drop.
	t.Cleanup(func() {
		_, _ = admin.ExecContext(context.Background(), "DROP DATABASE IF EXISTS "+name+" WITH (FORCE)")
		admin.Close()
	})

	testURL, err := urlForDatabase(baseURL, name)
	if err != nil {
		t.Fatalf("build test database url: %v", err)
	}
	database, err := db.Open(ctx, testURL)
	if err != nil {
		t.Fatalf("open test database: %v", err)
	}
	t.Cleanup(func() { database.Close() })

	applyMigrations(t, database)
	return database
}

func urlForDatabase(raw, name string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return "", err
	}
	u.Path = "/" + name
	u.RawPath = ""
	return u.String(), nil
}

type migration struct {
	version int
	path    string
}

// applyMigrations runs booking-api's Flyway files (V<number>__name.sql) in version order.
// Statements are split on ';', which is safe for the current plain-DDL files but would
// break on dollar-quoted function bodies.
func applyMigrations(t *testing.T, database *sql.DB) {
	t.Helper()

	dir := filepath.Join("..", "..", "..", "booking-api", "src", "main", "resources", "db", "migration")
	paths, err := filepath.Glob(filepath.Join(dir, "V*__*.sql"))
	if err != nil {
		t.Fatalf("glob migrations: %v", err)
	}
	if len(paths) == 0 {
		t.Fatalf("no migrations found in %s (run the test from backend/hold-svc)", dir)
	}

	migrations := make([]migration, 0, len(paths))
	for _, p := range paths {
		prefix := strings.SplitN(strings.TrimPrefix(filepath.Base(p), "V"), "__", 2)[0]
		version, err := strconv.Atoi(prefix)
		if err != nil {
			t.Fatalf("parse migration version from %s: %v", p, err)
		}
		migrations = append(migrations, migration{version: version, path: p})
	}
	sort.Slice(migrations, func(i, j int) bool { return migrations[i].version < migrations[j].version })

	for _, m := range migrations {
		script, err := os.ReadFile(m.path)
		if err != nil {
			t.Fatalf("read %s: %v", m.path, err)
		}
		for _, stmt := range splitStatements(string(script)) {
			if _, err := database.ExecContext(context.Background(), stmt); err != nil {
				t.Fatalf("apply %s: %v\nstatement:\n%s", filepath.Base(m.path), err, stmt)
			}
		}
	}
}

func splitStatements(script string) []string {
	// Drop whole-line comments first so a ';' inside a comment cannot split a statement.
	var lines []string
	for _, line := range strings.Split(script, "\n") {
		if strings.HasPrefix(strings.TrimSpace(line), "--") {
			continue
		}
		lines = append(lines, line)
	}

	var statements []string
	for _, chunk := range strings.Split(strings.Join(lines, "\n"), ";") {
		if stmt := strings.TrimSpace(chunk); stmt != "" {
			statements = append(statements, stmt)
		}
	}
	return statements
}

func seedSeat(t *testing.T, database *sql.DB) int64 {
	t.Helper()
	ctx := context.Background()

	var eventID int64
	if err := database.QueryRowContext(ctx,
		`INSERT INTO events (name, venue, starts_at)
		 VALUES ('Integration Test', 'Test Arena', now() + interval '30 days')
		 RETURNING id`).Scan(&eventID); err != nil {
		t.Fatalf("seed event: %v", err)
	}

	var seatID int64
	if err := database.QueryRowContext(ctx,
		`INSERT INTO seats (event_id, section, row_label, seat_number, price_cents)
		 VALUES ($1, 'A', '1', 1, 5000)
		 RETURNING id`, eventID).Scan(&seatID); err != nil {
		t.Fatalf("seed seat: %v", err)
	}
	return seatID
}
