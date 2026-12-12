package com.seatforge.payment.reconciliation;

import com.seatforge.payment.TestcontainersConfiguration;
import com.seatforge.payment.domain.Payment;
import com.seatforge.payment.domain.PaymentStatus;
import com.seatforge.payment.repository.PaymentRepository;
import com.seatforge.payment.service.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the booking-state SQL and the whole reconciliation flow against a real PostgreSQL.
 * The gRPC server binds an ephemeral port and the scheduler is pushed an hour out, so the tests
 * call the reconciler explicitly.
 */
@SpringBootTest(properties = {
        "seatforge.payment.grpc.port=0",
        "seatforge.reconciliation.initial-delay-ms=3600000"
})
@Import(TestcontainersConfiguration.class)
class PaymentReconciliationIntegrationTest {

    private static final AtomicLong BOOKING_IDS = new AtomicLong(1_000_000);

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentReconciler reconciler;

    @Autowired
    private BookingStateReader bookingStateReader;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void createBookingsTable() throws SQLException {
        update("""
                CREATE TABLE IF NOT EXISTS public.bookings (
                    id BIGINT PRIMARY KEY,
                    status VARCHAR(16) NOT NULL,
                    payment_authorization_id VARCHAR(64),
                    hold_expires_at TIMESTAMPTZ
                )
                """);
    }

    // ---- the booking-state reader ------------------------------------------

    @Test
    void reader_reportsALiveHold() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        insertBooking(bookingId, "HELD", null, 600);

        BookingSnapshot snapshot = bookingStateReader.find(bookingId).orElseThrow();

        assertThat(snapshot.status()).isEqualTo("HELD");
        assertThat(snapshot.holdExpired()).isFalse();
    }

    @Test
    void reader_usesTheDatabaseClockToDecideThatAHoldIsOver() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        insertBooking(bookingId, "HELD", null, -5);

        assertThat(bookingStateReader.find(bookingId).orElseThrow().holdExpired()).isTrue();
    }

    @Test
    void reader_returnsTheAuthorizationOfAConfirmedBooking() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        insertBooking(bookingId, "CONFIRMED", "auth_abc", null);

        BookingSnapshot snapshot = bookingStateReader.find(bookingId).orElseThrow();

        assertThat(snapshot.status()).isEqualTo("CONFIRMED");
        assertThat(snapshot.paymentAuthorizationId()).isEqualTo("auth_abc");
        assertThat(snapshot.holdExpired()).isFalse();
    }

    @Test
    void reader_returnsEmptyForAMissingBooking() {
        assertThat(bookingStateReader.find(BOOKING_IDS.incrementAndGet())).isEqualTo(Optional.empty());
    }

    // ---- the whole flow ----------------------------------------------------

    @Test
    void aConfirmedBookingWhoseCaptureWasMissed_isCaptured() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        Payment payment = authorize(bookingId, true);
        insertBooking(bookingId, "CONFIRMED", payment.getAuthorizationId(), null);

        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.CAPTURED);
    }

    @Test
    void anOrphanedAuthorizationOfACancelledBooking_isVoided() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        Payment payment = authorize(bookingId, true);
        insertBooking(bookingId, "CANCELLED", null, null);

        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.VOIDED);
    }

    @Test
    void anAuthorizationWhoseHoldRanOut_isVoided() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        Payment payment = authorize(bookingId, true);
        insertBooking(bookingId, "HELD", null, -60);

        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.VOIDED);
    }

    @Test
    void aLiveHold_isNotTouched() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        Payment payment = authorize(bookingId, true);
        insertBooking(bookingId, "HELD", null, 600);

        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void aPaymentInsideTheGracePeriod_isNotTouchedEvenIfItsBookingIsDead() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        Payment payment = authorize(bookingId, false);
        insertBooking(bookingId, "CANCELLED", null, null);

        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void aMissingBooking_isNotTouched() throws Exception {
        Payment payment = authorize(BOOKING_IDS.incrementAndGet(), true);

        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void aConfirmedBookingWithADifferentAuthorization_isNotTouched() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        Payment payment = authorize(bookingId, true);
        insertBooking(bookingId, "CONFIRMED", "auth_someone_else", null);

        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void runningTwice_changesNothingTheSecondTime() throws Exception {
        long bookingId = BOOKING_IDS.incrementAndGet();
        Payment payment = authorize(bookingId, true);
        insertBooking(bookingId, "CANCELLED", null, null);

        reconciler.reconcileOnce(Instant.now());
        reconciler.reconcileOnce(Instant.now());

        assertThat(statusOf(payment)).isEqualTo(PaymentStatus.VOIDED);
    }

    // ---- fixtures ----------------------------------------------------------

    private Payment authorize(long bookingId, boolean olderThanGrace) throws SQLException {
        Payment payment = paymentService.authorize(
                bookingId, "user-1", 5000L, "key-" + UUID.randomUUID());
        if (olderThanGrace) {
            update("UPDATE payment.payments SET created_at = now() - interval '1 hour' WHERE id = ?",
                    payment.getId());
        }
        return payment;
    }

    private PaymentStatus statusOf(Payment payment) {
        return paymentRepository.findByAuthorizationId(payment.getAuthorizationId())
                .orElseThrow()
                .getStatus();
    }

    private void insertBooking(long id, String status, String authorizationId, Integer holdSecondsFromNow)
            throws SQLException {
        if (holdSecondsFromNow == null) {
            update("INSERT INTO public.bookings (id, status, payment_authorization_id) VALUES (?, ?, ?)",
                    id, status, authorizationId);
        } else {
            update("""
                    INSERT INTO public.bookings (id, status, payment_authorization_id, hold_expires_at)
                    VALUES (?, ?, ?, now() + (? * interval '1 second'))
                    """, id, status, authorizationId, holdSecondsFromNow);
        }
    }

    private void update(String sql, Object... parameters) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        }
    }
}