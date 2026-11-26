package org.codealpha.gmsservice.models;

import org.codealpha.gmsservice.entities.DisbursementPaymentRequest;

import java.util.List;

/** Payment integration state of one disbursement, as shown on the disbursement page. */
public class DisbursementPaymentView {
    private boolean integrationEnabled;
    /** True when the current user may send (or re-send) a payment request now. */
    private boolean canSend;
    /** Latest first. */
    private List<DisbursementPaymentRequest> requests;
    /** For a closed disbursement: PAYMENT_GATEWAY when the payment webhook recorded it, otherwise MANUAL. Null while open. */
    private String recordedVia;

    public String getRecordedVia() {
        return recordedVia;
    }

    public void setRecordedVia(String recordedVia) {
        this.recordedVia = recordedVia;
    }

    public boolean isIntegrationEnabled() {
        return integrationEnabled;
    }

    public void setIntegrationEnabled(boolean integrationEnabled) {
        this.integrationEnabled = integrationEnabled;
    }

    public boolean isCanSend() {
        return canSend;
    }

    public void setCanSend(boolean canSend) {
        this.canSend = canSend;
    }

    public List<DisbursementPaymentRequest> getRequests() {
        return requests;
    }

    public void setRequests(List<DisbursementPaymentRequest> requests) {
        this.requests = requests;
    }
}
