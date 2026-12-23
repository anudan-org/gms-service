# Disbursement Payment Integration — Implementation Summary (2026-11-25)

What was built on 2026-11-25. The design, API contracts and rationale are in
[DISBURSEMENT_PAYMENT_INTEGRATION.md](DISBURSEMENT_PAYMENT_INTEGRATION.md); §11 there lists where the
implementation differs from the original design.

**Status:** demoed end to end on 2026-11-26; committed and pushed; deployed to staging in December 2026.

| Repository | Branch | Commit | Changes |
|---|---|---|---|
| `gmsservice` | `migration` | `5aef856` | Backend: 7 files modified, 15 added (incl. 3 test classes) |
| `gmsservice` | `migration` | (follow-up) | `db/` script, `docs/payment-integration/` (these docs), `tools/payment-simulator/` |
| `anudan-app-app21` | `angular21-migration` | `e19714e` | Frontend: 9 files modified, 2 added |

Paths below for the DB script and simulator are relative to the `gmsservice` repository root.

---

## 1. What the feature does

- A tenant admin can switch on the **Payment Integration** in Organization Administration and give the
  payment system's API URL and the role allowed to post payment updates.
- When a disbursement gets final approval (moves into the ACTIVE "Record Disbursement" state), the
  backend creates a payment request record and, once the approval is saved, sends it to the payment
  API in the background.
- The payment system calls the webhook when the payment is done:
  - **PAID** → the actual disbursement is recorded (amount, date, payment reference) and the disbursement
    moves to CLOSED through the normal workflow (same emails, notifications and history as a manual
    close), attributed to the user who authenticated on the webhook.
  - **FAILED** → the disbursement stays ACTIVE; the owner is notified and can retry or record manually.
- Manual recording remains available at all times. With the integration off, nothing changes.

---

## 2. Database

Script: `db/2026-11-25-disbursement-payment-requests.sql` (idempotent).
**Already applied to the local dev DB `anudan2`.** Must be run on every other environment.

- New table `disbursement_payment_requests` (one row per payment attempt, with request/response/webhook
  payloads for audit) and two indexes.
- Three platform defaults in `app_config` (`configurable = false`, so they stay out of the generic
  Settings panel): `DISBURSEMENT_PAYMENT_INTEGRATION_ENABLED` (`false`),
  `DISBURSEMENT_PAYMENT_API_URL` (empty), `DISBURSEMENT_PAYMENT_WEBHOOK_ROLE` (empty = a `roles.id`).
  Per-tenant values are saved as `org_config` overrides.

---

## 3. Backend changes (`gmsservice`)

### Refactor (no intended behaviour change)

| File | Change |
|---|---|
| `services/DisbursementWorkflowService.java` (new) | The disbursement state move, extracted from `DisbursementsController.moveDisbursementState`: status/note update, emails and notifications, empty actual row on approval, history snapshot. Same steps and order as before; now runs in one transaction; email content built once instead of twice; clear error instead of an index error when the current state has no assignment. Adds `closeAfterPayment(...)`, which follows the ACTIVE state's configured transition to the CLOSED state. |
| `controllers/DisbursementsController.java` | `moveDisbursementState` now saves the edited disbursement, calls the service, and returns the UI view (~190 lines removed). Two new endpoints (below). |

### New feature code

