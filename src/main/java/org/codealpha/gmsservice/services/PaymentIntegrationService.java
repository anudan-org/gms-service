package org.codealpha.gmsservice.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.codealpha.gmsservice.constants.AppConfiguration;
import org.codealpha.gmsservice.entities.*;
import org.codealpha.gmsservice.exceptions.WorkflowActionNotAllowedException;
import org.codealpha.gmsservice.models.DisbursementPaymentView;
import org.codealpha.gmsservice.models.PaymentIntegrationSettings;
import org.codealpha.gmsservice.repositories.DisbursementPaymentRequestRepository;
import org.codealpha.gmsservice.repositories.OrgConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.util.*;

/**
 * Optional, per-tenant integration that sends approved disbursements to an external payment system.
 * The webhook side (payment status callbacks) is in PaymentWebhookService.
 */
@Service
public class PaymentIntegrationService {

    public static final String WEBHOOK_PATH = "/integrations/payments/webhook";
    private static final String ACTIVE = "ACTIVE";
    private static final String CLOSED = "CLOSED";
    private static final String DISBURSEMENT = "DISBURSEMENT";
    private static final Logger logger = LoggerFactory.getLogger(PaymentIntegrationService.class);

    /** Published inside the approving transaction; the request is sent only after that transaction commits. */
    public record PaymentRequestCreatedEvent(Long paymentRequestId) {
    }

    @Autowired
    private DisbursementPaymentRequestRepository paymentRequestRepository;
    @Autowired
    private AppConfigService appConfigService;
    @Autowired
    private OrgConfigRepository orgConfigRepository;
    @Autowired
    private DisbursementService disbursementService;
    @Autowired
    private UserService userService;
    @Autowired
    private NotificationsService notificationsService;
    @Autowired
    private CommonEmailService commonEmailService;
    @Autowired
    private ReleaseService releaseService;
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @Value("${gms.integration.webhook-base-url:http://localhost:8080}")
    private String webhookBaseUrl;

    private final RestClient restClient;

