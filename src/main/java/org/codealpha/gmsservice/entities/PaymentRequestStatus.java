package org.codealpha.gmsservice.entities;

/**
 * Life cycle of a disbursement payment request sent to an external payment system.
 * PAID, FAILED and CANCELLED are terminal; a retry after FAILED creates a new request.
 */
public enum PaymentRequestStatus {
    PENDING, SUBMITTED, SUBMIT_FAILED, PAID, FAILED, CANCELLED;

    public boolean isTerminal() {
        return this == PAID || this == FAILED || this == CANCELLED;
    }
}
