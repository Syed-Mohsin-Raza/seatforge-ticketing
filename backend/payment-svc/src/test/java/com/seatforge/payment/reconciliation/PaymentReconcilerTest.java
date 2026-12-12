package com.seatforge.payment.reconciliation;

import com.seatforge.payment.domain.Payment;
import com.seatforge.payment.domain.PaymentStatus;
import com.seatforge.payment.repository.PaymentRepository;
import com.seatforge.payment.service.PaymentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PaymentReconcilerTest {

    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final PaymentService paymentService = mock(PaymentService.class);
    private final Map<Long, BookingSnapshot> bookings = new HashMap<>();
    private final BookingStateReader reader = bookingId -> Optional.ofNullable(bookings.get(bookingId));

    private PaymentReconciler reconciler(int batchSize, int maxPerRun) {
        return new PaymentReconciler(paymentRepository, reader, paymentService, 300, batchSize, maxPerRun);
    }

    // ---- what is done for each booking state --------------------------------

    @Test
    void confirmedBookingWithTheSameAuthorization_isCaptured() {
        givenPayments(payment(1, 100));
        bookings.put(100L, new BookingSnapshot("CONFIRMED", "auth_1", false));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verify(paymentService).capture("auth_1");
        verify(paymentService, never()).voidPayment(anyString());
        assertThat(report.captured()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXPIRED", "CANCELLED"})
    void deadBooking_voidsTheAuthorization(String status) {
        givenPayments(payment(1, 100));
        bookings.put(100L, new BookingSnapshot(status, null, false));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verify(paymentService).voidPayment("auth_1");
        verify(paymentService, never()).capture(anyString());
        assertThat(report.voided()).isEqualTo(1);
    }

    @Test
    void heldBookingWhoseHoldIsOver_voidsTheAuthorization() {
        givenPayments(payment(1, 100));
        bookings.put(100L, new BookingSnapshot("HELD", null, true));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verify(paymentService).voidPayment("auth_1");
        assertThat(report.voided()).isEqualTo(1);
    }

    @Test
    void heldBookingWithALiveHold_isLeftAloneBecauseAConfirmMayBeInFlight() {
        givenPayments(payment(1, 100));
        bookings.put(100L, new BookingSnapshot("HELD", null, false));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verifyNoInteractions(paymentService);
        assertThat(report.inFlight()).isEqualTo(1);
    }

    @Test
    void confirmedBookingWithADifferentAuthorization_needsReviewAndNothingIsTouched() {
        givenPayments(payment(1, 100), payment(2, 101));
        bookings.put(100L, new BookingSnapshot("CONFIRMED", "auth_other", false));
        bookings.put(101L, new BookingSnapshot("CONFIRMED", null, false));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verifyNoInteractions(paymentService);
        assertThat(report.needsReview()).isEqualTo(2);
    }

    @Test
    void missingBooking_needsReviewAndNothingIsTouched() {
        givenPayments(payment(1, 100));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verifyNoInteractions(paymentService);
        assertThat(report.needsReview()).isEqualTo(1);
    }

    @Test
    void unknownBookingStatus_needsReview() {
        givenPayments(payment(1, 100));
        bookings.put(100L, new BookingSnapshot("SOMETHING_NEW", null, false));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verifyNoInteractions(paymentService);
        assertThat(report.needsReview()).isEqualTo(1);
    }

    // ---- robustness ---------------------------------------------------------

    @Test
    void oneFailureDoesNotStopTheOthers() {
        givenPayments(payment(1, 100), payment(2, 200));
        bookings.put(100L, new BookingSnapshot("CONFIRMED", "auth_1", false));
        bookings.put(200L, new BookingSnapshot("CANCELLED", null, false));
        when(paymentService.capture("auth_1")).thenThrow(new IllegalStateException("provider down"));

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        verify(paymentService).voidPayment("auth_2");
        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.voided()).isEqualTo(1);
        assertThat(report.captured()).isZero();
    }

    @Test
    void aFailedBookingRead_isNotTreatedAsAMissingBooking() {
        BookingStateReader brokenReader = bookingId -> {
            throw new IllegalStateException("database unavailable");
        };
        givenPayments(payment(1, 100));
        PaymentReconciler reconciler =
                new PaymentReconciler(paymentRepository, brokenReader, paymentService, 300, 10, 100);

        ReconciliationReport report = reconciler.reconcileOnce(Instant.now());

        verifyNoInteractions(paymentService);
        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.needsReview()).isZero();
    }

    @Test
    void walksEveryPage_soStuckPaymentsCannotStarveTheRest() {
        givenPayments(payment(1, 100), payment(2, 101), payment(3, 102), payment(4, 103), payment(5, 104));
        for (long bookingId = 100; bookingId <= 104; bookingId++) {
            bookings.put(bookingId, new BookingSnapshot("CANCELLED", null, false));
        }

        ReconciliationReport report = reconciler(2, 100).reconcileOnce(Instant.now());

        assertThat(report.scanned()).isEqualTo(5);
        assertThat(report.voided()).isEqualTo(5);
        verify(paymentRepository, times(3)).findByStatusAndCreatedAtBeforeAndIdGreaterThanOrderByIdAsc(
                any(), any(), anyLong(), any(Pageable.class));
    }

    @Test
    void neverProcessesMoreThanMaxPerRun() {
        givenPayments(payment(1, 100), payment(2, 101), payment(3, 102), payment(4, 103), payment(5, 104));
        for (long bookingId = 100; bookingId <= 104; bookingId++) {
            bookings.put(bookingId, new BookingSnapshot("CANCELLED", null, false));
        }

        ReconciliationReport report = reconciler(2, 3).reconcileOnce(Instant.now());

        assertThat(report.scanned()).isEqualTo(3);
        verify(paymentService).voidPayment("auth_3");
        verify(paymentService, never()).voidPayment("auth_4");
    }

    @Test
    void reportsPaymentsStuckInCaptureFailed() {
        when(paymentRepository.countByStatus(PaymentStatus.CAPTURE_FAILED)).thenReturn(2L);

        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        assertThat(report.captureFailed()).isEqualTo(2);
        assertThat(report.needsAttention()).isTrue();
        verifyNoInteractions(paymentService);
    }

    @Test
    void nothingToDo_isQuiet() {
        ReconciliationReport report = reconciler(10, 100).reconcileOnce(Instant.now());

        assertThat(report.scanned()).isZero();
        assertThat(report.needsAttention()).isFalse();
    }

    // ---- fixtures -----------------------------------------------------------

    private static Payment payment(long id, long bookingId) {
        Payment payment = Payment.authorize(
                bookingId, "user-1", 5000L, "auth_" + id, "ref", "key-" + id);
        payment.setId(id);
        return payment;
    }

    /** Emulates keyset paging over an in-memory list. */
    private void givenPayments(Payment... payments) {
        List<Payment> all = List.of(payments);
        when(paymentRepository.findByStatusAndCreatedAtBeforeAndIdGreaterThanOrderByIdAsc(
                any(), any(), anyLong(), any(Pageable.class)))
                .thenAnswer(invocation -> {
                    long afterId = invocation.getArgument(2);
                    int size = ((Pageable) invocation.getArgument(3)).getPageSize();
                    return all.stream().filter(p -> p.getId() > afterId).limit(size).toList();
                });
    }
}