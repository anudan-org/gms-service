package org.codealpha.gmsservice.models;

/** A tenant's disbursement payment integration settings (backed by org_config / app_config). */
public class PaymentIntegrationSettings {
    private boolean enabled;
    private String apiUrl;
    private Long webhookRoleId;
    /** Read-only: URL the payment system must call back. */
    private String webhookUrl;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getApiUrl() {
        return apiUrl;
    }

    public void setApiUrl(String apiUrl) {
        this.apiUrl = apiUrl;
    }

    public Long getWebhookRoleId() {
        return webhookRoleId;
    }

    public void setWebhookRoleId(Long webhookRoleId) {
        this.webhookRoleId = webhookRoleId;
    }

    public String getWebhookUrl() {
        return webhookUrl;
    }

    public void setWebhookUrl(String webhookUrl) {
        this.webhookUrl = webhookUrl;
    }
}
