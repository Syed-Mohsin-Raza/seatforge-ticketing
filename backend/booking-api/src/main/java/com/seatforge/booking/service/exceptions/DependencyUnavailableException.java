package com.seatforge.booking.service.exceptions;

/**
 * A downstream service (hold-svc, payment-svc) is unreachable or timed out.
 * The caller may retry; the outcome of the downstream call is unknown.
 */
public class DependencyUnavailableException extends RuntimeException {

    public DependencyUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}