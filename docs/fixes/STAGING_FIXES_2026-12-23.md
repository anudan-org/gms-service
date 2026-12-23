# Staging Fixes (2026-12-23)

Issues found while testing on staging (dev.anudan.org) with mail on for DEMO2, and the fixes made.
The changes are in two repositories:
- `gmsservice`, branch `migration`
- `anudan-app-app21`, branch `angular21-migration`

| # | Issue | Repository | Also in legacy? |
|---|---|---|---|
| 1 | The invite email link showed an error | app21 | No (legacy had the page) |
| 2 | Re-Invite looked disabled | app21 | No |
| 3 | Personal dashboard showed "Actual Spent Amount" for a user with no closures | gmsservice | **Yes** |
| 4 | The "save as template" popup came back after "Not Now" | app21 | No |

## 1. Invite link → registration page

**Cause.** The invite email links to `<host>/home/?action=registration&org=..&email=..&type=join`.
app21 had no registration page, so the landing dispatcher sent this link to the login page.

**Fix.**
- Added a new `/registration` page (`features/registration/`), ported from the legacy
  `registration.component`:
  - The email comes from the link and is read-only (a `+` in the address is kept).
  - Fields: first name, last name, password and repeat password, and a captcha.
  - The password rule is the same as on Change Password.
  - Submit calls `POST /api/users/`. On success it shows "Registration was successful", with a link to sign in.
  - For grant or report invites (`type=grant|report`), it first calls `POST /api/users/check`. If the user
    is already registered, it offers sign-in instead.
- `landing-dispatch.guard.ts`: `action=registration` now goes to `/registration`.
- **Intentionally excluded:** legacy's Google sign-up on this page.
- **Behaviour difference:** if registration fails, app21 shows an error. Legacy stayed on "Validating".

**Local testing.**
- Open the app as `http://demo2.localhost:4200`. The tenant comes from the subdomain, and on plain
  `localhost` it is ANUDAN, so the DEMO2 invitee is not found.
- `src/proxy.conf.json` now has `changeOrigin: false`, so email links built locally point at the Angular
  app (port 4200), not the backend (8080). This affects `ng serve` only.

**Staging.** The backend builds the link from the request host. If a staging link comes out with the
wrong scheme, host or port, set `server.forward-headers-strategy=native` and send the `X-Forwarded-*`
headers from the web server.

## 2. Re-Invite in Administration → Users

**Cause.** The button was never disabled. The call succeeded but app21 showed nothing, so it looked
inactive.

**Fix** (`users-panel.ts` and `users-panel.html`):
- After a successful re-invite, a green notice says "<email> has been re-invited to register with <org>."
- The buttons follow the legacy rules:
  - Re-Invite for users who haven't registered (inactive).
  - Edit for active users who aren't deleted.
  - Enable for deleted users, Disable for everyone else.
- The button is greyed out only while a request is running.

## 3. "Actual Spent Amount" on the personal dashboard (backend; legacy has the same bug)

**Cause.** The Grant Closures card gets this figure from
`GrantClosureRepository.getUpcomingClosuresActualSpentAmount`. The query's OR conditions were not
bracketed, so the condition "draft closure with history" ignored both the user and the tenant. Every
user, even a new one, saw the same cross-tenant total.
- In the dev database, the old query returned ₹4,76,10,000 for all 19 users with closure assignments.
- It returned ₹76,00,000 even for a user id that doesn't exist.

**Fix.** Added brackets around the OR conditions; the conditions themselves are unchanged. Each user
now gets only their own closures, and a user with none gets no amount, so the card hides it. The
similar queries for grants, reports and disbursements were already bracketed correctly.

**Legacy** (`gms-service-legacy`): it has the same query and the same bug. It was not changed.

## 4. "Save as template" popup after a workflow submit

**Cause.** After a grant moves to a new workflow state, the popup appears while the grant's template is
unpublished.
- In legacy, "Not now" still saved the template as published and private to that grant, so the popup
  never came back.
- app21 only closed the dialog, so the popup returned on every later submit of that grant.

**Fix** (`grant-workspace.ts` and `grants.service.ts`):
- "Not Now" and Close now publish the template as private to the grant, as legacy did. They keep its
  existing name and description; legacy saved the name as "undefined".
- Then they go to the grants list for the grant's new status.
- If that call fails, the page still navigates, so the user can't get stuck on the dialog.
- `saveGrantTemplate` has a new `includeGrant` flag, so this call doesn't send the whole grant.

Grants where "Not Now" was clicked before this fix still have an unpublished template. They show the
popup once more; choosing "Not Now" again fixes them.

## Configuration notes from the same session

- **Mail on staging for DEMO2:** `spring.send-mail=true` and `spring.send-mail-tenants=DEMO2`. The invite
  mail was delivered. See `docs/mail/MAIL_SENDING_2026-12-10.md`.
- **Payment simulator on staging:** it runs on the same server as gmsservice, so both URLs use
  `http://localhost`. See §9 of `docs/payment-integration/IMPLEMENTATION_SUMMARY_2026-11-25.md`.
- **Properties changes:** devtools restarts the backend only when VS Code copies the changed properties
  into `target/classes`. On a server, restart gmsservice after changing properties.

## Checks

- `npx ng build --configuration development` passes for app21. The only warning is an unused `NgClass`
  import in `GrantWorkspace`, which was there before.
- The gmsservice backend starts with the query fix, and the fixed query was checked against the dev
  database.
- Tested by hand on the local servers: Re-Invite, and invite → registration for a new user.
- The dashboard and template popup fixes have not been checked in the browser yet. Check them on staging.
