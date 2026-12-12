package com.seatforge.payment.reconciliation;

import com.seatforge.payment.domain.Payment;
import com.seatforge.payment.domain.PaymentStatus;
import com.seatforge.payment.repository.PaymentRepository;
import com.seatforge.payment.service.PaymentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Releases or completes payments whose booking flow did not finish (ADR-0003).
 *
 * A payment is only touched when it is AUTHORIZED, older than the grace period, and the
 * booking state gives a definite answer. Anything ambiguous is logged for a human.
 * Assumes a single running instance.
 */
@Component
@ConditionalOnProperty(name = "seatforge.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
public class PaymentReconciler {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciler.class);

    private final PaymentRepository paymentRepository;
    private final BookingStateReader bookingStateReader;
    private final PaymentService paymentService;
    private final Duration grace;
    private final int batchSize;
    private final int maxPerRun;

    public PaymentReconciler(
            PaymentRepository paymentRepository,
            BookingStateReader bookingStateReader,
            PaymentService paymentService,
            @Value("${seatforge.reconciliation.grace-seconds:300}") long graceSeconds,
            @Value("${seatforge.reconciliation.batch-size:50}") int batchSize,
            @Value("${seatforge.reconciliation.max-per-run:1000}") int maxPerRun) {
        if (batchSize < 1 || maxPerRun < 1) {
            throw new IllegalArgumentException("batch-size and max-per-run must be at least 1");
        }
        this.paymentRepository = paymentRepository;
        this.bookingStateReader = bookingStateReader;
        this.paymentService = paymentService;
        this.grace = Duration.ofSeconds(graceSeconds);
        this.batchSize = batchSize;
        this.maxPerRun = maxPerRun;
    }

    @Scheduled(
            fixedDelayString = "${seatforge.reconciliation.interval-ms:60000}",
            initialDelayString = "${seatforge.reconciliation.initial-delay-ms:30000}")
    public void run() {
        try {
            ReconciliationReport report = reconcileOnce(Instant.now());
            if (report.needsAttention()) {
                log.info("Reconciliation finished: {}", report);
            } else {
                log.debug("Reconciliation finished: {}", report);
            }
        } catch (Exception e) {
            log.error("Reconciliation run failed: {}", e.toString());
        }
    }

    public ReconciliationReport reconcileOnce(Instant now) {
        Instant cutoff = now.minus(grace);
        int scanned = 0;
        int captured = 0;
        int voided = 0;
        int inFlight = 0;
        int needsReview = 0;
        int failed = 0;
        long afterId = 0L;

        while (scanned < maxPerRun) {
            int pageSize = Math.min(batchSize, maxPerRun - scanned);
            List<Payment> page = paymentRepository
                    .findByStatusAndCreatedAtBeforeAndIdGreaterThanOrderByIdAsc(
                            PaymentStatus.AUTHORIZED, cutoff, afterId, PageRequest.of(0, pageSize));

            for (Payment payment : page) {
                afterId = payment.getId();
                scanned++;
                try {
                    ReconciliationAction action =
                            decide(payment, bookingStateReader.find(payment.getBookingId()));
                    switch (action) {
                        case CAPTURE -> {
                            log.warn("Capturing payment {} for confirmed booking {} (capture was missed)",
                                    payment.getAuthorizationId(), payment.getBookingId());
                            paymentService.capture(payment.getAuthorizationId());
                            captured++;
                        }
                        case VOID -> {
                            log.warn("Voiding orphaned authorization {} (booking {} is not confirmed)",
                                    payment.getAuthorizationId(), payment.getBookingId());
                            paymentService.voidPayment(payment.getAuthorizationId());
                            voided++;
                        }
                        case LEAVE_IN_FLIGHT -> inFlight++;
                        case NEEDS_REVIEW -> {
                            log.warn("Payment {} for booking {} needs manual review: booking state "
                                            + "does not allow a safe automatic action",
                                    payment.getAuthorizationId(), payment.getBookingId());
                            needsReview++;
                        }
                    }
                } catch (Exception e) {
                    failed++;
                    log.error("Reconciliation of payment {} failed and will be retried: {}",
                            payment.getAuthorizationId(), e.toString());
                }
            }

            if (page.size() < pageSize) {
                break;
            }
        }

        long captureFailed = paymentRepository.countByStatus(PaymentStatus.CAPTURE_FAILED);
        if (captureFailed > 0) {
            log.warn("{} payments are in CAPTURE_FAILED and need manual attention", captureFailed);
        }
        return new ReconciliationReport(
                scanned, captured, voided, inFlight, needsReview, failed, captureFailed);
    }

    static ReconciliationAction decide(Payment payment, Optional<BookingSnapshot> booking) {
        if (booking.isEmpty()) {
            return ReconciliationAction.NEEDS_REVIEW;
        }
        BookingSnapshot snapshot = booking.get();
        return switch (snapshot.status()) {
            case "CONFIRMED" -> payment.getAuthorizationId().equals(snapshot.paymentAuthorizationId())
                    ? ReconciliationAction.CAPTURE
                    : ReconciliationAction.NEEDS_REVIEW;
            case "HELD" -> snapshot.holdExpired()
                    ? ReconciliationAction.VOID
                    : ReconciliationAction.LEAVE_IN_FLIGHT;
            case "EXPIRED", "CANCELLED" -> ReconciliationAction.VOID;
            default -> ReconciliationAction.NEEDS_REVIEW;
        };
    }
}