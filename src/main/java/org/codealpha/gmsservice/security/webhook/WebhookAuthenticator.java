package org.codealpha.gmsservice.security.webhook;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Authenticates an inbound payment webhook call. v1 is HTTP Basic with a tenant user
 * (BasicAuthWebhookAuthenticator); a signed-payload (HMAC) implementation can be added later
 * without changing webhook processing - which is why the raw body is passed in.
 */
public interface WebhookAuthenticator {

    /** @throws WebhookAuthenticationException with the HTTP status to return when the call is not allowed */
    WebhookPrincipal authenticate(HttpServletRequest request, byte[] rawBody);
}