    public PaymentIntegrationService() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(5_000);
        requestFactory.setReadTimeout(15_000);
        this.restClient = RestClient.builder().requestFactory(requestFactory).build();
    }

    // --- Settings ---

    public PaymentIntegrationSettings getSettings(Long granterId) {
        PaymentIntegrationSettings settings = new PaymentIntegrationSettings();
        settings.setEnabled(Boolean.parseBoolean(configValue(granterId, AppConfiguration.DISBURSEMENT_PAYMENT_INTEGRATION_ENABLED)));
        settings.setApiUrl(configValue(granterId, AppConfiguration.DISBURSEMENT_PAYMENT_API_URL));
        String roleId = configValue(granterId, AppConfiguration.DISBURSEMENT_PAYMENT_WEBHOOK_ROLE);
        settings.setWebhookRoleId(roleId.isBlank() ? null : Long.valueOf(roleId.trim()));
        settings.setWebhookUrl(webhookUrl());
        return settings;
    }

    @Transactional
    public PaymentIntegrationSettings saveSettings(Long granterId, PaymentIntegrationSettings settings) {
        String apiUrl = settings.getApiUrl() == null ? "" : settings.getApiUrl().trim();
        if (settings.isEnabled() && !apiUrl.matches("(?i)^https?://\\S+$")) {
            throw new WorkflowActionNotAllowedException("A valid http(s) Payment API URL is required to enable the integration.");
        }
        saveOrgConfig(granterId, AppConfiguration.DISBURSEMENT_PAYMENT_INTEGRATION_ENABLED, String.valueOf(settings.isEnabled()));
        saveOrgConfig(granterId, AppConfiguration.DISBURSEMENT_PAYMENT_API_URL, apiUrl);
        saveOrgConfig(granterId, AppConfiguration.DISBURSEMENT_PAYMENT_WEBHOOK_ROLE,
                settings.getWebhookRoleId() == null ? "" : String.valueOf(settings.getWebhookRoleId()));
        return getSettings(granterId);
    }

    public String webhookUrl() {
        return webhookBaseUrl.replaceAll("/+$", "") + WEBHOOK_PATH;
    }

    private String configValue(Long granterId, AppConfiguration config) {
        AppConfig value = appConfigService.getAppConfigForGranterOrg(granterId, config);
        return value == null || value.getConfigValue() == null ? "" : value.getConfigValue();
    }

    private void saveOrgConfig(Long granterId, AppConfiguration config, String value) {
        OrgConfig orgConfig = orgConfigRepository.findFirstByGranterIdAndConfigName(granterId, config.name());
        if (orgConfig == null) {
            AppConfig defaults = appConfigService.getAppConfigForGranterOrg(granterId, config);
            orgConfig = new OrgConfig();
            orgConfig.setGranterId(granterId);
            orgConfig.setConfigName(config.name());
            orgConfig.setConfigurable(false);
            orgConfig.setDescription(defaults == null ? null : defaults.getDescription());
        }
        orgConfig.setConfigValue(value);
        orgConfigRepository.save(orgConfig);
    }

    // --- Workflow hooks (called by DisbursementWorkflowService inside the move transaction) ---

    /**
     * Rejects sending a disbursement back from the approved (ACTIVE) state while the payment system may still
     * pay it. Closing it (manual recording) stays allowed; a late PAID callback then only updates the request.
     */
    public void checkCanLeaveActive(Disbursement disbursement, WorkflowStatus toStatus) {
        if (!ACTIVE.equalsIgnoreCase(disbursement.getStatus().getInternalStatus())
                || ACTIVE.equalsIgnoreCase(toStatus.getInternalStatus())
                || CLOSED.equalsIgnoreCase(toStatus.getInternalStatus())) {
            return;
        }
        latestRequest(disbursement.getId())
                .filter(r -> r.getStatus() == PaymentRequestStatus.PENDING || r.getStatus() == PaymentRequestStatus.SUBMITTED)
                .ifPresent(r -> {
                    throw new WorkflowActionNotAllowedException("A payment request for this disbursement is in progress"
                            + (r.getExternalReference() != null ? " (ref " + r.getExternalReference() + ")" : "")
                            + ". It can be sent back only after the payment system reports the payment as failed.");
                });
    }

    /** After a move: create a request on approval, or cancel one that can no longer be sent. */
    public void onDisbursementMoved(Disbursement disbursement, String fromInternalStatus, WorkflowStatus toStatus,
                                    Long actorUserId) {
        String toInternal = toStatus.getInternalStatus();
        if (ACTIVE.equalsIgnoreCase(toInternal) && !ACTIVE.equalsIgnoreCase(fromInternalStatus)) {
            createRequestIfEnabled(disbursement, actorUserId);
        } else if (ACTIVE.equalsIgnoreCase(fromInternalStatus) && !ACTIVE.equalsIgnoreCase(toInternal)) {
            // SUBMITTED stays open on a manual close: the payment may still complete and is then recorded as paid.
            latestRequest(disbursement.getId())
                    .filter(r -> r.getStatus() == PaymentRequestStatus.PENDING
                            || r.getStatus() == PaymentRequestStatus.SUBMIT_FAILED)
                    .ifPresent(r -> {
                        r.setStatus(PaymentRequestStatus.CANCELLED);
                        r.setFailureReason("Disbursement moved to " + toStatus.getName() + " before the request was accepted.");
                        r.setUpdatedAt(new Date());
                        paymentRequestRepository.save(r);
                    });
        }
    }

    private void createRequestIfEnabled(Disbursement disbursement, Long actorUserId) {
        if (disbursement.isGranteeEntry()) {
            return;
        }
        Long granterId = disbursement.getGrant().getGrantorOrganization().getId();
        PaymentIntegrationSettings settings = getSettings(granterId);
        if (!settings.isEnabled()) {
            return;
        }
        if (settings.getApiUrl() == null || settings.getApiUrl().isBlank()) {
            logger.warn("Payment integration enabled for granter {} but no API URL is configured; disbursement {} not sent",
                    granterId, disbursement.getId());
            return;
        }
        DisbursementPaymentRequest request = new DisbursementPaymentRequest();
        request.setRequestUid(UUID.randomUUID().toString());
        request.setDisbursementId(disbursement.getId());
        request.setGranterId(granterId);
        request.setAmount(disbursement.getRequestedAmount() == null ? 0d : disbursement.getRequestedAmount());
        request.setEndpointUrl(settings.getApiUrl());
        request.setStatus(PaymentRequestStatus.PENDING);
        request.setAttempts(0);
        request.setInitiatedBy(actorUserId);
        request.setCreatedAt(new Date());
        request.setUpdatedAt(new Date());
        request = paymentRequestRepository.save(request);
        eventPublisher.publishEvent(new PaymentRequestCreatedEvent(request.getId()));
    }

    // --- Sending ---

    @Async("threadPoolTaskExecutor")
    @TransactionalEventListener
    public void onPaymentRequestCreated(PaymentRequestCreatedEvent event) {
        submit(event.paymentRequestId());
    }

    /** Sends a PENDING request to the payment system. Runs outside any transaction (HTTP call). */
    public void submit(Long paymentRequestId) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        String[] prepared = tx.execute(status -> {
            DisbursementPaymentRequest request = paymentRequestRepository.findById(paymentRequestId).orElse(null);
            if (request == null || request.getStatus() != PaymentRequestStatus.PENDING) {
                return null;
            }
            String payload = buildPayload(request);
            request.setRequestPayload(payload);
            request.setAttempts(request.getAttempts() == null ? 1 : request.getAttempts() + 1);
            request.setUpdatedAt(new Date());
            paymentRequestRepository.save(request);
            return new String[] { request.getEndpointUrl(), payload };
        });
        if (prepared == null) {
            return;
        }

        String responseBody = null;
        String error = null;
        try {
            responseBody = restClient.post()
                    .uri(prepared[0])
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(prepared[1])
                    .retrieve()
                    .body(String.class);
        } catch (Exception e) {
            error = e.getMessage();
            logger.warn("Payment request {} could not be submitted: {}", paymentRequestId, error);
        }

        final String response = responseBody;
        final String failure = error;
        tx.executeWithoutResult(status -> {
            DisbursementPaymentRequest request = paymentRequestRepository.findById(paymentRequestId).orElseThrow();
            request.setResponsePayload(response);
            request.setUpdatedAt(new Date());
            if (request.getStatus() != PaymentRequestStatus.PENDING) {
                // Cancelled (or completed by an early webhook) while the call was in flight.
                paymentRequestRepository.save(request);
                return;
            }
            if (failure == null) {
                request.setStatus(PaymentRequestStatus.SUBMITTED);
                request.setSubmittedAt(new Date());
                request.setFailureReason(null);
                request.setExternalReference(readExternalReference(response));
                paymentRequestRepository.save(request);
            } else {
                request.setStatus(PaymentRequestStatus.SUBMIT_FAILED);
                request.setFailureReason(failure);
                paymentRequestRepository.save(request);
                notifyActiveOwner(disbursementService.getDisbursementById(request.getDisbursementId()),
                        "Payment request could not be sent",
                        "The payment request could not be sent to the payment system: " + failure
                                + ". Retry it from the disbursement, or record the disbursement manually.");
            }
        });
    }

    private String buildPayload(DisbursementPaymentRequest request) {
        Disbursement disbursement = disbursementService.getDisbursementById(request.getDisbursementId());
        Grant grant = disbursement.getGrant();
        Map<String, Object> grantInfo = new LinkedHashMap<>();
        grantInfo.put("id", grant.getId());
        grantInfo.put("referenceNo", grant.getReferenceNo());
        grantInfo.put("name", grant.getName());
        Map<String, Object> payee = new LinkedHashMap<>();
        payee.put("organizationName", grant.getOrganization() == null ? null : grant.getOrganization().getName());
        User approver = request.getInitiatedBy() == null ? null : userService.getUserById(request.getInitiatedBy());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", request.getRequestUid());
        payload.put("tenantCode", grant.getGrantorOrganization().getCode());
        payload.put("disbursementId", disbursement.getId());
        payload.put("grant", grantInfo);
        payload.put("payee", payee);
        payload.put("amount", request.getAmount());
        payload.put("currency", "INR");
        payload.put("reason", disbursement.getReason());
        payload.put("approvedBy", approver == null ? null : approver.getEmailId());
        payload.put("callbackUrl", webhookUrl());
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to build payment request payload", e);
        }
    }

    private String readExternalReference(String response) {
        if (response == null || response.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(response);
            return node.hasNonNull("externalReference") ? node.get("externalReference").asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    // --- Disbursement page ---

    public DisbursementPaymentView getPaymentView(Disbursement disbursement, Long userId) {
        DisbursementPaymentView view = new DisbursementPaymentView();
        view.setIntegrationEnabled(getSettings(disbursement.getGrant().getGrantorOrganization().getId()).isEnabled());
        view.setRequests(paymentRequestRepository.findByDisbursementIdOrderByCreatedAtDesc(disbursement.getId()));
        view.setCanSend(canSend(disbursement, userId, view));
        view.setRecordedVia(recordedVia(disbursement, view.getRequests()));
        return view;
    }

    /**
     * How a closed disbursement was recorded. The webhook records and closes in one step and leaves no
     * failure reason on that PAID request; a PAID request that arrived after a manual close carries
     * "already recorded manually" in failureReason.
     */
    private static String recordedVia(Disbursement disbursement, List<DisbursementPaymentRequest> requests) {
        if (!CLOSED.equalsIgnoreCase(disbursement.getStatus().getInternalStatus())) {
            return null;
        }
        boolean byGateway = requests.stream()
                .anyMatch(r -> r.getStatus() == PaymentRequestStatus.PAID && r.getFailureReason() == null);
        return byGateway ? "PAYMENT_GATEWAY" : "MANUAL";
    }

    /** Sends a payment request again (after a failure), or for the first time if the integration was enabled after approval. */
    @Transactional
    public void resend(Disbursement disbursement, Long userId) {
        DisbursementPaymentView view = new DisbursementPaymentView();
        view.setIntegrationEnabled(getSettings(disbursement.getGrant().getGrantorOrganization().getId()).isEnabled());
        view.setRequests(paymentRequestRepository.findByDisbursementIdOrderByCreatedAtDesc(disbursement.getId()));
        if (!canSend(disbursement, userId, view)) {
            throw new WorkflowActionNotAllowedException("A payment request cannot be sent for this disbursement now.");
        }
        DisbursementPaymentRequest latest = view.getRequests().isEmpty() ? null : view.getRequests().get(0);
        if (latest != null && latest.getStatus() == PaymentRequestStatus.SUBMIT_FAILED) {
            // Nothing reached the payment system: retry the same request (same requestId).
            latest.setStatus(PaymentRequestStatus.PENDING);
            latest.setFailureReason(null);
            latest.setEndpointUrl(getSettings(latest.getGranterId()).getApiUrl());
            latest.setUpdatedAt(new Date());
            paymentRequestRepository.save(latest);
            eventPublisher.publishEvent(new PaymentRequestCreatedEvent(latest.getId()));
        } else {
            createRequestIfEnabled(disbursement, userId);
        }
    }

    private boolean canSend(Disbursement disbursement, Long userId, DisbursementPaymentView view) {
        if (!view.isIntegrationEnabled() || disbursement.isGranteeEntry()
                || !ACTIVE.equalsIgnoreCase(disbursement.getStatus().getInternalStatus())) {
            return false;
        }
        User owner = activeOwner(disbursement);
        if (owner == null || owner.getId().longValue() != userId.longValue()) {
            return false;
        }
        if (view.getRequests().isEmpty()) {
            return true;
        }
        PaymentRequestStatus latest = view.getRequests().get(0).getStatus();
        return latest == PaymentRequestStatus.SUBMIT_FAILED || latest == PaymentRequestStatus.FAILED
                || latest == PaymentRequestStatus.CANCELLED;
    }

    public Optional<DisbursementPaymentRequest> latestRequest(Long disbursementId) {
        return paymentRequestRepository.findFirstByDisbursementIdOrderByCreatedAtDesc(disbursementId);
    }

    // --- Notifications ---

    /** Owner of the disbursement's current state (the person who would record it manually). */
    public User activeOwner(Disbursement disbursement) {
        return disbursementService.getDisbursementAssignments(disbursement).stream()
                .filter(a -> a.getStateId().longValue() == disbursement.getStatus().getId().longValue())
                .filter(a -> a.getOwner() != null && a.getOwner() != 0)
                .findFirst()
                .map(a -> userService.getUserById(a.getOwner()))
                .orElse(null);
    }

    public void notifyActiveOwner(Disbursement disbursement, String title, String message) {
        User owner = activeOwner(disbursement);
        if (owner == null || owner.isDeleted()) {
            return;
        }
        Grant grant = disbursement.getGrant();
        String subject = title + " - " + grant.getName();
        String body = "<p>" + message + "</p><p>Grant: <strong>" + grant.getName() + "</strong>"
                + (grant.getReferenceNo() != null ? " (" + grant.getReferenceNo() + ")" : "")
                + "<br/>Requested amount: " + disbursement.getRequestedAmount() + "</p>";
        notificationsService.saveNotification(new String[] { subject, body }, owner.getId(), disbursement.getId(), DISBURSEMENT);
        AppConfig footer = appConfigService.getAppConfigForGranterOrg(grant.getGrantorOrganization().getId(),
                AppConfiguration.PLATFORM_EMAIL_FOOTER);
        commonEmailService.sendMail(new String[] { owner.getEmailId() }, new String[0], subject, body,
                new String[] { footer == null ? "" : footer.getConfigValue()
                        .replace("%RELEASE_VERSION%", releaseService.getCurrentRelease().getVersion())
                        .replace("%TENANT%", grant.getGrantorOrganization().getName()) });
    }
}
