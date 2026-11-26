package org.codealpha.gmsservice.models;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Body of a payment status callback from the external payment system. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PaymentWebhookRequest {
    private String requestId;
    private String externalReference;
    /** PAID or FAILED. */
    private String status;
    private Double paidAmount;
    /** ISO-8601 instant (2026-11-24T18:35:00Z) or date (2026-11-24). */
    private String paidOn;
    private String paymentReference;
    private String message;

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getExternalReference() {
        return externalReference;
    }

    public void setExternalReference(String externalReference) {
        this.externalReference = externalReference;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Double getPaidAmount() {
        return paidAmount;
    }

    public void setPaidAmount(Double paidAmount) {
        this.paidAmount = paidAmount;
    }

    public String getPaidOn() {
        return paidOn;
    }

    public void setPaidOn(String paidOn) {
        this.paidOn = paidOn;
    }

    public String getPaymentReference() {
        return paymentReference;
    }

    public void setPaymentReference(String paymentReference) {
        this.paymentReference = paymentReference;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}
