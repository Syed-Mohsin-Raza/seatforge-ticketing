package com.seatforge.payment.reconciliation;

/**
 * What reconciliation needs to know about a booking: its status, the payment it was
 * confirmed with, and whether its hold is over according to the DATABASE clock.
 */
public record BookingSnapshot(String status, String paymentAuthorizationId, boolean holdExpired) {
}