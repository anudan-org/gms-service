package org.codealpha.gmsservice.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.codealpha.gmsservice.entities.Organization;
import org.codealpha.gmsservice.entities.User;
import org.codealpha.gmsservice.repositories.UserRepository;
import org.codealpha.gmsservice.config.MailTenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class CommonEmailServiceTenantFilterTest {

  @AfterEach
  void clearRequest() {
    RequestContextHolder.resetRequestAttributes();
  }

  private final UserRepository userRepository = mock(UserRepository.class);

  private CommonEmailService serviceWithTenants(String tenants) {
    CommonEmailService service = new CommonEmailService();
    ReflectionTestUtils.setField(service, "sendMailTenants", tenants);
    ReflectionTestUtils.setField(service, "userRepository", userRepository);
    return service;
  }

  private static User user(String orgCode, String orgType) {
    Organization org = mock(Organization.class);
    when(org.getCode()).thenReturn(orgCode);
    when(org.getOrganizationType()).thenReturn(orgType);
    User user = new User();
    user.setOrganization(org);
    return user;
  }

  @Test
  void granteeMailUnderAnudanGoesWhenARecipientIsAListedGranterUser() {
    User u1 = user("NGO1", "GRANTEE");
    when(userRepository.findByEmailId("grantee@ngo.org")).thenReturn(List.of(u1));
    User u2 = user("DEMO2", "GRANTER");
    when(userRepository.findByEmailId("pm@demo2.org")).thenReturn(List.of(u2));
    CommonEmailService service = serviceWithTenants("DEMO2");

    assertTrue(service.mailAllowed("ANUDAN", new String[] {"grantee@ngo.org"}, new String[] {"pm@demo2.org"}));
    assertTrue(service.mailAllowed("ANUDAN", new String[] {"pm@demo2.org"}, null));
  }

  @Test
  void granteeMailWithoutListedGranterRecipientIsBlocked() {
    User u3 = user("NGO1", "GRANTEE");
    when(userRepository.findByEmailId("grantee@ngo.org")).thenReturn(List.of(u3));
    User u4 = user("DEMO3", "GRANTER");
    when(userRepository.findByEmailId("pm@demo3.org")).thenReturn(List.of(u4));
    // A grantee org that happens to share a listed code must not unlock mail.
    User u5 = user("DEMO2", "GRANTEE");
    when(userRepository.findByEmailId("odd@ngo.org")).thenReturn(List.of(u5));
    CommonEmailService service = serviceWithTenants("DEMO2");

    assertFalse(service.mailAllowed("ANUDAN", new String[] {"grantee@ngo.org", "odd@ngo.org"}, new String[] {"pm@demo3.org"}));
    assertFalse(service.mailAllowed("ANUDAN", new String[] {"unknown@x.org"}, null));
  }

  @Test
  void listedTenantOrAllSkipsRecipientLookup() {
    assertTrue(serviceWithTenants("DEMO2").mailAllowed("DEMO2", new String[] {"a@b.org"}, null));
    assertTrue(serviceWithTenants("ALL").mailAllowed("ANUDAN", new String[] {"a@b.org"}, null));
    assertFalse(serviceWithTenants("").mailAllowed("ANUDAN", new String[] {"a@b.org"}, null));
    verifyNoInteractions(userRepository);
  }

  @Test
  void blankListAllowsNoTenant() {
    assertFalse(serviceWithTenants("").tenantAllowed("ANY"));
    assertFalse(serviceWithTenants("  ").tenantAllowed("DEMO2"));
    assertFalse(serviceWithTenants(null).tenantAllowed("ANY"));
  }

  @Test
  void allOrStarAllowsEveryTenant() {
    assertTrue(serviceWithTenants("ALL").tenantAllowed("DEMO2"));
    assertTrue(serviceWithTenants(" all ").tenantAllowed(null));
    assertTrue(serviceWithTenants("*").tenantAllowed("ANUDAN"));
    assertFalse(serviceWithTenants("DEMO2,ALL").tenantAllowed("GURU"));
  }

  @Test
  void listAllowsOnlyListedTenantsIgnoringCaseAndSpaces() {
    CommonEmailService service = serviceWithTenants(" DEMO2 , guru");
    assertTrue(service.tenantAllowed("DEMO2"));
    assertTrue(service.tenantAllowed("demo2"));
    assertTrue(service.tenantAllowed("GURU"));
    assertFalse(service.tenantAllowed("DEMO3"));
    assertFalse(service.tenantAllowed("ANUDAN"));
    assertFalse(service.tenantAllowed(null));
  }

  @Test
  void mailWithoutTenantCountsAsAnudan() {
    CommonEmailService service = serviceWithTenants("DEMO2,ANUDAN");
    assertTrue(service.tenantAllowed(null));
    assertTrue(service.tenantAllowed("ANUDAN"));
  }

  @Test
  void decoratorCarriesRequestTenantToAsyncThread() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("X-TENANT-CODE", "DEMO2");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

    AtomicReference<String> seen = new AtomicReference<>();
    Runnable decorated = MailTenantContext.taskDecorator().decorate(() -> seen.set(MailTenantContext.currentTenant()));
    RequestContextHolder.resetRequestAttributes();

    Thread worker = new Thread(decorated);
    worker.start();
    worker.join();

    assertEquals("DEMO2", seen.get());
  }

  @Test
  void noRequestAndNoPropagatedTenantGivesNull() {
    assertNull(MailTenantContext.currentTenant());
  }
}
