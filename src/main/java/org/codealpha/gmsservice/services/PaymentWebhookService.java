package org.codealpha.gmsservice.services;

import org.codealpha.gmsservice.entities.*;
import org.codealpha.gmsservice.models.PaymentWebhookRequest;
import org.codealpha.gmsservice.repositories.DisbursementPaymentRequestRepository;
import org.codealpha.gmsservice.security.webhook.WebhookPrincipal;
import org.joda.time.DateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.List;

/**
 * Applies a payment status callback: on PAID records the actual disbursement and closes the
 * disbursement through the normal workflow; on FAILED leaves it for manual recording or a retry.
 * Idempotent: repeating a delivery returns the same result without side effects.
 */
@Service
public class PaymentWebhookService {

    private static final Logger logger = LoggerFactory.getLogger(PaymentWebhookService.class);
    private static final String ACTIVE = "ACTIVE";
    private static final String CLOSED = "CLOSED";

    /** HTTP status plus a short message for the caller. */
    public record Result(HttpStatus status, String message) {
    }

    @Autowired
    private DisbursementPaymentRequestRepository paymentRequestRepository;
    @Autowired
    private DisbursementService disbursementService;
    @Autowired
    private DisbursementWorkflowService disbursementWorkflowService;
    @Autowired
    private PaymentIntegrationService paymentIntegrationService;

