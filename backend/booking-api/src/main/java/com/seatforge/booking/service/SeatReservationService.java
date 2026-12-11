package com.seatforge.booking.service;

import com.seatforge.booking.domain.Booking;
import com.seatforge.booking.domain.BookingStatus;
import com.seatforge.booking.event.BookingCancelledEvent;
import com.seatforge.booking.event.BookingConfirmedEvent;
import com.seatforge.booking.event.BookingHeldEvent;
import com.seatforge.booking.event.NotificationPublisher;
import com.seatforge.booking.grpc.HoldServiceClient;
import com.seatforge.booking.grpc.PaymentServiceClient;
import com.seatforge.booking.repository.BookingRepository;
import com.seatforge.booking.repository.SeatRepository;
import com.seatforge.booking.service.exceptions.DependencyUnavailableException;
import com.seatforge.booking.service.exceptions.PaymentRequiredException;
import com.seatforge.hold.v1.ReserveSeatResponse;
import com.seatforge.payment.v1.AuthorizeResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class SeatReservationService {

    private static final Logger log = LoggerFactory.getLogger(SeatReservationService.class);

    private static final String CONFIRMED_NOT_CANCELLABLE =
            "Confirmed bookings cannot be cancelled yet because refunds are not supported";

    private final SeatRepository seatRepository;
    private final BookingRepository bookingRepository;
    private final SeatAvailabilityCache cache;
    private final HoldServiceClient holdServiceClient;
    private final PaymentServiceClient paymentServiceClient;
    private final NotificationPublisher notificationPublisher;

    public SeatReservationService(SeatRepository seatRepository,
                                  BookingRepository bookingRepository,
                                  SeatAvailabilityCache cache,
                                  HoldServiceClient holdServiceClient,
                                  PaymentServiceClient paymentServiceClient,
                                  NotificationPublisher notificationPublisher) {
        this.seatRepository = seatRepository;
        this.bookingRepository = bookingRepository;
        this.cache = cache;
        this.holdServiceClient = holdServiceClient;
        this.paymentServiceClient = paymentServiceClient;
        this.notificationPublisher = notificationPublisher;
    }

    public Booking holdSeat(Long seatId, String userId, Duration holdDuration) {
        ReserveSeatResponse grpcResp;
        try {
            grpcResp = holdServiceClient.reserveSeat(seatId, userId, holdDuration);
        } catch (StatusRuntimeException e) {
            throw mapHoldFailure(seatId, e);
        }

        Booking saved = bookingRepository.findById(grpcResp.getBookingId())
                .orElseThrow(() -> new IllegalStateException(
                        "Booking not found after gRPC call: " + grpcResp.getBookingId()));

        cache.invalidate(saved.getEvent().getId());
        cache.invalidateSummary(saved.getEvent().getId());
        notificationPublisher.publish(new BookingHeldEvent(
                UUID.randomUUID(),
                Instant.now(),
                saved.getId(),
                saved.getSeat().getId(),
                saved.getEvent().getId(),
                saved.getUserId(),
                saved.getHoldExpiresAt()));
        return saved;
    }

    /**
     * Confirms a held booking.
     * Flow:
     *   1. Fast-fail checks: ownership, status, and an expiry pre-check (avoids charging
     *      for a hold that is clearly dead).
     *   2. Authorize payment via payment-svc (outside any DB transaction).
     *   3. Atomic transition: a single guarded UPDATE moves HELD to CONFIRMED only if the
     *      hold is still live according to the database clock. Its row count decides the outcome.
     *   4. If the guard failed after payment was authorized, either a duplicate confirm
     *      already won (return its result, do NOT void: both calls share one authorization),
     *      or the booking is dead, so the authorization is voided best-effort.
     *   5. Capture payment (best-effort), invalidate caches, publish the event.
     * Idempotency: an already CONFIRMED booking is returned as is, and the payment
     * idempotency key is deterministic ("booking-{id}-auth").
     */
    public Booking confirmBooking(Long bookingId, UUID authenticatedUserId) {
        String userId = authenticatedUserId.toString();
        Booking booking = loadOwnedBooking(bookingId, authenticatedUserId);

        if (booking.getStatus() == BookingStatus.CONFIRMED) {
            log.info("Confirm idempotent hit for booking {}", bookingId);
            return booking;
        }

        if (booking.getStatus() != BookingStatus.HELD) {
            throw new IllegalStateException(
                    "Only HELD bookings can be confirmed, current status: " + booking.getStatus());
        }

        if (booking.getHoldExpiresAt() != null
                && Instant.now().isAfter(booking.getHoldExpiresAt())) {
            throw new IllegalStateException("Hold has expired");
        }

        long amountCents = booking.getSeat().getPriceCents();
        AuthorizeResponse auth = authorizePayment(
                bookingId, userId, amountCents, "booking-" + bookingId + "-auth");

        int updated = bookingRepository.confirmIfStillHeld(
                bookingId, userId, auth.getAuthorizationId());
        if (updated == 0) {
            return resolveLostConfirmRace(bookingId, userId, auth.getAuthorizationId());
        }

        Booking saved = bookingRepository.findByIdWithSeatAndEvent(bookingId)
                .orElseThrow(() -> new IllegalStateException(
                        "Booking disappeared after confirm: " + bookingId));

        try {
            paymentServiceClient.capture(auth.getAuthorizationId());
        } catch (Exception e) {
            log.error("Capture failed for booking {} auth={}: {}",
                    bookingId, auth.getAuthorizationId(), e.getMessage(), e);
        }

        Long eventId = saved.getEvent().getId();
        cache.invalidate(eventId);
        cache.invalidateSummary(eventId);
        notificationPublisher.publish(new BookingConfirmedEvent(
                UUID.randomUUID(),
                Instant.now(),
                saved.getId(),
                saved.getSeat().getId(),
                saved.getEvent().getId(),
                saved.getUserId(),
                saved.getPaymentAuthorizationId()));
        return saved;
    }

    /**
     * Cancels a HELD booking with a single guarded UPDATE, so a cancel cannot race a confirm
     * or an expiry. CONFIRMED bookings cannot be cancelled until refunds exist. Cancelling an
     * already CANCELLED booking is idempotent.
     */
    public Booking cancelBooking(Long bookingId, UUID authenticatedUserId) {
        String userId = authenticatedUserId.toString();
        Booking booking = loadOwnedBooking(bookingId, authenticatedUserId);

        if (booking.getStatus() == BookingStatus.CANCELLED) {
            log.info("Cancel idempotent hit for booking {}", bookingId);
            return booking;
        }
        ensureCancellable(booking.getStatus());

        int updated = bookingRepository.cancelIfHeld(bookingId, userId);
        Booking current = bookingRepository.findByIdWithSeatAndEvent(bookingId)
                .orElseThrow(() -> notFound(bookingId));

        if (updated == 0) {
            if (current.getStatus() == BookingStatus.CANCELLED) {
                log.info("Concurrent cancel for booking {} already completed", bookingId);
                return current;
            }
            ensureCancellable(current.getStatus());
            throw new IllegalStateException("Booking could not be cancelled, please retry");
        }

        Long eventId = current.getEvent().getId();
        cache.invalidate(eventId);
        cache.invalidateSummary(eventId);
        notificationPublisher.publish(new BookingCancelledEvent(
                UUID.randomUUID(),
                Instant.now(),
                current.getId(),
                current.getSeat().getId(),
                current.getEvent().getId(),
                current.getUserId()));
        return current;
    }

    @Transactional(readOnly = true)
    public Booking findOwnedBooking(Long bookingId, UUID authenticatedUserId) {
        return loadOwnedBooking(bookingId, authenticatedUserId);
    }

    // ---- helpers ----------------------------------------------------------

    /**
     * Loads a booking the caller owns. Someone else's booking is reported exactly like a
     * missing one, so booking IDs cannot be probed for existence.
     */
    private Booking loadOwnedBooking(Long bookingId, UUID authenticatedUserId) {
        Booking booking = bookingRepository.findByIdWithSeatAndEvent(bookingId)
                .orElseThrow(() -> notFound(bookingId));
        if (!booking.getUserId().equals(authenticatedUserId.toString())) {
            throw notFound(bookingId);
        }
        return booking;
    }

    private static IllegalArgumentException notFound(Long bookingId) {
        return new IllegalArgumentException("Booking not found: " + bookingId);
    }

    private static void ensureCancellable(BookingStatus status) {
        if (status == BookingStatus.CONFIRMED) {
            throw new IllegalStateException(CONFIRMED_NOT_CANCELLABLE);
        }
        if (status != BookingStatus.HELD) {
            throw new IllegalStateException("Booking cannot be cancelled from status: " + status);
        }
    }

    private AuthorizeResponse authorizePayment(long bookingId, String userId,
                                               long amountCents, String idempotencyKey) {
        try {
            return paymentServiceClient.authorize(bookingId, userId, amountCents, idempotencyKey);
        } catch (StatusRuntimeException e) {
            Status.Code code = e.getStatus().getCode();
            log.warn("Authorize failed for booking {}: {} {}",
                    bookingId, code, e.getStatus().getDescription());
            throw switch (code) {
                case FAILED_PRECONDITION ->
                        new PaymentRequiredException("Payment authorization was declined", e);
                case UNAVAILABLE, DEADLINE_EXCEEDED ->
                        new DependencyUnavailableException(
                                "Payment service is unavailable; retry the confirmation", e);
                default -> new RuntimeException("Unexpected payment service error", e);
            };
        }
    }

    private Booking resolveLostConfirmRace(Long bookingId, String userId, String authorizationId) {
        Booking current = bookingRepository.findByIdWithSeatAndEvent(bookingId)
                .orElseThrow(() -> notFound(bookingId));

        boolean confirmedByThisAuthorization =
                current.getStatus() == BookingStatus.CONFIRMED
                        && current.getUserId().equals(userId)
                        && authorizationId.equals(current.getPaymentAuthorizationId());
        if (confirmedByThisAuthorization) {
            // A concurrent duplicate confirm won. Both calls share one authorization,
            // so it must NOT be voided here.
            log.info("Concurrent confirm for booking {} already completed", bookingId);
            return current;
        }

        voidAuthorizationBestEffort(bookingId, authorizationId);
        throw new IllegalStateException(current.getStatus() == BookingStatus.HELD
                ? "Hold has expired"
                : "Booking can no longer be confirmed, current status: " + current.getStatus());
    }

    private void voidAuthorizationBestEffort(Long bookingId, String authorizationId) {
        try {
            paymentServiceClient.voidAuthorization(authorizationId);
            log.info("Voided authorization {} for booking {}", authorizationId, bookingId);
        } catch (Exception e) {
            log.error("Could not void authorization {} for booking {}; "
                            + "a reconciliation job must release it: {}",
                    authorizationId, bookingId, e.getMessage(), e);
        }
    }

    private RuntimeException mapHoldFailure(Long seatId, StatusRuntimeException e) {
        Status.Code code = e.getStatus().getCode();
        return switch (code) {
            case ALREADY_EXISTS ->
                    new IllegalStateException("Seat already held or confirmed: " + seatId);
            case NOT_FOUND ->
                    new IllegalArgumentException("Seat not found: " + seatId);
            case UNAVAILABLE, DEADLINE_EXCEEDED -> {
                log.warn("Hold service unavailable for seat {}: {}", seatId, code);
                yield new DependencyUnavailableException(
                        "Hold service is unavailable; retry shortly", e);
            }
            default -> {
                log.error("Unexpected hold service error for seat {}: {} {}",
                        seatId, code, e.getStatus().getDescription());
                yield new RuntimeException("Unexpected hold service error", e);
            }
        };
    }
}