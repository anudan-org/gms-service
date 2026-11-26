package org.codealpha.gmsservice.security.webhook;

import org.codealpha.gmsservice.entities.*;
import org.codealpha.gmsservice.models.PaymentIntegrationSettings;
import org.codealpha.gmsservice.services.OrganizationService;
import org.codealpha.gmsservice.services.PaymentIntegrationService;
import org.codealpha.gmsservice.services.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BasicAuthWebhookAuthenticatorTest {

    private static final long FINANCE_ROLE = 83L;

    @Mock
    private OrganizationService organizationService;
    @Mock
    private UserService userService;
    @Mock
    private PaymentIntegrationService paymentIntegrationService;
    @Mock
    private PasswordEncoder passwordEncoder;
    @InjectMocks
    private BasicAuthWebhookAuthenticator authenticator;

    private Granter org;
    private User user;

    @BeforeEach
    void setUp() {
        org = new Granter();
        org.setId(11L);
        org.setOrganizationType("GRANTER");
        org.setCode("DEMO2");
        when(organizationService.findOrganizationByTenantCode("DEMO2")).thenReturn(org);

        user = new User();
        user.setId(500L);
        user.setEmailId("finance@demo2.org");
        user.setPassword("hash");
        user.setActive(true);
        user.setDeleted(false);
        user.setUserRoles(List.of(userRole(FINANCE_ROLE)));
        when(userService.getUserByEmailAndOrg("finance@demo2.org", org)).thenReturn(user);
        when(passwordEncoder.matches("secret", "hash")).thenReturn(true);

        PaymentIntegrationSettings settings = new PaymentIntegrationSettings();
        settings.setWebhookRoleId(FINANCE_ROLE);
        when(paymentIntegrationService.getSettings(11L)).thenReturn(settings);
    }

    private static UserRole userRole(long roleId) {
        Role role = new Role();
        role.setId(roleId);
        UserRole userRole = new UserRole();
        userRole.setRole(role);
        return userRole;
    }

    private static MockHttpServletRequest call(String tenant, String username, String password) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (tenant != null) {
            request.addHeader("X-TENANT-CODE", tenant);
        }
        if (username != null) {
            request.addHeader("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8)));
        }
        return request;
    }

    private HttpStatus rejection(MockHttpServletRequest request) {
        return assertThrows(WebhookAuthenticationException.class,
                () -> authenticator.authenticate(request, new byte[0])).getStatus();
    }

    @Test
    void financeUserOfTenantIsAccepted() {
        WebhookPrincipal principal = authenticator.authenticate(call("DEMO2", "finance@demo2.org", "secret"), new byte[0]);

        assertEquals(11L, principal.granterId());
        assertEquals(500L, principal.userId());
    }

    @Test
    void wrongPasswordIsUnauthorized() {
        assertEquals(HttpStatus.UNAUTHORIZED, rejection(call("DEMO2", "finance@demo2.org", "wrong")));
    }

    @Test
    void missingCredentialsOrTenantIsUnauthorized() {
        assertEquals(HttpStatus.UNAUTHORIZED, rejection(call("DEMO2", null, null)));
        assertEquals(HttpStatus.UNAUTHORIZED, rejection(call(null, "finance@demo2.org", "secret")));
    }

    @Test
    void unknownTenantIsUnauthorized() {
        assertEquals(HttpStatus.UNAUTHORIZED, rejection(call("OTHER", "finance@demo2.org", "secret")));
    }

    @Test
    void deletedUserIsUnauthorized() {
        user.setDeleted(true);
        assertEquals(HttpStatus.UNAUTHORIZED, rejection(call("DEMO2", "finance@demo2.org", "secret")));
    }

    @Test
    void userWithoutConfiguredRoleIsForbidden() {
        user.setUserRoles(List.of(userRole(10L)));
        assertEquals(HttpStatus.FORBIDDEN, rejection(call("DEMO2", "finance@demo2.org", "secret")));
    }

    @Test
    void noRoleConfiguredRejectsEveryone() {
        when(paymentIntegrationService.getSettings(11L)).thenReturn(new PaymentIntegrationSettings());
        assertEquals(HttpStatus.FORBIDDEN, rejection(call("DEMO2", "finance@demo2.org", "secret")));
    }
}