    @Transactional
    public Result process(WebhookPrincipal principal, PaymentWebhookRequest body, String rawBody) {
        if (body.getRequestId() == null || body.getStatus() == null) {
            return new Result(HttpStatus.BAD_REQUEST, "requestId and status are required");
        }
        PaymentRequestStatus incoming;
        try {
            incoming = PaymentRequestStatus.valueOf(body.getStatus().trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            incoming = null;
        }
        if (incoming != PaymentRequestStatus.PAID && incoming != PaymentRequestStatus.FAILED) {
            return new Result(HttpStatus.BAD_REQUEST, "status must be PAID or FAILED");
        }

        DisbursementPaymentRequest request = paymentRequestRepository.findByRequestUidForUpdate(body.getRequestId())
                .orElse(null);
        if (request == null) {
            return new Result(HttpStatus.NOT_FOUND, "Unknown requestId");
        }
        if (!request.getGranterId().equals(principal.granterId())) {
            return new Result(HttpStatus.FORBIDDEN, "Payment request belongs to another tenant");
        }

        Date now = new Date();
        request.setWebhookPayload(rawBody);
        request.setUpdatedAt(now);
        if (body.getExternalReference() != null && request.getExternalReference() == null) {
            request.setExternalReference(body.getExternalReference());
        }

        if (request.getStatus() == incoming) {
            paymentRequestRepository.save(request);
            return new Result(HttpStatus.OK, "Already processed");
        }
        if (request.getStatus() == PaymentRequestStatus.CANCELLED) {
            paymentRequestRepository.save(request);
            logger.warn("Payment update {} received for cancelled request {}", incoming, request.getRequestUid());
            return new Result(HttpStatus.OK, "Request was cancelled; update stored without workflow change");
        }
        if (request.getStatus().isTerminal()) {
            paymentRequestRepository.save(request);
            return new Result(HttpStatus.CONFLICT, "Request is already " + request.getStatus());
        }

        Disbursement disbursement = disbursementService.getDisbursementById(request.getDisbursementId());
        request.setCompletedBy(principal.userId());
        request.setCompletedAt(now);

        if (incoming == PaymentRequestStatus.FAILED) {
            request.setStatus(PaymentRequestStatus.FAILED);
            request.setFailureReason(body.getMessage() == null ? "Payment failed" : body.getMessage());
            paymentRequestRepository.save(request);
            if (ACTIVE.equalsIgnoreCase(disbursement.getStatus().getInternalStatus())) {
                paymentIntegrationService.notifyActiveOwner(disbursement, "Payment failed",
                        "The payment system reported the payment as failed: " + request.getFailureReason()
                                + ". Retry the payment request, or record the disbursement manually.");
            }
            return new Result(HttpStatus.OK, "Payment failure recorded");
        }

        Double paidAmount = body.getPaidAmount() != null ? body.getPaidAmount() : request.getAmount();
        Date paidOn = parsePaidOn(body.getPaidOn(), now);
        request.setStatus(PaymentRequestStatus.PAID);
        request.setPaidAmount(paidAmount);
        request.setPaidOn(paidOn);
        request.setPaymentReference(body.getPaymentReference());
        request.setFailureReason(null);

        String internal = disbursement.getStatus().getInternalStatus();
        if (CLOSED.equalsIgnoreCase(internal)) {
            request.setFailureReason("Disbursement had already been recorded manually; no actual disbursement added.");
            paymentRequestRepository.save(request);
            return new Result(HttpStatus.OK, "Disbursement already recorded; payment stored");
        }
        if (!ACTIVE.equalsIgnoreCase(internal)) {
            request.setFailureReason("Disbursement was not awaiting recording (" + disbursement.getStatus().getName()
                    + "); payment stored without workflow change.");
            paymentRequestRepository.save(request);
            paymentIntegrationService.notifyActiveOwner(disbursement, "Payment received for a disbursement not awaiting recording",
                    "The payment system reported a payment (ref " + body.getPaymentReference()
                            + ") for this disbursement while it is in " + disbursement.getStatus().getName() + ". Please review.");
            return new Result(HttpStatus.OK, "Payment stored; disbursement not awaiting recording");
        }
        // Saved (and flushed by the next query) before the workflow move, so the move sees a PAID request.
        paymentRequestRepository.save(request);

        String note = "Paid via payment integration. Payment ref: " + nullToDash(body.getPaymentReference())
                + " (external ref: " + nullToDash(request.getExternalReference()) + ")";
        if (disbursement.getRequestedAmount() != null && Math.abs(disbursement.getRequestedAmount() - paidAmount) > 0.005) {
            note += ". Paid amount " + paidAmount + " differs from requested amount " + disbursement.getRequestedAmount();
        }
        recordActual(disbursement, principal.userId(), paidAmount, paidOn, note);
        disbursementWorkflowService.closeAfterPayment(disbursement.getId(), principal.userId(), note);
        return new Result(HttpStatus.OK, "Payment recorded and disbursement closed");
    }

    /** Fills the empty actual-disbursement row created on approval, as the Record Disbursement screen does. */
    private void recordActual(Disbursement disbursement, Long userId, Double amount, Date paidOn, String note) {
        List<ActualDisbursement> actuals = disbursementService.getActualDisbursementsForDisbursement(disbursement);
        ActualDisbursement actual = actuals == null ? null : actuals.stream()
                .filter(a -> a.getActualAmount() == null)
                .findFirst().orElse(null);
        if (actual == null) {
            actual = disbursementService.createEmtptyActualDisbursement(disbursement);
        }
        actual.setActualAmount(amount);
        actual.setDisbursementDate(paidOn);
        actual.setNote(note);
        actual.setCreatedAt(DateTime.now().toDate());
        actual.setCreatedBy(userId);
        actual.setUpdatedAt(DateTime.now().withSecondOfMinute(0).withMillisOfSecond(0).toDate());
        actual.setUpdatedBy(userId);
        if (actual.getOrderPosition() == null) {
            actual.setOrderPosition(disbursementService.getNewOrderPositionForActualDisbursementOfGrant(
                    disbursement.getGrant().getId()));
        }
        actual.setStatus(false);
        actual.setSaved(true);
        disbursementService.saveActualDisbursement(actual);
    }

    private static Date parsePaidOn(String value, Date fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Date.from(Instant.parse(value.trim()));
        } catch (DateTimeParseException e) {
            try {
                return Date.from(LocalDate.parse(value.trim()).atStartOfDay(ZoneId.systemDefault()).toInstant());
            } catch (DateTimeParseException ignored) {
                return fallback;
            }
        }
    }

    private static String nullToDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }
}
