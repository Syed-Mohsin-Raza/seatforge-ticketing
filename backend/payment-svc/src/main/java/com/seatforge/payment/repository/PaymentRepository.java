package com.seatforge.payment.repository;

import com.seatforge.payment.domain.Payment;
import com.seatforge.payment.domain.PaymentStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

    Optional<Payment> findByIdempotencyKey(String idempotencyKey);

    Optional<Payment> findByAuthorizationId(String authorizationId);

    Optional<Payment> findByBookingId(Long bookingId);

    /** Keyset page of payments in a status created before the cutoff, in id order. */
    List<Payment> findByStatusAndCreatedAtBeforeAndIdGreaterThanOrderByIdAsc(
            PaymentStatus status, Instant cutoff, Long afterId, Pageable pageable);

    long countByStatus(PaymentStatus status);
}