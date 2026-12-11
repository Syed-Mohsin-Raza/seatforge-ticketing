package com.seatforge.booking.repository;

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

/** Verifies the guarded HELD -> CONFIRMED statement against a real PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BookingConfirmQueryIntegrationTest {

    private static final String OWNER = "11111111-1111-1111-1111-111111111111";
    private static final String STRANGER = "22222222-2222-2222-2222-222222222222";

    private record BookingRow(String status, String authorizationId, long version, boolean holdCleared) {}

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private DataSource dataSource;

    @Test
    void confirmsALiveHoldExactlyOnce() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);

        assertThat(bookingRepository.confirmIfStillHeld(bookingId, OWNER, "auth_1")).isEqualTo(1);
        assertThat(bookingRepository.confirmIfStillHeld(bookingId, OWNER, "auth_2")).isZero();

        BookingRow row = readBooking(bookingId);
        assertThat(row.status()).isEqualTo("CONFIRMED");
        assertThat(row.authorizationId()).isEqualTo("auth_1");
        assertThat(row.version()).isEqualTo(1);
        assertThat(row.holdCleared()).isTrue();
    }

    @Test
    void rejectsAnExpiredHoldUsingTheDatabaseClock() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", -1);

        assertThat(bookingRepository.confirmIfStillHeld(bookingId, OWNER, "auth_1")).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("HELD");
    }

    @Test
    void rejectsAnotherUsersBooking() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);

        assertThat(bookingRepository.confirmIfStillHeld(bookingId, STRANGER, "auth_1")).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("HELD");
    }

    @Test
    void rejectsABookingThatIsNoLongerHeld() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "CANCELLED", 600);

        assertThat(bookingRepository.confirmIfStillHeld(bookingId, OWNER, "auth_1")).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("CANCELLED");
    }

    @Test
    void concurrentConfirmsOfOneBooking_exactlyOneUpdatesTheRow() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);
        int contenders = 8;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                final String authorizationId = "auth_" + i;
                futures.add(pool.submit(() -> {
                    go.await();
                    return bookingRepository.confirmIfStillHeld(bookingId, OWNER, authorizationId);
                }));
            }
            go.countDown();

            int updatedRows = 0;
            for (Future<Integer> future : futures) {
                updatedRows += future.get(30, TimeUnit.SECONDS);
            }
            assertThat(updatedRows).as("exactly one contender updates the row").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        BookingRow row = readBooking(bookingId);
        assertThat(row.status()).isEqualTo("CONFIRMED");
        assertThat(row.version()).isEqualTo(1);
    }

    // ---- JDBC fixtures ---------------------------------------------------

    private long createSeat() throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            long eventId;
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO events (name, venue, starts_at)
                    VALUES (?, 'Test Arena', now() + interval '30 days') RETURNING id
                    """)) {
                ps.setString(1, "Confirm query " + UUID.randomUUID());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    eventId = rs.getLong(1);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO seats (event_id, section, row_label, seat_number, price_cents)
                    VALUES (?, 'A', '1', 1, 5000) RETURNING id
                    """)) {
                ps.setLong(1, eventId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1) * 1_000_000_000L + eventId;
                }
            }
        }
    }

    private long insertBooking(long seatAndEvent, String userId, String status, int holdSecondsFromNow)
            throws SQLException {
        long seatId = seatAndEvent / 1_000_000_000L;
        long eventId = seatAndEvent % 1_000_000_000L;
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     INSERT INTO bookings (event_id, seat_id, user_id, status, hold_expires_at)
                     VALUES (?, ?, ?, ?, now() + (? * interval '1 second')) RETURNING id
                     """)) {
            ps.setLong(1, eventId);
            ps.setLong(2, seatId);
            ps.setString(3, userId);
            ps.setString(4, status);
            ps.setInt(5, holdSecondsFromNow);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private BookingRow readBooking(long bookingId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT status, payment_authorization_id, version, hold_expires_at IS NULL
                     FROM bookings WHERE id = ?
                     """)) {
            ps.setLong(1, bookingId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new BookingRow(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getBoolean(4));
            }
        }
    }
}