| File | Purpose |
|---|---|
| `entities/DisbursementPaymentRequest.java`, `entities/PaymentRequestStatus.java` | Entity for the new table; statuses `PENDING`, `SUBMITTED`, `SUBMIT_FAILED`, `PAID`, `FAILED`, `CANCELLED`. |
| `repositories/DisbursementPaymentRequestRepository.java` | Queries, including a row-locking lookup so repeated webhook deliveries are handled one at a time. |
| `services/PaymentIntegrationService.java` | Tenant settings (read/save), create a request on approval, send it after the approval is saved (async), resend/retry, cancel unsent requests when a disbursement leaves ACTIVE, block sending back while a payment is in progress, owner notifications (in-app + email). |
| `services/PaymentWebhookService.java` | Processes callbacks: idempotent duplicates, PAID (record + close), FAILED, already-recorded-manually (stores payment, no second record), cancelled requests, tenant mismatch. |
| `controllers/PaymentWebhookController.java` | `POST /integrations/payments/webhook`. |
| `security/webhook/WebhookAuthenticator.java`, `BasicAuthWebhookAuthenticator.java`, `WebhookPrincipal.java`, `WebhookAuthenticationException.java` | Webhook authentication behind an interface (so HMAC can be added later). v1: HTTP Basic with a tenant user + `X-TENANT-CODE`; same password rules as login, no reCAPTCHA; user must hold the configured role; the payment request must belong to the same tenant. |
| `models/PaymentIntegrationSettings.java`, `DisbursementPaymentView.java`, `PaymentWebhookRequest.java` | API request/response shapes. |
| `exceptions/WorkflowActionNotAllowedException.java` | Rejected workflow actions with a user-readable message. |

### Modified

| File | Change |
|---|---|
| `controllers/AdministrativeController.java` | `GET/PUT /admin/integrations/payment/{userId}/{orgId}` (tenant must match the org; GRANTER only). |
| `controllers/GMSServiceControllerAdvice.java` | `WorkflowActionNotAllowedException` → HTTP 409 with its message (everything else still gets the generic 500). |
| `security/SecurityConfig.java` | Extra security chain for `/integrations/**`: stateless, no JWT, no login; authentication is done by the webhook authenticator. Main chain unchanged. |
| `constants/AppConfiguration.java` | Three new config names. |
| `repositories/OrgConfigRepository.java` | Lookup of a tenant override by name. |
| `resources/application.properties.example` | `gms.integration.webhook-base-url` (also added to the local, git-ignored `application.properties`; code default `http://localhost:8080`). |

### New endpoints

| Method | Path | Auth |
|---|---|---|
| POST | `/integrations/payments/webhook` | Basic (tenant user with configured role) + `X-TENANT-CODE` |
| GET | `/user/{userId}/disbursements/{id}/payment-requests` | JWT |
| POST | `/user/{userId}/disbursements/{id}/payment-requests/send` | JWT (ACTIVE-state owner only) |
| GET / PUT | `/admin/integrations/payment/{userId}/{orgId}` | JWT |

---

## 4. Frontend changes (`anudan-app-app21/app21`)

| File | Change |
|---|---|
| `features/organization/administration/payment-integration-panel.ts/.html` (new) | Org Admin → **Payment Integration**: enable switch, API URL (validated), role picker from the tenant's roles, webhook URL with copy button and the headers the payment system must send. |
| `organization-administration.ts/.html`, `admin-panel.scss` | New menu entry (granters only), loads settings + roles; panel styles. |
| `features/disbursements/disbursement-preview.ts/.html/.scss` | **Payment** card on approved/closed disbursements: status, references, amounts, dates, failure reason; **Send / Retry payment request** button for the owner; refreshes every 30 s while a payment is in progress and reloads when it turns Paid. Warning in the Record section and in the submit dialog while a payment is in progress. Fix: a failed workflow move no longer leaves the dialog stuck on "Submitting…", and its error message is shown inside the dialog. |
| `core/models.ts`, `core/disbursements.service.ts`, `core/administration.service.ts` | Types and HTTP calls for the above. |

Not built: payment-status badge on the disbursements list (design §5.4).

---

## 5. Payment simulator (`tools/payment-simulator/`)

| File | Purpose |
|---|---|
| `simulator.py` | Python 3 standard library only. `POST /payments` (idempotent per `requestId`), `GET /payments`, `GET /payments/{ref}`, `POST /payments/{ref}/complete` and `/fail` (force an outcome, also after the simulator gave up). Calls back after `--delay` seconds (default 300), outcome per `--fail-rate`; retries failed callbacks with back-off (5 attempts). State kept in `payments.json`, survives restarts. |
| `config.example.json` → `config.json` | Webhook credentials per tenant code. `config.json` is git-ignored and re-read on every callback. |
| `.gitignore` | Ignores `config.json`, `payments.json`. |

