package com.seatforge.payment.reconciliation;

public record ReconciliationReport(
        int scanned,
        int captured,
        int voided,
        int inFlight,
        int needsReview,
        int failed,
        long captureFailed) {

    /** Anything beyond "payments are still in flight" is worth a log line. */
    public boolean needsAttention() {
        return captured > 0 || voided > 0 || needsReview > 0 || failed > 0 || captureFailed > 0;
    }
}