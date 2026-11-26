package org.codealpha.gmsservice.controllers;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import org.codealpha.gmsservice.models.PaymentWebhookRequest;
import org.codealpha.gmsservice.security.webhook.WebhookAuthenticationException;
import org.codealpha.gmsservice.security.webhook.WebhookAuthenticator;
import org.codealpha.gmsservice.security.webhook.WebhookPrincipal;
import org.codealpha.gmsservice.services.PaymentWebhookService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Payment status callbacks from the external payment system (see SecurityConfig.webhookSecurityFilterChain). */
@RestController
public class PaymentWebhookController {

    private static final Logger logger = LoggerFactory.getLogger(PaymentWebhookController.class);

    @Autowired
    private WebhookAuthenticator webhookAuthenticator;
    @Autowired
    private PaymentWebhookService paymentWebhookService;
    @Autowired
    private ObjectMapper objectMapper;

    @PostMapping("/integrations/payments/webhook")
    @Operation(summary = "Payment status callback from the external payment system")
    public ResponseEntity<Map<String, Object>> paymentStatus(@RequestBody(required = false) String body,
                                                             HttpServletRequest request) {
        // Optional so an empty body gets this endpoint's 401/400 instead of the generic 500 from the controller advice.
        String rawBody = body == null ? "" : body;
        WebhookPrincipal principal;
        try {
            principal = webhookAuthenticator.authenticate(request, rawBody.getBytes(StandardCharsets.UTF_8));
        } catch (WebhookAuthenticationException e) {
            logger.warn("Payment webhook rejected: {}", e.getMessage());
            return respond(e.getStatus(), e.getMessage());
        }

        PaymentWebhookRequest update;
        try {
            update = objectMapper.readValue(rawBody, PaymentWebhookRequest.class);
        } catch (Exception e) {
            return respond(HttpStatus.BAD_REQUEST, "Body is not valid JSON");
        }

        PaymentWebhookService.Result result = paymentWebhookService.process(principal, update, rawBody);
        logger.info("Payment webhook {} for request {}: {}", update.getStatus(), update.getRequestId(), result.message());
        return respond(result.status(), result.message());
    }

    private static ResponseEntity<Map<String, Object>> respond(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("status", status.value(), "message", message));
    }
}
