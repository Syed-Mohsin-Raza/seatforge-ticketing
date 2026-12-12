package com.seatforge.payment.reconciliation;

public enum ReconciliationAction {
    /** The booking is confirmed with this authorization but the capture never completed. */
    CAPTURE,
    /** The booking is dead, so the authorization only holds the customer's money. */
    VOID,
    /** The booking is still HELD and live: a confirm may be in flight. */
    LEAVE_IN_FLIGHT,
    /** The data does not match any safe automatic action. A human should look. */
    NEEDS_REVIEW
}