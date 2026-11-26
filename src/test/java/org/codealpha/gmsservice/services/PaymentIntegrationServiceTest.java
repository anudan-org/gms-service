package org.codealpha.gmsservice.services;

import org.codealpha.gmsservice.entities.*;
import org.codealpha.gmsservice.exceptions.WorkflowActionNotAllowedException;
import org.codealpha.gmsservice.models.DisbursementPaymentView;
import org.codealpha.gmsservice.repositories.DisbursementPaymentRequestRepository;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PaymentIntegrationServiceTest {

    @Mock
    private DisbursementPaymentRequestRepository paymentRequestRepository;
    @Mock
    private AppConfigService appConfigService;
    @InjectMocks
    private PaymentIntegrationService service;

    private Disbursement disbursement;
    private DisbursementPaymentRequest latest;

    @BeforeEach
    void setUp() {
        disbursement = new Disbursement();
        disbursement.setId(42L);
        disbursement.setStatus(status("ACTIVE"));
        latest = new DisbursementPaymentRequest();
        when(paymentRequestRepository.findFirstByDisbursementIdOrderByCreatedAtDesc(42L)).thenReturn(Optional.of(latest));
    }

    private static WorkflowStatus status(String internal) {
        WorkflowStatus status = new WorkflowStatus();
        status.setInternalStatus(internal);
        status.setName(internal);
        return status;
    }

    @Test
    void sendBackIsBlockedWhilePaymentInFlight() {
        latest.setStatus(PaymentRequestStatus.SUBMITTED);
        assertThrows(WorkflowActionNotAllowedException.class,
                () -> service.checkCanLeaveActive(disbursement, status("REVIEW")));
        latest.setStatus(PaymentRequestStatus.PENDING);
        assertThrows(WorkflowActionNotAllowedException.class,
                () -> service.checkCanLeaveActive(disbursement, status("REVIEW")));
    }

    @Test
    void manualCloseIsAllowedWhilePaymentInFlight() {
        latest.setStatus(PaymentRequestStatus.SUBMITTED);
        assertDoesNotThrow(() -> service.checkCanLeaveActive(disbursement, status("CLOSED")));
    }

    @Test
    void sendBackIsAllowedAfterFailure() {
        latest.setStatus(PaymentRequestStatus.FAILED);
        assertDoesNotThrow(() -> service.checkCanLeaveActive(disbursement, status("REVIEW")));
    }

    private DisbursementPaymentView viewForClosedDisbursement(DisbursementPaymentRequest... requests) {
        ReflectionTestUtils.setField(service, "webhookBaseUrl", "http://localhost:8080");
        Granter granter = new Granter();
        granter.setId(11L);
        Grant grant = new Grant();
        grant.setGrantorOrganization(granter);
        disbursement.setGrant(grant);
        disbursement.setStatus(status("CLOSED"));
        when(paymentRequestRepository.findByDisbursementIdOrderByCreatedAtDesc(42L)).thenReturn(List.of(requests));
        return service.getPaymentView(disbursement, 1L);
    }

    @Test
    void closedByWebhookIsRecordedViaPaymentGateway() {
        latest.setStatus(PaymentRequestStatus.PAID);
        assertEquals("PAYMENT_GATEWAY", viewForClosedDisbursement(latest).getRecordedVia());
    }

    @Test
    void paymentReportedAfterManualCloseIsRecordedManually() {
        latest.setStatus(PaymentRequestStatus.PAID);
        latest.setFailureReason("Disbursement had already been recorded manually; no actual disbursement added.");
        assertEquals("MANUAL", viewForClosedDisbursement(latest).getRecordedVia());
        assertEquals("MANUAL", viewForClosedDisbursement().getRecordedVia());
    }

    @Test
    void openDisbursementHasNoRecordedVia() {
        latest.setStatus(PaymentRequestStatus.SUBMITTED);
        DisbursementPaymentView view = viewForClosedDisbursement(latest);
        disbursement.setStatus(status("ACTIVE"));
        assertNull(service.getPaymentView(disbursement, 1L).getRecordedVia());
        assertEquals("MANUAL", view.getRecordedVia());
    }

    @Test
    void manualCloseCancelsUnsentRequestButKeepsSubmittedOpen() {
        latest.setStatus(PaymentRequestStatus.PENDING);
        service.onDisbursementMoved(disbursement, "ACTIVE", status("CLOSED"), 1L);
        assertEquals(PaymentRequestStatus.CANCELLED, latest.getStatus());

        latest.setStatus(PaymentRequestStatus.SUBMITTED);
        reset(paymentRequestRepository);
        when(paymentRequestRepository.findFirstByDisbursementIdOrderByCreatedAtDesc(42L)).thenReturn(Optional.of(latest));
        service.onDisbursementMoved(disbursement, "ACTIVE", status("CLOSED"), 1L);
        assertEquals(PaymentRequestStatus.SUBMITTED, latest.getStatus());
        verify(paymentRequestRepository, never()).save(any());
    }
}
