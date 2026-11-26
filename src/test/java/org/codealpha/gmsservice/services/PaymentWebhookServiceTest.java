package org.codealpha.gmsservice.services;

import org.codealpha.gmsservice.entities.*;
import org.codealpha.gmsservice.models.PaymentWebhookRequest;
import org.codealpha.gmsservice.repositories.DisbursementPaymentRequestRepository;
import org.codealpha.gmsservice.security.webhook.WebhookPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentWebhookServiceTest {

    private static final Long GRANTER = 11L;
    private static final Long FINANCE_USER = 500L;

    @Mock
    private DisbursementPaymentRequestRepository paymentRequestRepository;
    @Mock
    private DisbursementService disbursementService;
    @Mock
    private DisbursementWorkflowService disbursementWorkflowService;
    @Mock
    private PaymentIntegrationService paymentIntegrationService;
    @InjectMocks
    private PaymentWebhookService service;

    private final WebhookPrincipal principal = new WebhookPrincipal(GRANTER, "DEMO2", FINANCE_USER);
    private DisbursementPaymentRequest request;
    private Disbursement disbursement;

    @BeforeEach
    void setUp() {
        request = new DisbursementPaymentRequest();
        request.setId(1L);
        request.setRequestUid("req-1");
        request.setDisbursementId(42L);
        request.setGranterId(GRANTER);
        request.setAmount(1000d);
        request.setStatus(PaymentRequestStatus.SUBMITTED);
        request.setExternalReference("SIM-000001");

        Grant grant = new Grant();
        grant.setId(7L);
        disbursement = new Disbursement();
        disbursement.setId(42L);
        disbursement.setGrant(grant);
        disbursement.setRequestedAmount(1000d);
        disbursement.setStatus(status("ACTIVE", "Record Disbursement"));
    }

    private static WorkflowStatus status(String internal, String name) {
        WorkflowStatus status = new WorkflowStatus();
        status.setId(33L);
        status.setInternalStatus(internal);
        status.setName(name);
        return status;
    }

    private static PaymentWebhookRequest body(String status) {
        PaymentWebhookRequest body = new PaymentWebhookRequest();
        body.setRequestId("req-1");
        body.setStatus(status);
        body.setPaidAmount(1000d);
        body.setPaidOn("2026-11-25T10:00:00Z");
        body.setPaymentReference("UTR1");
        return body;
    }

    private void requestExists() {
        when(paymentRequestRepository.findByRequestUidForUpdate("req-1")).thenReturn(Optional.of(request));
    }

    @Test
    void paidOnApprovedDisbursementRecordsActualAndCloses() {
        requestExists();
        when(disbursementService.getDisbursementById(42L)).thenReturn(disbursement);
        ActualDisbursement empty = new ActualDisbursement();
        empty.setOrderPosition(3);
        when(disbursementService.getActualDisbursementsForDisbursement(disbursement)).thenReturn(new ArrayList<>(List.of(empty)));

        PaymentWebhookService.Result result = service.process(principal, body("PAID"), "{}");

        assertEquals(HttpStatus.OK, result.status());
        assertEquals(PaymentRequestStatus.PAID, request.getStatus());
        assertEquals(FINANCE_USER, request.getCompletedBy());
        assertEquals("UTR1", request.getPaymentReference());
        ArgumentCaptor<ActualDisbursement> actual = ArgumentCaptor.forClass(ActualDisbursement.class);
        verify(disbursementService).saveActualDisbursement(actual.capture());
        assertEquals(1000d, actual.getValue().getActualAmount());
        assertEquals(FINANCE_USER, actual.getValue().getCreatedBy());
        assertTrue(actual.getValue().getSaved());
        assertTrue(actual.getValue().getNote().contains("UTR1"));
        verify(disbursementWorkflowService).closeAfterPayment(eq(42L), eq(FINANCE_USER), contains("UTR1"));
    }

    @Test
    void paidAmountDifferenceIsNoted() {
        requestExists();
        when(disbursementService.getDisbursementById(42L)).thenReturn(disbursement);
        when(disbursementService.getActualDisbursementsForDisbursement(disbursement)).thenReturn(new ArrayList<>());
        when(disbursementService.createEmtptyActualDisbursement(disbursement)).thenReturn(new ActualDisbursement());
        when(disbursementService.getNewOrderPositionForActualDisbursementOfGrant(7L)).thenReturn(1);
        PaymentWebhookRequest body = body("PAID");
        body.setPaidAmount(900d);

        service.process(principal, body, "{}");

        verify(disbursementWorkflowService).closeAfterPayment(eq(42L), eq(FINANCE_USER), contains("differs from requested amount"));
        assertEquals(900d, request.getPaidAmount());
    }

    @Test
    void duplicateDeliveryIsIgnored() {
        request.setStatus(PaymentRequestStatus.PAID);
        requestExists();

        PaymentWebhookService.Result result = service.process(principal, body("PAID"), "{}");

        assertEquals(HttpStatus.OK, result.status());
        verify(disbursementWorkflowService, never()).closeAfterPayment(anyLong(), anyLong(), anyString());
        verify(disbursementService, never()).saveActualDisbursement(any());
    }

    @Test
    void paidAfterManualRecordingDoesNotRecordTwice() {
        requestExists();
        disbursement.setStatus(status("CLOSED", "Disbursed"));
        when(disbursementService.getDisbursementById(42L)).thenReturn(disbursement);

        PaymentWebhookService.Result result = service.process(principal, body("PAID"), "{}");

        assertEquals(HttpStatus.OK, result.status());
        assertEquals(PaymentRequestStatus.PAID, request.getStatus());
        assertNotNull(request.getFailureReason());
        verify(disbursementService, never()).saveActualDisbursement(any());
        verify(disbursementWorkflowService, never()).closeAfterPayment(anyLong(), anyLong(), anyString());
    }

    @Test
    void failedKeepsDisbursementOpenAndNotifiesOwner() {
        requestExists();
        when(disbursementService.getDisbursementById(42L)).thenReturn(disbursement);
        PaymentWebhookRequest body = body("FAILED");
        body.setMessage("Insufficient funds");

        PaymentWebhookService.Result result = service.process(principal, body, "{}");

        assertEquals(HttpStatus.OK, result.status());
        assertEquals(PaymentRequestStatus.FAILED, request.getStatus());
        assertEquals("Insufficient funds", request.getFailureReason());
        verify(paymentIntegrationService).notifyActiveOwner(eq(disbursement), anyString(), contains("Insufficient funds"));
        verify(disbursementWorkflowService, never()).closeAfterPayment(anyLong(), anyLong(), anyString());
    }

    @Test
    void otherTenantIsForbidden() {
        request.setGranterId(55L);
        requestExists();

        assertEquals(HttpStatus.FORBIDDEN, service.process(principal, body("PAID"), "{}").status());
        verify(paymentRequestRepository, never()).save(any());
    }

    @Test
    void unknownRequestIsNotFound() {
        when(paymentRequestRepository.findByRequestUidForUpdate("req-1")).thenReturn(Optional.empty());

        assertEquals(HttpStatus.NOT_FOUND, service.process(principal, body("PAID"), "{}").status());
    }

    @Test
    void cancelledRequestStoresPayloadOnly() {
        request.setStatus(PaymentRequestStatus.CANCELLED);
        requestExists();

        assertEquals(HttpStatus.OK, service.process(principal, body("PAID"), "{\"x\":1}").status());
        assertEquals(PaymentRequestStatus.CANCELLED, request.getStatus());
        assertEquals("{\"x\":1}", request.getWebhookPayload());
        verify(disbursementWorkflowService, never()).closeAfterPayment(anyLong(), anyLong(), anyString());
    }

    @Test
    void conflictingTerminalStatusIsRejected() {
        request.setStatus(PaymentRequestStatus.PAID);
        requestExists();

        assertEquals(HttpStatus.CONFLICT, service.process(principal, body("FAILED"), "{}").status());
        assertEquals(PaymentRequestStatus.PAID, request.getStatus());
    }

    @Test
    void invalidStatusIsBadRequest() {
        assertEquals(HttpStatus.BAD_REQUEST, service.process(principal, body("DONE"), "{}").status());
        verifyNoInteractions(paymentRequestRepository);
    }
}
