package org.codealpha.gmsservice.services;

import org.codealpha.gmsservice.config.MailTenantContext;
import org.codealpha.gmsservice.entities.MailLog;
import org.codealpha.gmsservice.entities.User;
import org.codealpha.gmsservice.repositories.UserRepository;
import org.joda.time.DateTime;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.UnsupportedEncodingException;
import java.util.Arrays;

@Component
@ComponentScan
public class CommonEmailService {

  @Autowired
  private JavaMailSender mailSender;

  @Value("${spring.send-mail}")
  private boolean sendMail;

  /**
   * Tenants allowed to receive mail when spring.send-mail is true: comma-separated codes (e.g. DEMO2,GURU),
   * or ALL / * on its own for every tenant. Empty or absent means no tenant gets mail (logged to mail_logs only).
   */
  @Value("${spring.send-mail-tenants:}")
  private String sendMailTenants;

  @Autowired
  private MailLogService mailLogService;

  @Autowired
  private UserRepository userRepository;

  @Async("threadPoolTaskExecutor")
  public void sendMail(String[] to, String[] ccList, String subject, String messageText, String[] footer) {
    for (String footerBlock : footer) {
      messageText = messageText.concat(footerBlock);
    }
    if (!sendMail || !mailAllowed(MailTenantContext.currentTenant(), to, ccList)) {

      mailLogService.saveMailLog(new MailLog(DateTime.now().toDate(), StringUtils.arrayToCommaDelimitedString(ccList),
          StringUtils.arrayToCommaDelimitedString(to), messageText, subject, true));
      return;
    }

    try {
      MimeMessage message = mailSender.createMimeMessage();
      MimeMessageHelper mimeMessageHelper = new MimeMessageHelper(message);
      if (to != null) {
        mimeMessageHelper.setTo(to);
      }
      if (ccList != null) {
        mimeMessageHelper.setCc(ccList);
      }
      mimeMessageHelper.setFrom("admin@anudan.org", "donotreply");
      mimeMessageHelper.setSubject(subject);

      mimeMessageHelper.setText(messageText, true);
      mailSender.send(message);
      mailLogService.saveMailLog(new MailLog(DateTime.now().toDate(), StringUtils.arrayToCommaDelimitedString(ccList),
          StringUtils.arrayToCommaDelimitedString(to), messageText, subject, true));

    } catch (MessagingException | UnsupportedEncodingException | MailSendException | MailAuthenticationException mse) {
      mailLogService.saveMailLog(new MailLog(DateTime.now().toDate(), StringUtils.arrayToCommaDelimitedString(ccList),
          StringUtils.arrayToCommaDelimitedString(to), mse.getMessage(), null, true));
    }
  }

  /** Allowed if the request tenant is listed, or (e.g. grantee actions under ANUDAN) a recipient is a listed granter's user. */
  boolean mailAllowed(String tenant, String[] to, String[] ccList) {
    return tenantAllowed(tenant) || recipientOfListedGranter(to) || recipientOfListedGranter(ccList);
  }

  boolean tenantAllowed(String tenant) {
    if (sendMailTenants == null || sendMailTenants.isBlank()) {
      return false;
    }
    if (allTenants()) {
      return true;
    }
    // Mail without a request tenant (scheduled jobs) counts as the platform tenant ANUDAN.
    return isListed((tenant == null || tenant.isBlank()) ? "ANUDAN" : tenant);
  }

  /** Granter users' email ids are unique to one granter org, so the recipient identifies the tenant. */
  private boolean recipientOfListedGranter(String[] recipients) {
    if (recipients == null || sendMailTenants == null || sendMailTenants.isBlank() || allTenants()) {
      return false;
    }
    return Arrays.stream(recipients)
        .filter(email -> email != null && !email.isBlank())
        .flatMap(email -> userRepository.findByEmailId(email.trim()).stream())
        .map(User::getOrganization)
        .anyMatch(org -> org != null && "GRANTER".equalsIgnoreCase(org.getOrganizationType()) && isListed(org.getCode()));
  }

  private boolean allTenants() {
    String list = sendMailTenants.trim();
    return "*".equals(list) || "ALL".equalsIgnoreCase(list);
  }

  private boolean isListed(String code) {
    return code != null && Arrays.stream(sendMailTenants.split(","))
        .map(String::trim)
        .anyMatch(listed -> listed.equalsIgnoreCase(code.trim()));
  }

}
