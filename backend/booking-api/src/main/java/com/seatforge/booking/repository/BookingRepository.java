package com.seatforge.booking.repository;

import com.seatforge.booking.domain.Booking;
import com.seatforge.booking.domain.BookingStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BookingRepository extends JpaRepository<Booking, Long> {

    Optional<Booking> findBySeatIdAndStatus(Long seatId, BookingStatus status);

    // Unused since the sweeper switched to findExpiredHoldRefs; safe to delete later.
    List<Booking> findByStatusAndHoldExpiresAtBefore(BookingStatus status, Instant cutoff);

    @Query("""
    SELECT b.seat.id, b.status
    FROM Booking b
    WHERE b.seat.id IN :seatIds
      AND b.status IN ('HELD', 'CONFIRMED')
      AND b.id = (SELECT MAX(b2.id) FROM Booking b2
                  WHERE b2.seat.id = b.seat.id
                    AND b2.status IN ('HELD', 'CONFIRMED'))
    """)
    List<Object[]> findLatestActiveStatuses(@Param("seatIds") List<Long> seatIds);

    @Query("SELECT b FROM Booking b JOIN FETCH b.seat JOIN FETCH b.event WHERE b.id = :id")
    Optional<Booking> findByIdWithSeatAndEvent(@Param("id") Long id);

    /** Candidate holds for the sweeper: rows of {bookingId, eventId}. Not authoritative: see expireIfStillExpired. */
    @Query("SELECT b.id, b.event.id FROM Booking b WHERE b.status = :status AND b.holdExpiresAt < :cutoff")
    List<Object[]> findExpiredHoldRefs(@Param("status") BookingStatus status,
                                       @Param("cutoff") Instant cutoff);

    /**
     * Atomically moves a booking from HELD to CONFIRMED, but only if it still belongs to
     * the user and its hold has not expired according to the DATABASE clock.
     *
     * @return 1 if confirmed, 0 if the guard failed
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE bookings
               SET status = 'CONFIRMED',
                   hold_expires_at = NULL,
                   payment_authorization_id = :authorizationId,
                   version = version + 1,
                   updated_at = clock_timestamp()
             WHERE id = :id
               AND user_id = :userId
               AND status = 'HELD'
               AND hold_expires_at > clock_timestamp()
            """, nativeQuery = true)
    int confirmIfStillHeld(@Param("id") Long id,
                           @Param("userId") String userId,
                           @Param("authorizationId") String authorizationId);

    /**
     * Atomically cancels a HELD booking owned by the user. Confirmed bookings are never
     * touched: cancelling them needs a refund path that does not exist yet.
     *
     * @return 1 if cancelled, 0 if the guard failed
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE bookings
               SET status = 'CANCELLED',
                   version = version + 1,
                   updated_at = clock_timestamp()
             WHERE id = :id
               AND user_id = :userId
               AND status = 'HELD'
            """, nativeQuery = true)
    int cancelIfHeld(@Param("id") Long id, @Param("userId") String userId);

    /**
     * Expires one HELD booking, but only if its hold is really over according to the
     * DATABASE clock.
     *
     * @return 1 if expired, 0 if the guard failed (already confirmed, cancelled, or still live)
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE bookings
               SET status = 'EXPIRED',
                   version = version + 1,
                   updated_at = clock_timestamp()
             WHERE id = :id
               AND status = 'HELD'
               AND hold_expires_at <= clock_timestamp()
            """, nativeQuery = true)
    int expireIfStillExpired(@Param("id") Long id);
}