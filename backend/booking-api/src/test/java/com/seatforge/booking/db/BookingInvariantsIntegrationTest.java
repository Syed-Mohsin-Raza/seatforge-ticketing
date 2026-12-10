package com.seatforge.booking.db;

import com.seatforge.booking.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves, against a real PostgreSQL, that the schema alone prevents more than one
 * HELD and more than one CONFIRMED booking per seat under concurrent writes.
 *
 * This deliberately bypasses the application (no JPA, no gRPC): it tests the
 * last line of defence that holds even if application code has a bug.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BookingInvariantsIntegrationTest {

    private static final String UNIQUE_VIOLATION = "23505";
    // Kept below Hikari's default pool size (10) so every contender holds a connection.
    private static final int CONTENDERS = 8;

    private enum Outcome { WON, REJECTED_BY_CONSTRAINT, UNEXPECTED_ERROR }

    private record Result(Outcome outcome, String detail) {}

    private record SeatRef(long eventId, long seatId) {}

    @FunctionalInterface
    private interface Contender {
        void run(Connection connection, int index) throws SQLException;
    }

    @Autowired
    private DataSource dataSource;

    @Test
    void concurrentHolds_sameSeat_exactlyOneHeldRowSurvives() throws Exception {
        SeatRef seat = createSeat();

        List<Result> results = race(CONTENDERS,
                (c, i) -> insertHeld(c, seat, "user-" + i));

        assertExactlyOneWinner(results, "uq_active_booking_per_seat");
        assertThat(countByStatus(seat.seatId(), "HELD")).isEqualTo(1);
    }

    @Test
    void concurrentConfirms_sameSeat_exactlyOneConfirmedRowSurvives() throws Exception {
        SeatRef seat = createSeat();

        // Several non-active bookings for one seat are legal; only HELD/CONFIRMED are unique.
        List<Long> bookingIds = new ArrayList<>();
        for (int i = 0; i < CONTENDERS; i++) {
            bookingIds.add(insertBooking(seat, "user-" + i, "EXPIRED"));
        }

        List<Result> results = race(CONTENDERS,
                (c, i) -> confirmRow(c, bookingIds.get(i)));

        assertExactlyOneWinner(results, "uq_active_booking_per_seat");
        assertThat(countByStatus(seat.seatId(), "CONFIRMED")).isEqualTo(1);
    }

    @Test
    void heldAndConfirmed_sameSeat_cannotCoexist() throws Exception {
        SeatRef seat = createSeat();
        insertBooking(seat, "owner", "CONFIRMED");

        SQLException thrown = null;
        try {
            insertBooking(seat, "someone-else", "HELD");
        } catch (SQLException e) {
            thrown = e;
        }

        assertThat((Throwable) thrown).as("a HELD booking must be rejected while one is CONFIRMED").isNotNull();
        assertThat(thrown.getSQLState()).isEqualTo(UNIQUE_VIOLATION);
        assertThat(thrown.getMessage()).contains("uq_active_booking_per_seat");
    }

    // ---- race harness ----------------------------------------------------

    private List<Result> race(int contenders, Contender action) throws Exception {
        CountDownLatch ready = new CountDownLatch(contenders);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<Result>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    try (Connection connection = dataSource.getConnection()) {
                        ready.countDown();
                        go.await();
                        action.run(connection, index);
                        return new Result(Outcome.WON, "");
                    } catch (SQLException e) {
                        if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                            return new Result(Outcome.REJECTED_BY_CONSTRAINT, e.getMessage());
                        }
                        return new Result(Outcome.UNEXPECTED_ERROR, e.toString());
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS))
                    .as("every contender obtained a connection (is the pool large enough?)")
                    .isTrue();
            go.countDown();

            List<Result> results = new ArrayList<>();
            for (Future<Result> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertExactlyOneWinner(List<Result> results, String constraintName) {
        List<String> unexpected = results.stream()
                .filter(r -> r.outcome() == Outcome.UNEXPECTED_ERROR)
                .map(Result::detail)
                .toList();
        List<String> rejections = results.stream()
                .filter(r -> r.outcome() == Outcome.REJECTED_BY_CONSTRAINT)
                .map(Result::detail)
                .toList();
        long winners = results.stream().filter(r -> r.outcome() == Outcome.WON).count();

        assertThat(unexpected).as("no errors other than the unique violation").isEmpty();
        assertThat(winners).as("exactly one contender wins").isEqualTo(1);
        assertThat(rejections).as("every other contender is rejected").hasSize(results.size() - 1);
        assertThat(rejections).allSatisfy(detail -> assertThat(detail).contains(constraintName));
    }

    // ---- SQL helpers -----------------------------------------------------

    private void insertHeld(Connection connection, SeatRef seat, String userId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO bookings (event_id, seat_id, user_id, status, hold_expires_at)
                VALUES (?, ?, ?, 'HELD', now() + interval '10 minutes')
                """)) {
            ps.setLong(1, seat.eventId());
            ps.setLong(2, seat.seatId());
            ps.setString(3, userId);
            ps.executeUpdate();
        }
    }

    private void confirmRow(Connection connection, long bookingId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE bookings
                SET status = 'CONFIRMED', hold_expires_at = NULL,
                    updated_at = now(), version = version + 1
                WHERE id = ?
                """)) {
            ps.setLong(1, bookingId);
            int rows = ps.executeUpdate();
            if (rows != 1) {
                throw new SQLException("expected to update exactly 1 row but updated " + rows);
            }
        }
    }

    private SeatRef createSeat() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            long eventId = insertReturningId(connection, """
                    INSERT INTO events (name, venue, starts_at)
                    VALUES (?, 'Test Arena', now() + interval '30 days') RETURNING id
                    """, "Invariants " + UUID.randomUUID());
            long seatId = insertReturningId(connection, """
                    INSERT INTO seats (event_id, section, row_label, seat_number, price_cents)
                    VALUES (?, 'A', '1', 1, 5000) RETURNING id
                    """, eventId);
            return new SeatRef(eventId, seatId);
        }
    }

    private long insertBooking(SeatRef seat, String userId, String status) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement("""
                     INSERT INTO bookings (event_id, seat_id, user_id, status)
                     VALUES (?, ?, ?, ?) RETURNING id
                     """)) {
            ps.setLong(1, seat.eventId());
            ps.setLong(2, seat.seatId());
            ps.setString(3, userId);
            ps.setString(4, status);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long countByStatus(long seatId, String status) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT count(*) FROM bookings WHERE seat_id = ? AND status = ?")) {
            ps.setLong(1, seatId);
            ps.setString(2, status);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long insertReturningId(Connection connection, String sql, Object parameter) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setObject(1, parameter);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}