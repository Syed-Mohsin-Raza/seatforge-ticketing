package com.seatforge.booking.repository;

import com.seatforge.booking.TestcontainersConfiguration;
import com.seatforge.booking.service.BookingExpirySweeper;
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
 * Verifies the guarded HELD -> CONFIRMED / CANCELLED / EXPIRED statements and the sweeper
 * against a real PostgreSQL. The sweeper's schedule is pushed out an hour so it cannot
 * race the assertions; tests call it explicitly.
 */
@SpringBootTest(properties = "seatforge.sweeper.initial-delay-ms=3600000")
@Import(TestcontainersConfiguration.class)
class BookingGuardedUpdatesIntegrationTest {

    private static final String OWNER = "11111111-1111-1111-1111-111111111111";
    private static final String STRANGER = "22222222-2222-2222-2222-222222222222";

    private record SeatRef(long seatId, long eventId) {}

    private record BookingRow(String status, String authorizationId, long version, boolean holdCleared) {}

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private BookingExpirySweeper sweeper;

    @Autowired
    private DataSource dataSource;

    // ---- confirm -----------------------------------------------------------

    @Test
    void confirm_aLiveHold_exactlyOnce() throws Exception {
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
    void confirm_rejectsAnExpiredHold_usingTheDatabaseClock() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", -1);

        assertThat(bookingRepository.confirmIfStillHeld(bookingId, OWNER, "auth_1")).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("HELD");
    }

    @Test
    void confirm_rejectsAnotherUsersBooking() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);

        assertThat(bookingRepository.confirmIfStillHeld(bookingId, STRANGER, "auth_1")).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("HELD");
    }

    @Test
    void confirm_rejectsABookingThatIsNoLongerHeld() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "CANCELLED", 600);

        assertThat(bookingRepository.confirmIfStillHeld(bookingId, OWNER, "auth_1")).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("CANCELLED");
    }

    @Test
    void confirm_concurrentConfirmsOfOneBooking_exactlyOneUpdatesTheRow() throws Exception {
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
            assertThat(sum(futures)).as("exactly one contender updates the row").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        BookingRow row = readBooking(bookingId);
        assertThat(row.status()).isEqualTo("CONFIRMED");
        assertThat(row.version()).isEqualTo(1);
    }

    // ---- cancel ------------------------------------------------------------

    @Test
    void cancel_aHeldBooking_exactlyOnce() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);

        assertThat(bookingRepository.cancelIfHeld(bookingId, OWNER)).isEqualTo(1);
        assertThat(bookingRepository.cancelIfHeld(bookingId, OWNER)).isZero();

        BookingRow row = readBooking(bookingId);
        assertThat(row.status()).isEqualTo("CANCELLED");
        assertThat(row.version()).isEqualTo(1);
    }

    @Test
    void cancel_neverTouchesAConfirmedBooking() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "CONFIRMED", 600);

        assertThat(bookingRepository.cancelIfHeld(bookingId, OWNER)).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("CONFIRMED");
    }

    @Test
    void cancel_rejectsAnotherUsersBooking() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);

        assertThat(bookingRepository.cancelIfHeld(bookingId, STRANGER)).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("HELD");
    }

    @Test
    void confirmAndCancelRacing_exactlyOneWins() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);
        int each = 4;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(each * 2);
        int confirmed;
        int cancelled;
        try {
            List<Future<Integer>> confirms = new ArrayList<>();
            List<Future<Integer>> cancels = new ArrayList<>();
            for (int i = 0; i < each; i++) {
                final String authorizationId = "auth_" + i;
                confirms.add(pool.submit(() -> {
                    go.await();
                    return bookingRepository.confirmIfStillHeld(bookingId, OWNER, authorizationId);
                }));
                cancels.add(pool.submit(() -> {
                    go.await();
                    return bookingRepository.cancelIfHeld(bookingId, OWNER);
                }));
            }
            go.countDown();
            confirmed = sum(confirms);
            cancelled = sum(cancels);
        } finally {
            pool.shutdownNow();
        }

        assertThat(confirmed + cancelled).as("a booking cannot be both confirmed and cancelled").isEqualTo(1);
        assertThat(readBooking(bookingId).status()).isEqualTo(confirmed == 1 ? "CONFIRMED" : "CANCELLED");
    }

    // ---- expire ------------------------------------------------------------

    @Test
    void expire_aDeadHold() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", -5);

        assertThat(bookingRepository.expireIfStillExpired(bookingId)).isEqualTo(1);
        assertThat(bookingRepository.expireIfStillExpired(bookingId)).isZero();

        BookingRow row = readBooking(bookingId);
        assertThat(row.status()).isEqualTo("EXPIRED");
        assertThat(row.version()).isEqualTo(1);
    }

    @Test
    void expire_leavesALiveHoldAlone() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "HELD", 600);

        assertThat(bookingRepository.expireIfStillExpired(bookingId)).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("HELD");
    }

    @Test
    void expire_neverTouchesAConfirmedBooking() throws Exception {
        long bookingId = insertBooking(createSeat(), OWNER, "CONFIRMED", -5);

        assertThat(bookingRepository.expireIfStillExpired(bookingId)).isZero();
        assertThat(readBooking(bookingId).status()).isEqualTo("CONFIRMED");
    }

    @Test
    void sweeper_expiresDeadHoldsAndLeavesEverythingElseAlone() throws Exception {
        long dead1 = insertBooking(createSeat(), OWNER, "HELD", -5);
        long dead2 = insertBooking(createSeat(), STRANGER, "HELD", -5);
        long live = insertBooking(createSeat(), OWNER, "HELD", 600);
        long confirmed = insertBooking(createSeat(), OWNER, "CONFIRMED", -5);

        sweeper.expireStaleHolds();

        assertThat(readBooking(dead1).status()).isEqualTo("EXPIRED");
        assertThat(readBooking(dead2).status()).isEqualTo("EXPIRED");
        assertThat(readBooking(live).status()).isEqualTo("HELD");
        assertThat(readBooking(confirmed).status()).isEqualTo("CONFIRMED");
    }

    // ---- fixtures ----------------------------------------------------------

    private static int sum(List<Future<Integer>> futures) throws Exception {
        int total = 0;
        for (Future<Integer> future : futures) {
            total += future.get(30, TimeUnit.SECONDS);
        }
        return total;
    }

    private SeatRef createSeat() throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            long eventId;
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO events (name, venue, starts_at)
                    VALUES (?, 'Test Arena', now() + interval '30 days') RETURNING id
                    """)) {
                ps.setString(1, "Guarded updates " + UUID.randomUUID());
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
                    return new SeatRef(rs.getLong(1), eventId);
                }
            }
        }
    }

    private long insertBooking(SeatRef seat, String userId, String status, int holdSecondsFromNow)
            throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     INSERT INTO bookings (event_id, seat_id, user_id, status, hold_expires_at)
                     VALUES (?, ?, ?, ?, now() + (? * interval '1 second')) RETURNING id
                     """)) {
            ps.setLong(1, seat.eventId());
            ps.setLong(2, seat.seatId());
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