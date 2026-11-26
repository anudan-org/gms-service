package org.codealpha.gmsservice.security.webhook;

import jakarta.servlet.http.HttpServletRequest;
import org.codealpha.gmsservice.entities.Organization;
import org.codealpha.gmsservice.entities.User;
import org.codealpha.gmsservice.models.PaymentIntegrationSettings;
import org.codealpha.gmsservice.services.OrganizationService;
import org.codealpha.gmsservice.services.PaymentIntegrationService;
import org.codealpha.gmsservice.services.UserService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * HTTP Basic with the credentials of a tenant user holding the role configured in the tenant's payment
 * integration settings. Tenant is taken from X-TENANT-CODE. Password checks mirror AuthProvider (the
 * normal login), without reCAPTCHA. Use over HTTPS outside localhost.
 */
@Component
public class BasicAuthWebhookAuthenticator implements WebhookAuthenticator {

    private static final String GRANTER = "GRANTER";

    @Autowired
    private OrganizationService organizationService;
    @Autowired
    private UserService userService;
    @Autowired
    private PaymentIntegrationService paymentIntegrationService;
    @Autowired
    private PasswordEncoder passwordEncoder;

    @Override
    @Transactional(readOnly = true)
    public WebhookPrincipal authenticate(HttpServletRequest request, byte[] rawBody) {
        String tenantCode = request.getHeader("X-TENANT-CODE");
        String authorization = request.getHeader("Authorization");
        if (tenantCode == null || tenantCode.isBlank() || authorization == null
                || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            throw new WebhookAuthenticationException(HttpStatus.UNAUTHORIZED, "Basic credentials and X-TENANT-CODE are required");
        }

        String username;
        String password;
        try {
            String decoded = new String(Base64.getDecoder().decode(authorization.substring(6).trim()), StandardCharsets.UTF_8);
            int separator = decoded.indexOf(':');
            if (separator < 0) {
                throw new IllegalArgumentException();
            }
            username = decoded.substring(0, separator);
            password = decoded.substring(separator + 1);
        } catch (IllegalArgumentException e) {
            throw new WebhookAuthenticationException(HttpStatus.UNAUTHORIZED, "Malformed Basic credentials");
        }

        Organization org = organizationService.findOrganizationByTenantCode(tenantCode);
        if (org == null || !GRANTER.equalsIgnoreCase(org.getOrganizationType())) {
            throw new WebhookAuthenticationException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        }
        User user = userService.getUserByEmailAndOrg(username, org);
        if (user == null || !user.isActive() || user.isDeleted() || !passwordMatches(user, username, password)) {
            throw new WebhookAuthenticationException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        }

        PaymentIntegrationSettings settings = paymentIntegrationService.getSettings(org.getId());
        Long roleId = settings.getWebhookRoleId();
        boolean hasRole = roleId != null && user.getUserRoles() != null && user.getUserRoles().stream()
                .anyMatch(ur -> ur.getRole() != null && roleId.equals(ur.getRole().getId()));
        if (!hasRole) {
            throw new WebhookAuthenticationException(HttpStatus.FORBIDDEN,
                    "User does not hold the role allowed to post payment updates");
        }
        return new WebhookPrincipal(org.getId(), tenantCode, user.getId());
    }

    private boolean passwordMatches(User user, String username, String password) {
        if (!username.equalsIgnoreCase(user.getEmailId()) || user.getPassword() == null) {
            return false;
        }
        // Same rules as AuthProvider: some legacy accounts still hold a plain password.
        return user.isPlain() ? password.equalsIgnoreCase(user.getPassword())
                : passwordEncoder.matches(password, user.getPassword());
    }
}
