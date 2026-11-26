package org.codealpha.gmsservice.security.webhook;

import org.springframework.http.HttpStatus;

public class WebhookAuthenticationException extends RuntimeException {
    private final HttpStatus status;

    public WebhookAuthenticationException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
