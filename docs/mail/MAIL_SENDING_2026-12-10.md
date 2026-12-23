# Mail Sending — Per-Tenant Filter and SMTP Settings (2026-12-10)

Commit `fe7c084` on `gmsservice` branch `migration`.
Purpose: on staging (dev.anudan.org), send real email only for chosen demo tenants (e.g. DEMO2),
without mailing other tenants' real users. Also moves the SMTP credentials out of the code.

## 1. Configuration

In `application-<profile>.properties` (gitignored; the `.example` files show the keys):

```properties
spring.send-mail=true                 # master switch, unchanged
spring.send-mail-tenants=DEMO2        # comma-separated org codes, or ALL / *

spring.mail.host=smtp.gmail.com
spring.mail.port=587
spring.mail.username=donotreply@anudan.org
spring.mail.password=<Google app password, no quotes, no spaces>
```

| `spring.send-mail` | `spring.send-mail-tenants` | Result |
|---|---|---|
| `false` | anything | No mail; written to `mail_logs` only |
| `true` | empty / missing | No mail for any tenant; `mail_logs` only |
| `true` | `ALL` or `*` (on its own) | Mail for every tenant (use this in prod) |
| `true` | `DEMO2,GURU` | Mail only where the rules below match (case and spaces ignored) |

Recommended values:
- **Local dev:** `send-mail=false`.
- **Staging demo:** `send-mail=true`, `send-mail-tenants=DEMO2`. Add `ANUDAN` too if scheduled-job mail should go.
- **Prod:** `send-mail=true`, `send-mail-tenants=ALL`. Without this line prod sends no mail.

## 2. Rules when a list is set

A mail is sent if **any** of these is true:
1. **Request tenant listed.** The `X-TENANT-CODE` of the request that triggered the mail is in the list.
   This covers granter users' actions: workflow status changes, invites, reports, disbursements.
2. **No tenant counts as `ANUDAN`.** Mail with no request (scheduled jobs and reminders) is treated as tenant
   `ANUDAN`. So it is sent only if `ANUDAN` is listed, or with `ALL`.
3. **Grantee actions.** Grantee and platform users work under tenant `ANUDAN`. Their mail is sent if a To or CC
   recipient is a user of a **GRANTER** org whose code is listed.
   - Granter users' email ids are unique to one org, so a recipient identifies the tenant.
   - Grantee users are never used for this check, because the same grantee can work with several granters.
   - When the rule matches, the mail goes to all recipients, grantee included.

Known gaps:
- Grantee mail with no listed-granter user in To or CC is not sent. An example is a grantee inviting a
  colleague within the NGO.
- The recipient lookup (rule 3) runs only for mail that rules 1 and 2 would block. It is never run with `ALL`.

## 3. Code changes

| File | Change |
|---|---|
| `config/MailTenantContext.java` (new) | Reads `X-TENANT-CODE` from the current request. Its `TaskDecorator` carries it to the async mail thread (`sendMail` is `@Async`, with 21 callers). |
| `GmsserviceApplication.java` | The `threadPoolTaskExecutor` uses the decorator. `getJavaMailSender()` reads `spring.mail.*` from properties; the hardcoded Gmail credentials were removed. |
| `services/CommonEmailService.java` | New `spring.send-mail-tenants` property; `mailAllowed` / `tenantAllowed` / recipient lookup through `UserRepository.findByEmailId`. Blocked mail is still logged to `mail_logs`. |
| `application-dev/prod.properties.example` | New `spring.send-mail-tenants` key (prod example `ALL`). `spring.mail.*` keys with blank username and password. |
| `CommonEmailServiceTenantFilterTest.java` (new) | 9 unit tests covering: blank list, `ALL`/`*`, listed tenants, no-tenant as `ANUDAN`, grantee recipient rule, lookup skipped when not needed, and tenant hand-off to the async thread. |

No database changes.

## 4. Verification

- The 9 new unit tests and the 24 existing payment tests pass.
- Manual test on local:
  - Settings were `send-mail=true` and `send-mail-tenants=DEMO2`.
  - A DEMO2 admin invited a user, using the user's own email address, and the invite email arrived.
  - Mail was switched back off afterwards.

## 5. SMTP password incident

- **What happened.** The Gmail app password that had been hardcoded in `GmsserviceApplication.java` turned out
  to be revoked: Gmail rejected the login with `AUTH LOGIN failed`. So mail had not been working with it.
- **Fix.** A new app password was created and tested with a standalone Python `smtplib` login, then put only
  in the local properties file.
- **Still to do.** The old password remains in git history (and on GitHub once pushed). Make sure it is revoked
  in the Google account.
- **Notes for the next person:**
  - Quotes in `.properties` values are taken literally, so don't quote the password.
  - App passwords need 2-Step Verification switched on for the account.
  - Changing the account password revokes all of its app passwords.

## 6. Deployment notes

- **The WAR includes local properties files.** Maven packages every file in `src/main/resources`, including the
  gitignored `application-*.properties`. The WAR therefore contains whatever is in your local files,
  SMTP password included.
  - Set the right values before building, or override them on the server.
  - Don't share the WAR outside the team.
- **Staging server.** Add the four `spring.mail.*` lines and `spring.send-mail-tenants` to its properties.
- **Prod.** Add `spring.send-mail-tenants=ALL`.

## 7. Status and next steps

1. **Push.** Done: the commits listed below were pushed and deployed to staging.
   - `gmsservice` `migration`: `5aef856`, `54fff4c`, `fe7c084`
   - `anudan-app-app21` `angular21-migration`: `e19714e`
2. **Build.** Done. Verified on staging on 2026-12-23: with `send-mail-tenants=DEMO2`, a DEMO2 user invite
   was delivered. Follow-up fixes from that test are in `docs/fixes/STAGING_FIXES_2026-12-23.md`.
3. **Old password.** Revoke it in the Google account if that hasn't been done yet.
