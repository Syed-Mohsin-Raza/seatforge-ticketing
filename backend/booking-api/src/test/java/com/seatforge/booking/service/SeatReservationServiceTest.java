package com.seatforge.booking.service;

import com.seatforge.booking.domain.Booking;
import com.seatforge.booking.domain.BookingStatus;
import com.seatforge.booking.domain.Event;
import com.seatforge.booking.domain.Seat;
import com.seatforge.booking.event.BookingConfirmedEvent;
import com.seatforge.booking.event.NotificationPublisher;
import com.seatforge.booking.grpc.HoldServiceClient;
import com.seatforge.booking.grpc.PaymentServiceClient;
import com.seatforge.booking.repository.BookingRepository;
import com.seatforge.booking.repository.SeatRepository;
import com.seatforge.booking.service.exceptions.DependencyUnavailableException;
import com.seatforge.booking.service.exceptions.PaymentRequiredException;
import com.seatforge.payment.v1.AuthorizeResponse;
import com.seatforge.booking.service.BookingMetrics;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import com.seatforge.booking.event.BookingCancelledEvent;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SeatReservationServiceTest {

    private static final UUID USER = UUID.randomUUID();
    private static final String USER_ID = USER.toString();
    private static final long BOOKING_ID = 42L;
    private static final long SEAT_ID = 11L;
    private static final String AUTH_ID = "auth_1";

    private final BookingRepository bookingRepository = mock(BookingRepository.class);
    private final SeatAvailabilityCache cache = mock(SeatAvailabilityCache.class);
    private final HoldServiceClient holdClient = mock(HoldServiceClient.class);
    private final PaymentServiceClient paymentClient = mock(PaymentServiceClient.class);
    private final NotificationPublisher publisher = mock(NotificationPublisher.class);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final SeatReservationService service = new SeatReservationService(
            mock(SeatRepository.class), bookingRepository, cache, holdClient, paymentClient, publisher,
            new BookingMetrics(meters));

    private double count(String meter, String outcome) {
        return meters.counter(meter, "outcome", outcome).count();
    }

    @Test
    void metrics_aSuccessfulConfirm_isCountedOnce() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking confirmed = booking(BookingStatus.CONFIRMED, null, AUTH_ID);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(confirmed));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenReturn(authorization());
        when(bookingRepository.confirmIfStillHeld(BOOKING_ID, USER_ID, AUTH_ID)).thenReturn(1);

        service.confirmBooking(BOOKING_ID, USER);

        assertThat(count("seatforge.confirms", "confirmed")).isEqualTo(1.0);
    }

    @Test
    void metrics_aLostRaceAfterAuthorization_isCountedAsLostRace() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking expired = booking(BookingStatus.EXPIRED, null, null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(expired));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenReturn(authorization());
        when(bookingRepository.confirmIfStillHeld(BOOKING_ID, USER_ID, AUTH_ID)).thenReturn(0);

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class);

        assertThat(count("seatforge.confirms", "lost_race")).isEqualTo(1.0);
        assertThat(count("seatforge.confirms", "confirmed")).isZero();
    }

    @Test
    void metrics_aPaymentOutage_isCountedAsUnavailable() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(held));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenThrow(Status.UNAVAILABLE.asRuntimeException());

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(DependencyUnavailableException.class);

        assertThat(count("seatforge.confirms", "payment_unavailable")).isEqualTo(1.0);
    }

    @Test
    void metrics_aHoldConflict_isCounted() {
        when(holdClient.reserveSeat(anyLong(), anyString(), any(Duration.class)))
                .thenThrow(Status.ALREADY_EXISTS.asRuntimeException());

        assertThatThrownBy(() -> service.holdSeat(SEAT_ID, USER_ID, Duration.ofMinutes(10)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(count("seatforge.holds", "conflict")).isEqualTo(1.0);
    }

    @Test
    void metrics_cancellingAConfirmedBooking_isCountedAsRejected() {
        Booking confirmed = booking(BookingStatus.CONFIRMED, null, AUTH_ID);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(confirmed));

        assertThatThrownBy(() -> service.cancelBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class);

        assertThat(count("seatforge.cancels", "rejected")).isEqualTo(1.0);
    }

    // ---- confirm ---------------------------------------------------------

    @Test
    void confirm_success_capturesInvalidatesAndPublishes() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking confirmed = booking(BookingStatus.CONFIRMED, null, AUTH_ID);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(confirmed));
        when(paymentClient.authorize(BOOKING_ID, USER_ID, 5000L, "booking-42-auth"))
                .thenReturn(authorization());
        when(bookingRepository.confirmIfStillHeld(BOOKING_ID, USER_ID, AUTH_ID)).thenReturn(1);

        Booking result = service.confirmBooking(BOOKING_ID, USER);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        verify(paymentClient).capture(AUTH_ID);
        verify(cache).invalidate(7L);
        verify(publisher).publish(any(BookingConfirmedEvent.class));
        verify(paymentClient, never()).voidAuthorization(anyString());
    }

    @Test
    void confirm_lostRaceToDuplicateConfirm_returnsWinnerAndDoesNotVoid() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking alreadyConfirmed = booking(BookingStatus.CONFIRMED, null, AUTH_ID);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(alreadyConfirmed));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenReturn(authorization());
        when(bookingRepository.confirmIfStillHeld(BOOKING_ID, USER_ID, AUTH_ID)).thenReturn(0);

        Booking result = service.confirmBooking(BOOKING_ID, USER);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        verify(paymentClient, never()).voidAuthorization(anyString());
        verify(paymentClient, never()).capture(anyString());
        verify(publisher, never()).publish(any());
    }

    @Test
    void confirm_lostRaceBecauseHoldDied_voidsAuthorizationAndReportsConflict() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking expired = booking(BookingStatus.EXPIRED, null, null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(expired));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenReturn(authorization());
        when(bookingRepository.confirmIfStillHeld(BOOKING_ID, USER_ID, AUTH_ID)).thenReturn(0);

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EXPIRED");

        verify(paymentClient).voidAuthorization(AUTH_ID);
        verify(paymentClient, never()).capture(anyString());
        verify(publisher, never()).publish(any());
    }

    @Test
    void confirm_whenVoidItselfFails_stillReportsTheConflict() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking cancelled = booking(BookingStatus.CANCELLED, null, null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(cancelled));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenReturn(authorization());
        when(bookingRepository.confirmIfStillHeld(BOOKING_ID, USER_ID, AUTH_ID)).thenReturn(0);
        when(paymentClient.voidAuthorization(AUTH_ID))
                .thenThrow(Status.UNAVAILABLE.asRuntimeException());

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CANCELLED");
    }

    @Test
    void confirm_paymentDeclined_isPaymentRequiredAndNeverTouchesTheBooking() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(held));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenThrow(Status.FAILED_PRECONDITION.withDescription("declined").asRuntimeException());

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(PaymentRequiredException.class);

        verify(bookingRepository, never()).confirmIfStillHeld(any(), any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code.class, names = {"UNAVAILABLE", "DEADLINE_EXCEEDED"})
    void confirm_paymentOutage_isDependencyUnavailable(Status.Code code) {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(held));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenThrow(code.toStatus().asRuntimeException());

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(DependencyUnavailableException.class);

        verify(bookingRepository, never()).confirmIfStillHeld(any(), any(), any());
    }

    @Test
    void confirm_unexpectedPaymentError_isNeitherDeclineNorOutage() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(held));
        when(paymentClient.authorize(anyLong(), anyString(), anyLong(), anyString()))
                .thenThrow(Status.INTERNAL.withDescription("boom").asRuntimeException());

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(PaymentRequiredException.class)
                .isNotInstanceOf(DependencyUnavailableException.class)
                .hasMessage("Unexpected payment service error");
    }

    @Test
    void confirm_expiredHoldIsRejectedBeforeAnyPayment() {
        Booking expired = booking(BookingStatus.HELD, Instant.now().minusSeconds(1), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Hold has expired");

        verifyNoInteractions(paymentClient);
    }

    // ---- ownership: someone else's booking looks like a missing one --------

    @Test
    void confirm_someoneElsesBooking_looksLikeItDoesNotExist() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(held));

        assertThatThrownBy(() -> service.confirmBooking(BOOKING_ID, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Booking not found: " + BOOKING_ID);

        verifyNoInteractions(paymentClient);
    }

    @Test
    void findOwnedBooking_someoneElsesBooking_looksLikeItDoesNotExist() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(held));

        assertThatThrownBy(() -> service.findOwnedBooking(BOOKING_ID, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Booking not found: " + BOOKING_ID);
    }

    @Test
    void cancel_someoneElsesBooking_looksLikeItDoesNotExist() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(held));

        assertThatThrownBy(() -> service.cancelBooking(BOOKING_ID, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Booking not found: " + BOOKING_ID);

        verify(bookingRepository, never()).cancelIfHeld(any(), any());
    }

    // ---- cancel ------------------------------------------------------------

    @Test
    void cancel_heldBooking_updatesInvalidatesAndPublishes() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking cancelled = booking(BookingStatus.CANCELLED, null, null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(cancelled));
        when(bookingRepository.cancelIfHeld(BOOKING_ID, USER_ID)).thenReturn(1);

        Booking result = service.cancelBooking(BOOKING_ID, USER);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.CANCELLED);
        verify(cache).invalidate(7L);
        verify(publisher).publish(any(BookingCancelledEvent.class));
    }

    @Test
    void cancel_confirmedBooking_isRejectedBecauseRefundsAreNotSupported() {
        Booking confirmed = booking(BookingStatus.CONFIRMED, null, AUTH_ID);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(confirmed));

        assertThatThrownBy(() -> service.cancelBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refunds are not supported");

        verify(bookingRepository, never()).cancelIfHeld(any(), any());
        verify(publisher, never()).publish(any());
    }

    @Test
    void cancel_expiredBooking_isRejected() {
        Booking expired = booking(BookingStatus.EXPIRED, null, null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> service.cancelBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EXPIRED");

        verify(bookingRepository, never()).cancelIfHeld(any(), any());
    }

    @Test
    void cancel_alreadyCancelled_isIdempotent() {
        Booking cancelled = booking(BookingStatus.CANCELLED, null, null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID)).thenReturn(Optional.of(cancelled));

        Booking result = service.cancelBooking(BOOKING_ID, USER);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.CANCELLED);
        verify(bookingRepository, never()).cancelIfHeld(any(), any());
        verify(publisher, never()).publish(any());
    }

    @Test
    void cancel_lostRaceToConfirm_isConflict() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking confirmed = booking(BookingStatus.CONFIRMED, null, AUTH_ID);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(confirmed));
        when(bookingRepository.cancelIfHeld(BOOKING_ID, USER_ID)).thenReturn(0);

        assertThatThrownBy(() -> service.cancelBooking(BOOKING_ID, USER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refunds are not supported");

        verify(publisher, never()).publish(any());
    }

    @Test
    void cancel_lostRaceToDuplicateCancel_isIdempotent() {
        Booking held = booking(BookingStatus.HELD, Instant.now().plusSeconds(300), null);
        Booking cancelled = booking(BookingStatus.CANCELLED, null, null);
        when(bookingRepository.findByIdWithSeatAndEvent(BOOKING_ID))
                .thenReturn(Optional.of(held), Optional.of(cancelled));
        when(bookingRepository.cancelIfHeld(BOOKING_ID, USER_ID)).thenReturn(0);

        Booking result = service.cancelBooking(BOOKING_ID, USER);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.CANCELLED);
        verify(publisher, never()).publish(any());
    }

    // ---- hold ------------------------------------------------------------

    @Test
    void hold_alreadyExists_isConflict() {
        when(holdClient.reserveSeat(anyLong(), anyString(), any(Duration.class)))
                .thenThrow(Status.ALREADY_EXISTS.asRuntimeException());

        assertThatThrownBy(() -> service.holdSeat(SEAT_ID, USER_ID, Duration.ofMinutes(10)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already held");
    }

    @Test
    void hold_notFound_isNotFound() {
        when(holdClient.reserveSeat(anyLong(), anyString(), any(Duration.class)))
                .thenThrow(Status.NOT_FOUND.asRuntimeException());

        assertThatThrownBy(() -> service.holdSeat(SEAT_ID, USER_ID, Duration.ofMinutes(10)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code.class, names = {"UNAVAILABLE", "DEADLINE_EXCEEDED"})
    void hold_outage_isDependencyUnavailable(Status.Code code) {
        when(holdClient.reserveSeat(anyLong(), anyString(), any(Duration.class)))
                .thenThrow(code.toStatus().asRuntimeException());

        assertThatThrownBy(() -> service.holdSeat(SEAT_ID, USER_ID, Duration.ofMinutes(10)))
                .isInstanceOf(DependencyUnavailableException.class);
    }

    @Test
    void hold_unexpectedError_doesNotMasqueradeAsConflict() {
        when(holdClient.reserveSeat(anyLong(), anyString(), any(Duration.class)))
                .thenThrow(Status.INVALID_ARGUMENT.asRuntimeException());

        assertThatThrownBy(() -> service.holdSeat(SEAT_ID, USER_ID, Duration.ofMinutes(10)))
                .isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unexpected hold service error");
    }

    // ---- fixtures --------------------------------------------------------

    private Booking booking(BookingStatus status, Instant holdExpiresAt, String authorizationId) {
        Event event = Event.create("Concert", "Arena", Instant.now().plus(Duration.ofDays(30)));
        event.setId(7L);
        Seat seat = Seat.create(event, "A", "1", 1, 5000);
        seat.setId(SEAT_ID);

        Booking booking = Booking.hold(event, seat, USER_ID, holdExpiresAt);
        booking.setId(BOOKING_ID);
        booking.setStatus(status);
        booking.setPaymentAuthorizationId(authorizationId);
        return booking;
    }

    private AuthorizeResponse authorization() {
        return AuthorizeResponse.newBuilder()
                .setAuthorizationId(AUTH_ID)
                .setStatus("AUTHORIZED")
                .build();
    }
}