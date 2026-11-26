package org.codealpha.gmsservice.security.webhook;

/** Who made an authenticated webhook call: the tenant and the user the action is attributed to. */
public record WebhookPrincipal(Long granterId, String tenantCode, Long userId) {
}