The DB script (section 2) is in `db/`, these docs in `docs/payment-integration/`. All three folders are
outside `src/`, so none of them end up in the service jar.

Run: `python tools/payment-simulator/simulator.py --port 8090 --delay 30`

---

## 6. Behaviour decisions applied

| Situation | Behaviour |
|---|---|
| Manual recording while a payment is in progress | Allowed, with a warning. A later PAID callback stores the payment but does not record it again. |
| Sending a disbursement back from ACTIVE while a payment is in progress | Blocked with a readable message; allowed once the payment has failed. |
| Disbursement leaves ACTIVE with an unsent / failed-to-send request | Request is marked CANCELLED. |
| Integration switched on after a disbursement was approved | Owner can use **Send payment request** on that disbursement. |
| Paid amount differs from the requested amount | The paid amount is recorded; the difference is noted. |
| Currency | `INR` (grants have no currency field). |

---

## 7. Verification done

- Backend compiles and starts; new unit tests pass (21): `PaymentWebhookServiceTest` (10),
  `BasicAuthWebhookAuthenticatorTest` (7), `PaymentIntegrationServiceTest` (4).
- Smoke tests on the running backend: webhook rejects missing/invalid credentials (401); normal APIs
  still require login; public endpoints unaffected.
- Angular type-check and production build pass.
- **End-to-end demo (DEMO2):** approval → payment request `SIM-000001` sent → simulator callback →
  disbursement 237 recorded and closed; request `PAID`, payment ref `UTR276386382964`, ₹2,50,000.

Known, not caused by this work:

- `GmsserviceApplicationTests.contextLoads` fails (the test JVM's timezone `Asia/Calcutta` is rejected by
  PostgreSQL).
- The frontend project has no unit tests.
- Angular build warning: `disbursement-preview.scss` is ~0.9 kB over the 8 kB per-component style
  budget (several other components already exceed it).

---

## 8. Follow-up on 2026-11-26 (after the business-owner demo)

- **"Recorded via" indicator.** The Payment card on a closed disbursement now starts with
  **"Disbursement done through Payment Gateway"** (closed by the payment webhook) or
  **"Disbursement recorded manually"**, so the two can be told apart.
  - Backend: `DisbursementPaymentView.recordedVia` (`PAYMENT_GATEWAY` / `MANUAL`, null while open),
    set in `PaymentIntegrationService.getPaymentView`. A PAID request that arrived after a manual close
    counts as `MANUAL`.
  - Frontend: `models.ts`, `disbursement-preview.html/.scss`.
  - Tests: 3 new cases in `PaymentIntegrationServiceTest` (24 payment tests in total, all passing).
- **Notification/email parity re-checked.** The extracted workflow move keeps the same recipient rules as
  the original controller and the legacy Java 8 backend: the new state owner for normal moves; the
  owner of the state being left when moving to CLOSED; other assignees in cc/in-app. Confirmed in the
  demo's mail log (approval and automated close, each with 1 email and 3 in-app notifications).

## 9. Next steps

1. ~~Push both branches~~ Done (with the mail changes in `docs/mail/MAIL_SENDING_2026-12-10.md`).
2. Run the SQL script on every other environment, and set `gms.integration.webhook-base-url` there to a
   URL the payment system can reach. On staging (2026-12-23) the simulator and gmsservice run standalone
   on the same server (no Docker), so both URLs use `http://localhost`:
   - Settings → Payment integration, API URL: `http://localhost:8090/payments` (the simulator's `--port`).
   - `gms.integration.webhook-base-url=http://localhost:<gmsservice port>[/<context path>]`; read at
     startup, so restart after changing it. A plain `POST` to the webhook URL should return 401, not 404.
   - The simulator's `config.json` needs the tenant's webhook user and password (else the callback gets 401).
   - Keep port 8090 closed to the outside. A real payment system on another host needs a public HTTPS URL.
3. Optional: payment-status badge on the disbursements list.
4. Hardening for real use (design §9): per-tenant API key, then HMAC-signed webhooks; outbound API
   authentication; payload encryption only if sensitive data (e.g. bank details) is sent.
