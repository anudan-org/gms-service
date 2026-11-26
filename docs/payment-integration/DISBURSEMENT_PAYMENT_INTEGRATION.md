# Disbursement Payment Integration — Design & Handoff

Status: **Implemented 2026-11-25, demoed end to end 2026-11-26.** See §11 for where the implementation
differs from the original design below, and
[IMPLEMENTATION_SUMMARY_2026-11-25.md](IMPLEMENTATION_SUMMARY_2026-11-25.md) for the file-by-file changes.
Scope: `gmsservice` (Spring Boot 3.5 / Java 21), `anudan-app-app21/app21` (Angular 21), payment simulator (Python).

Locations (paths relative to the `gmsservice` repository root):

| What | Where |
|---|---|
| These docs | `docs/payment-integration/` |
| DB script | `db/2026-11-25-disbursement-payment-requests.sql` |
| Payment simulator | `tools/payment-simulator/` |

---

## 1. Goal

When a disbursement receives final approval, optionally send a payment request to an external
payment system. When the external system reports the payment as completed (via webhook), record the
actual disbursement automatically and close the disbursement workflow — the same outcome a project
owner achieves today with the manual "Record Disbursement" step.

Key requirements:

- **Optional, per tenant.** Switched on/off in Organization Administration. When off, behaviour is
  exactly as today.
- **Manual entry stays available.** Automation is an alternative path, not a replacement.
- **Auditable.** Every outbound request and every inbound status update is persisted in its own table.
- **Demonstrable.** A Python simulator accepts payment requests and calls the webhook back after a
  configurable delay (default 5 minutes).

Non-goals for the first version (see §9 Hardening roadmap):

- Authentication on the **outbound** call to the payment API.
- Payload encryption, HMAC signatures, mTLS.
- Partial / multi-tranche payments per disbursement request.

---

## 2. Current behaviour (reference)

Disbursement workflow (per-tenant `workflow_statuses` with object `DISBURSEMENT`):

```
DRAFT → REVIEW (one or more) → ACTIVE ("approved, awaiting recording") → CLOSED
```

| Step | Where | What happens |
|---|---|---|
| Final approval (move into a state whose `internal_status = 'ACTIVE'`) | `DisbursementsController.moveDisbursementState` (`POST /user/{userId}/disbursements/{id}/flow/{from}/{to}`) | State changed, note/snapshot saved, emails + notifications sent, and `disbursementService.createEmtptyActualDisbursement(...)` creates an empty `actual_disbursements` row. |
| Record Disbursement (manual) | UI: `features/disbursements/disbursement-preview.ts` → `recordActualDisbursement()` | Owner of the ACTIVE state (`canRecordActuals = owns assignment && status ACTIVE`) fills date / amount / other sources / notes; `saveDisbursement` (`POST /user/{userId}/disbursements/`) persists the actual rows; then the single forward transition ACTIVE → CLOSED is invoked through the same `/flow/{from}/{to}` endpoint. |
| Approved totals | `DisbursementService.disbursementToReturn` | Actuals of disbursements in ACTIVE/CLOSED states count as "approved actuals" for the grant. |

Other relevant facts:

- Tenant settings: `app_config` (platform defaults) + `org_config` (per-tenant overrides), exposed via
  `GET/POST /admin/settings/{userId}/{orgId}` and rendered generically by
  `features/organization/administration/settings-panel.*` (every setting shown as a single text input).
- Schema is **not** auto-managed (`spring.jpa.hibernate.ddl-auto=none`, no Flyway/Liquibase). New
  tables need a hand-written SQL script — kept in this folder.
- `/public/**` is `permitAll` in `SecurityConfig`. Normal login (`/authenticate`) enforces reCAPTCHA
  (`spring.use-captcha=true`), so server-to-server callers cannot use it.
- `@EnableScheduling` and `@EnableAsync` are already on `GmsserviceApplication`.

---

## 3. Target flow

```
Final approval (→ ACTIVE)
   ├─ integration OFF → unchanged (empty actual row; owner records manually)
   └─ integration ON  → empty actual row + payment_request row (PENDING)
                         └─ after DB commit, async: POST {apiUrl}
                               ├─ 2xx → SUBMITTED (store externalReference)
                               └─ error/timeout → SUBMIT_FAILED (owner notified; retry available)

External system ── payment done ──► POST /integrations/payments/webhook   (Basic auth + X-TENANT-CODE)
   ├─ PAID   → fill the actual row (amount, date, payment ref)
   │           → move ACTIVE → CLOSED via the shared workflow service (normal emails/history)
   │           → payment_request = PAID
   └─ FAILED → payment_request = FAILED, disbursement stays ACTIVE, owner notified
               → owner records manually or retries
```

### Payment request state machine

```
PENDING ──submit ok──► SUBMITTED ──webhook PAID──► PAID        (terminal)
   │                       └────webhook FAILED──► FAILED       (terminal; retry creates a new row)
   └──submit error──► SUBMIT_FAILED ──retry──► (new attempt on same row → PENDING)
Any non-terminal ──disbursement closed manually / moved back──► CANCELLED (terminal)
```

---

## 4. Backend design (`gmsservice`)

### 4.1 Database — new table

Script: `db/2026-11-25-disbursement-payment-requests.sql`.

```sql
CREATE TABLE disbursement_payment_requests (
    id                  BIGSERIAL PRIMARY KEY,
    request_uid         VARCHAR(64)  NOT NULL UNIQUE,   -- UUID we generate; correlation key for webhook
    disbursement_id     BIGINT       NOT NULL REFERENCES disbursements(id),
    granter_id          BIGINT       NOT NULL,          -- tenant (organizations.id)
    amount              NUMERIC(18,2) NOT NULL,         -- requested amount sent out
    endpoint_url        TEXT         NOT NULL,          -- API URL used for this attempt
    status              VARCHAR(20)  NOT NULL,          -- PENDING|SUBMITTED|SUBMIT_FAILED|PAID|FAILED|CANCELLED
    external_reference  VARCHAR(128),                   -- id returned by payment system
    payment_reference   VARCHAR(128),                   -- UTR / bank reference from webhook
    paid_amount         NUMERIC(18,2),
    paid_on             TIMESTAMP,
    failure_reason      TEXT,
    request_payload     TEXT,
    response_payload    TEXT,                           -- last outbound response body
    webhook_payload     TEXT,                           -- last inbound webhook body
    attempts            INT          NOT NULL DEFAULT 0,
    initiated_by        BIGINT,                         -- user who gave final approval
    completed_by        BIGINT,                         -- finance user authenticated on webhook
    created_at          TIMESTAMP    NOT NULL,
    submitted_at        TIMESTAMP,
    completed_at        TIMESTAMP,
    updated_at          TIMESTAMP
);
CREATE INDEX idx_dpr_disbursement ON disbursement_payment_requests(disbursement_id);
CREATE INDEX idx_dpr_status       ON disbursement_payment_requests(status);
```

The same script seeds the platform defaults in `app_config` (§4.2).

New code: `entities/DisbursementPaymentRequest`, `repositories/DisbursementPaymentRequestRepository`,
enum `PaymentRequestStatus`.

### 4.2 Tenant settings

Stored as `app_config` defaults (`configurable = false` so they do **not** appear in the generic
Settings panel; they get a dedicated UI, §5.3) with per-tenant `org_config` overrides:

| Config name | Default | Meaning |
|---|---|---|
| `DISBURSEMENT_PAYMENT_INTEGRATION_ENABLED` | `false` | Master switch for the tenant. |
| `DISBURSEMENT_PAYMENT_API_URL` | empty | Endpoint receiving payment requests (e.g. `http://localhost:8090/payments`). |
| `DISBURSEMENT_PAYMENT_WEBHOOK_ROLE` | `Finance` | Tenant role a webhook caller must hold. |

Add constants to `AppConfiguration`. Read via `appConfigService.getAppConfigForGranterOrg(orgId, ...)`
(which already resolves org override → app default).

Application property (deployment-level, not per tenant):

```properties
# Public base URL of gmsservice as reachable by the payment system; used to build callbackUrl
gms.integration.webhook-base-url=http://localhost:8080
```

### 4.3 Refactor: shared workflow move

Extract the body of `DisbursementsController.moveDisbursementState` (status change, note, `movedOn`,
notifications/emails, `createEmtptyActualDisbursement` on ACTIVE, snapshot) into a service, e.g.

```java
DisbursementWorkflowService.move(Long disbursementId, Long fromStateId, Long toStateId,
                                 Long actorUserId, String note) : Disbursement
```

The controller calls `saveDisbursement(...)` and then this method; the webhook calls it directly.
This guarantees automated closure produces identical history, snapshots, emails and notifications.
**Do this first and verify the manual flow before building anything on top.**

#### Why it is needed

Today the entire state transition lives inside the controller method
`DisbursementsController.moveDisbursementState` (~200 lines) plus the private `saveSnapShot(...)`.
The webhook has no HTTP request from a logged-in user, no `DisbursementWithNote` body and no
`{userId}` path variable, so it cannot reuse the controller endpoint. Copying the logic into the
webhook would create two diverging implementations of the workflow.

#### What moves from the controller into `DisbursementWorkflowService.move(...)`

| Current controller logic | Notes for the service version |
|---|---|
| Find current `DisbursementAssignment` for the current state → `previousOwner` | Unchanged. Fail clearly (not `get(0)` → `IndexOutOfBounds`) if no assignment exists. |
| Set status to `toStateId`, note (default "No note added"), `noteAdded`, `noteAddedBy`, `updatedAt`, `updatedBy`, `movedOn`; save | `noteAddedBy` / `updatedBy` come from `actorUserId` (logged-in user, or the authenticated finance user for the webhook). |
| Build `usersToNotify` from assignments; resolve `currentOwner` for the target state | Unchanged. |
| Look up `WorkflowStatusTransition` for the action label | Unchanged. |
| Build email + in-app notification content (`buildEmailNotificationContent`, called twice with identical args) | Build once and reuse — the duplication is a pure cleanup, output must stay identical. |
| Send mail / save notifications — two branches: target not CLOSED (to new owner) vs CLOSED (to owner of the from-state) | Unchanged behaviour; keep both branches. |
| If target internal status is `ACTIVE` → `createEmtptyActualDisbursement` | Stays here, and the **payment-integration hook** is added right after it (publish event → after-commit async submit). |
| `disbursementToReturn(disbursement, userId)` | Keep **out** of the core move, or make it optional: it builds the full UI view (grant details, tags, documents) — needed by the controller response, wasted work for the webhook. |
| `saveSnapShot(...)` (private in controller) | Move into the service (or `DisbursementSnapshotService`). |

What **stays** in the controller: request mapping, `@Parameter` docs, calling
`saveDisbursement(tenantCode, userId, dto)` first (saving the edited disbursement / actuals sent by
the UI), then `workflowService.move(...)`, then `disbursementToReturn(...)` for the response.

#### Things to watch

- **Transactions:** annotate `move` with `@Transactional` so status, snapshot and actual-row changes
  commit together. Emails should not be lost on rollback, nor sent for a rolled-back move — keep the
  current send order for v1 (behaviour parity), and consider moving mail sending to an after-commit
  listener later.
- **Payment trigger timing:** the outbound HTTP call must run **after commit** and asynchronously, so
  the external system never receives a `requestId` for a move that was rolled back, and approval is
  not blocked by the payment system.
- **Validation:** the service should verify that `fromStateId` equals the disbursement's current
  status and that a `workflow_status_transitions` row exists for `from → to` (today the controller
  trusts the path variables). For the webhook this check is essential; for the UI it is a safe
  tightening — confirm it does not break the "Request Modifications" (backward) path, where
  `transition` may legitimately be `null`.
- **Webhook-specific entry point:** add a thin helper, e.g.
  `closeAfterPayment(disbursementId, financeUserId, note)`, that resolves the ACTIVE state's forward
  transition to the CLOSED-internal state and calls `move(...)`.
- **Other callers:** search for any other code moving disbursements between states (e.g. closure
  or amendment flows that set `disabledByAmendment`) and decide whether they should use the service.
- **Parity:** run the full manual flow (§8) before and after the refactor and compare emails,
  notifications, history entries and snapshots.

### 4.4 `PaymentIntegrationService`

Responsibilities:

1. **Trigger on approval.** In `DisbursementWorkflowService.move`, after the move into an ACTIVE
   state: if the tenant has the integration enabled and a URL configured, create a `PENDING` row and
   publish an event. A `@TransactionalEventListener(phase = AFTER_COMMIT)` + `@Async` handler performs
   the HTTP call, so a slow/down payment system never blocks or rolls back the approval.
   Excluded: grantee-entered disbursements (`granteeEntry = true`, created from reports) — they never
   pass through ACTIVE anyway.
2. **Outbound call.** Spring `RestClient` with connect/read timeouts (e.g. 5s/15s). No auth for v1.
   2xx → `SUBMITTED` + `external_reference`; otherwise `SUBMIT_FAILED` + `failure_reason`, notify the
   ACTIVE-state owner (in-app notification + email using existing services).
3. **Webhook processing** (§4.6).
4. **Retry.** Owner-triggered retry for `SUBMIT_FAILED` / `FAILED`. Optional `@Scheduled` job retrying
   `SUBMIT_FAILED` rows up to N attempts with back-off.
5. **Cancellation.** If the disbursement is closed manually or moved back out of ACTIVE while a
   request is non-terminal, mark it `CANCELLED`. Decision pending (§10): block backward moves while
   `SUBMITTED` instead.

### 4.5 API contracts

#### Outbound — gmsservice → payment system

`POST {DISBURSEMENT_PAYMENT_API_URL}`

```json
{
  "requestId": "6f1c7e0a-…",
  "tenantCode": "DEMO2",
  "disbursementId": 1234,
  "grant": { "id": 88, "referenceNo": "GR-2026-0042", "name": "Water project" },
  "payee": { "organizationName": "Grantee NGO" },
  "amount": 250000.00,
  "currency": "INR",
  "reason": "Tranche 2",
  "approvedBy": "approver@example.org",
  "callbackUrl": "http://localhost:8080/integrations/payments/webhook"
}
```

Expected response (2xx): `{ "externalReference": "SIM-000123", "status": "ACCEPTED" }`

#### Inbound webhook — payment system → gmsservice

`POST /integrations/payments/webhook`

Headers:

```
Authorization: Basic base64(<finance-user-email>:<password>)
X-TENANT-CODE: DEMO2
Content-Type: application/json
```

Body:

```json
{
  "requestId": "6f1c7e0a-…",
  "externalReference": "SIM-000123",
  "status": "PAID",                 // PAID | FAILED
  "paidAmount": 250000.00,
  "paidOn": "2026-11-24T18:35:00Z",
  "paymentReference": "UTR123456789",
  "message": "optional failure reason / remark"
}
```

Responses: `200` processed (also for duplicates — idempotent), `401` bad credentials, `403` role or
tenant mismatch, `404` unknown `requestId`, `409` request in a state that cannot accept the update.

#### Internal — Angular → gmsservice (JWT, existing conventions)

| Method | Path | Purpose |
|---|---|---|
| GET | `/user/{userId}/disbursements/{id}/payment-requests` | All attempts for a disbursement (latest first). |
| POST | `/user/{userId}/disbursements/{id}/payment-requests/retry` | New attempt; only ACTIVE-state owner, only if latest is `SUBMIT_FAILED`/`FAILED`. |
| GET | `/admin/integrations/payment/{userId}/{orgId}` | Returns `{ enabled, apiUrl, webhookRole, webhookUrl }`. |
| PUT | `/admin/integrations/payment/{userId}/{orgId}` | Saves enabled / apiUrl / webhookRole (as `org_config` overrides). Admin only. |

Optionally `Disbursement` gets a `@Transient latestPaymentRequest` populated in
`disbursementToReturn` so the preview needs no extra call.

### 4.6 Webhook authentication & processing

Authentication (demo/staging; staging runs over HTTPS):

- Separate `SecurityFilterChain` with `securityMatcher("/integrations/**")`, ordered before the main
  chain, stateless, HTTP Basic only, CSRF off. **No reCAPTCHA** on this path; the normal login is
  untouched.
- Credential check behind a small interface so it can be swapped later (§9):

  ```java
  interface WebhookAuthenticator {
      WebhookPrincipal authenticate(HttpServletRequest request, byte[] rawBody); // throws on failure
  }
  // v1: BasicAuthWebhookAuthenticator; later: HmacWebhookAuthenticator (selected per tenant)
  ```

- Basic auth rules — accept only if:
  1. `X-TENANT-CODE` resolves to a GRANTER organization;
  2. the user (email) exists in that organization, is active/not deleted, and the password matches
     using the same encoder as the normal login;
  3. the user holds the tenant's `DISBURSEMENT_PAYMENT_WEBHOOK_ROLE` role;
  4. the payment request identified by `requestId` belongs to the same tenant (`granter_id`).
     This prevents a finance user of tenant A acting on tenant B's disbursements.

Processing (single transaction, row locked with `SELECT … FOR UPDATE` on the payment request):

| Current request status | Disbursement state | Webhook `PAID` | Webhook `FAILED` |
|---|---|---|---|
| `SUBMITTED` / `PENDING` | ACTIVE | Fill actual row; move ACTIVE → CLOSED; request `PAID` | request `FAILED`; notify owner |
| `PAID` / `FAILED` (same status) | any | No-op, `200` (duplicate) | No-op, `200` |
| any non-terminal | already CLOSED (manual) | Request `PAID` with note "already recorded manually"; **no second actual row** | Request `FAILED`; log |
| `CANCELLED` | any | Store payload, `200`, no workflow change | same |

Filling the actual row on `PAID` mirrors `saveDisbursement`:

- Use the empty row created on ACTIVE (create one if missing).
- `actualAmount = paidAmount`, `disbursementDate = paidOn`, `otherSources = null`,
  `note = "Paid via payment integration. Ref: {paymentReference} (ext: {externalReference})"`,
  `createdBy/updatedBy = finance user id`, `status = false`, `saved = true`, keep `orderPosition`.
- Then `DisbursementWorkflowService.move(id, activeStateId, closedStateId, financeUserId, note)`,
  where the target is the ACTIVE state's forward transition to the CLOSED-internal state
  (`workflow_status_transitions`).
- **Actor attribution:** the authenticated finance user. History/emails show
  "Recorded by <Finance user> — payment ref …".
- If `paidAmount` differs from `requestedAmount`, record the paid amount and add the difference to the
  note.

### 4.7 Backend file checklist

- `entities/DisbursementPaymentRequest.java`, `PaymentRequestStatus.java`
- `repositories/DisbursementPaymentRequestRepository.java`
- `services/DisbursementWorkflowService.java` (extracted from controller)
- `services/PaymentIntegrationService.java` (+ async event listener)
- `controllers/PaymentWebhookController.java` (`/integrations/payments/webhook`)
- `controllers/DisbursementsController.java` — delegate move; add payment-request endpoints
- `controllers/AdministrativeController.java` (or new `IntegrationAdminController`) — admin endpoints
- `security/SecurityConfig.java` — extra filter chain; `security/webhook/*Authenticator.java`
- `utils/AppConfiguration` (or wherever constants live) — three config names
- `application.properties` — `gms.integration.webhook-base-url`

---

## 5. Frontend design (`anudan-app-app21/app21`)

### 5.1 Models & services

- `core/models.ts`: `PaymentRequest` (`id, requestUid, status, amount, externalReference,
  paymentReference, paidAmount, paidOn, failureReason, attempts, createdAt, submittedAt, completedAt`),
  `PaymentIntegrationSettings` (`enabled, apiUrl, webhookRole, webhookUrl`); optional
  `latestPaymentRequest?` on `Disbursement`.
- `core/disbursements.service.ts`: `getPaymentRequests(userId, disbursementId)`,
  `retryPaymentRequest(userId, disbursementId)`.
- `core/administration.service.ts`: `getPaymentIntegration(userId, orgId)`,
  `savePaymentIntegration(userId, orgId, settings)`.

### 5.2 Disbursement preview (`features/disbursements/disbursement-preview.*`)

- **ACTIVE state, integration in use:** "Payment status" card above the Record section —
  status chip (Pending / Submitted / Submit failed / Paid / Failed / Cancelled), external reference,
  submitted/updated timestamps, failure reason, attempt count.
  - Poll every ~30 s while `PENDING`/`SUBMITTED` (stop on terminal status or component destroy);
    when it turns `PAID`, reload the disbursement (it will now be CLOSED).
  - "Retry payment request" button for the ACTIVE-state owner when `SUBMIT_FAILED`/`FAILED`.
- **Manual recording:** remains available. While a request is `PENDING`/`SUBMITTED`, show a warning
  ("A payment is in progress in the external system; recording manually may duplicate it") and
  require confirmation (decision pending, §10).
- **CLOSED state:** show paid details (payment ref, paid on, recorded by) when closed via webhook.
- History tab: no change needed — automated closure appears through the normal snapshot/history.

### 5.3 Organization Administration

New "Payment integration" section/panel in `features/organization/administration/` (do not reuse the
generic `settings-panel`, whose single text input labelled "Time to run task" does not fit):

- Toggle: *Enable payment integration for disbursements*
- Input: *Payment API URL* (required when enabled; URL validation)
- Input/select: *Role allowed to post payment updates* (default `Finance`; ideally a select from
  tenant roles via the existing roles API)
- Read-only: *Webhook URL* to give to the payment system (with copy button) + short note on required
  headers (`Authorization: Basic …`, `X-TENANT-CODE`)
- Save → `PUT /admin/integrations/payment/...`; success/error notice in the panel's existing style.
- Visible to tenant admins of GRANTER organizations only (same guard as other admin panels).

### 5.4 Disbursements list (optional)

Small payment-status badge on rows in the approved (ACTIVE) tab.

---

## 6. Payment simulator (`tools/payment-simulator/`)

Python 3.12, standard library only (`http.server`, `threading`, `json`, `urllib.request`), so it runs
with no installs. Kept outside `src/`, so it is never packaged into the service jar.

```
tools/payment-simulator/
  simulator.py          # HTTP server + background dispatcher
  config.example.json   # template for config.json
  config.json           # webhook credentials per tenant (git-ignored)
  payments.json         # "database" (created at runtime, git-ignored)
```

Behaviour:

| Endpoint | Purpose |
|---|---|
| `POST /payments` | Validate body, store with status `ACCEPTED`, `externalReference = SIM-000NNN`, `dueAt = now + delay`; return `{externalReference, status}`. Same `requestId` twice → return the existing record (idempotent). |
| `GET /payments` | List all stored payments. |
| `GET /payments/{externalReference}` | Single payment. |
| `POST /payments/{externalReference}/complete` | Force immediate PAID callback. |
| `POST /payments/{externalReference}/fail` | Force immediate FAILED callback. |

- Background thread every few seconds: for due `ACCEPTED` payments, POST the webhook to `callbackUrl`
  with Basic auth + `X-TENANT-CODE` (from the request's `tenantCode`), status `PAID` (or `FAILED` per
  `--fail-rate`), a generated `paymentReference` (`UTR…`), `paidAmount = amount`.
- Callback result stored (`CALLBACK_OK` / `CALLBACK_ERROR` + HTTP status); failed callbacks retried a
  few times with back-off.
- State survives restarts (pending payments resume from `payments.json`).
- CLI: `python simulator.py --port 8090 --delay 300 --fail-rate 0.0`
  (`--delay 30` for quick demos). Credentials per tenant in `config.json`:

  ```json
  { "tenants": { "DEMO2": { "username": "finance@demo2.org", "password": "…" } } }
  ```

---

## 7. Configuration & demo setup

Commands run from the `gmsservice` repository root.

1. Run `db/2026-11-25-disbursement-payment-requests.sql` against the DB (`anudan2`).
2. In the tenant, pick a user holding the role that will post payment updates (e.g. DEMO2 "Finance (Central)").
3. Set `gms.integration.webhook-base-url` (default `http://localhost:8080`).
4. Copy `tools/payment-simulator/config.example.json` to `config.json` in the same folder and put that
   user's email/password under the tenant code (re-read on every callback, no restart needed).
5. Start the simulator: `python tools/payment-simulator/simulator.py --delay 30`.
6. Org Admin → Payment Integration: enable, API URL `http://localhost:8090/payments`, choose the role.
7. Create a disbursement, take it through review to final approval → observe `SUBMITTED`; after the
   delay the disbursement becomes CLOSED with the actual recorded.

---

## 8. Implementation order & verification

1. SQL script + entity/repository; settings constants and defaults.
2. Extract `DisbursementWorkflowService`; verify manual flow unchanged (parity check below).
3. Outbound trigger (async, after commit) + simulator `POST /payments`.
4. Webhook security chain + authenticator + processing; simulator callbacks.
5. Internal endpoints (payment requests, retry, admin settings).
6. Angular: models/services → admin panel → preview card/polling/retry → list badge.
7. Tests and end-to-end run.

Verification:

- Backend unit tests: webhook auth (bad password, wrong role, deleted user, tenant mismatch), PAID,
  FAILED, duplicate delivery, already-closed disbursement, unknown `requestId`, cancelled request.
- Service test: integration disabled → no payment row, behaviour identical to today.
- `mvn` build/tests; Angular `npm run build` + type-check + relevant specs.
- End-to-end demo with simulator (`--delay 30`), plus forced fail path and retry.
- **Parity check (integration OFF):** create → assign → review → approve → manual record → close
  yields same emails, notifications, history, snapshots and approved totals as before the refactor.

---

## 9. Hardening roadmap (later)

| Stage | Mechanism | Notes |
|---|---|---|
| v1 (now) | HTTP Basic with a tenant Finance user + `X-TENANT-CODE`; HTTPS in staging | Simple; tied to a human account (password change breaks callbacks). |
| Next | **Per-tenant API key** (`X-API-Key`), generated/rotated in Org Admin, stored hashed | Same strength as Basic over TLS, but decoupled from user accounts; revocable. |
| Recommended | **HMAC-signed webhooks**: `X-Signature = HMAC-SHA256(secret, timestamp + "." + rawBody)`, `X-Timestamp`; reject stale timestamps | Secret never sent; guarantees payload integrity and prevents replay. Same signing can be applied to outbound requests. Industry standard (Stripe, GitHub). |
| If required | Payload encryption (JWE) and/or mTLS | Only needed when sensitive data (e.g. bank account details) is sent or TLS terminates at untrusted intermediaries. |
| Outbound auth | API key / OAuth2 client credentials to the payment system | Store secrets per tenant, encrypted at rest. |

The `WebhookAuthenticator` interface (§4.6) lets these be added per tenant without touching webhook
processing or workflow code.

---

## 10. Decisions

Implemented with the recommended options (change if needed):

| # | Question | Implemented as |
|---|---|---|
| 1 | Manual recording while a payment is `PENDING`/`SUBMITTED` | Allowed, with a warning on the Record section and in the submit dialog. A later PAID webhook stores the payment but never records a second actual. |
| 2 | Sending a disbursement back out of ACTIVE while a request is in flight | Blocked (HTTP 409 with a readable message) while `PENDING`/`SUBMITTED`; allowed after a failure. `PENDING`/`SUBMIT_FAILED` requests are `CANCELLED` when the disbursement leaves ACTIVE. |
| 3 | Currency in outbound payload | `INR` (grants have no currency field). |

Also resolved: webhook auth = Basic with a tenant user holding the configured role + `X-TENANT-CODE`
(cross-checked against the request's tenant); automated closure attributed to that user; the DB script, docs
and simulator live in the `gmsservice` repository (`db/`, `docs/payment-integration/`, `tools/payment-simulator/`).

---

## 11. Implementation notes (as built)

Differences from the design above, and things worth knowing:

- **Webhook role is stored as a `roles.id`**, chosen from the tenant's roles in the admin panel
  (DEMO2's finance role is "Finance (Central)", so a name default would not have matched). The
  default is empty, which rejects every webhook call until a role is chosen.
- **Settings endpoints** are `GET/PUT /admin/integrations/payment/{userId}/{orgId}`; `orgId` must be the
  tenant in `X-TENANT-CODE` (GRANTER only). Like the existing settings endpoints, there is no
  server-side admin-role check.
- **Send/retry endpoint** is `POST /user/{userId}/disbursements/{id}/payment-requests/send`. It also
  sends a first request when the integration was switched on after the disbursement was approved.
  `SUBMIT_FAILED` retries reuse the same `requestId`; after `FAILED`/`CANCELLED` a new request is created.
- **No from-state validation was added to the general move** (§4.3 "Things to watch"): the global
  exception handler would have shown users a generic 500 where today the move succeeds. The strict
  check lives in `closeAfterPayment` only. The move now runs in one transaction.
- **Code map (backend):** `DisbursementWorkflowService` (extracted move + `closeAfterPayment`),
  `PaymentIntegrationService` (settings, create/cancel hooks, after-commit async submit, resend,
  notifications), `PaymentWebhookService` (callback processing), `PaymentWebhookController`,
  `security/webhook/*` (`WebhookAuthenticator`, `BasicAuthWebhookAuthenticator`),
  `SecurityConfig.webhookSecurityFilterChain`, `WorkflowActionNotAllowedException` (→ 409 with message).
- **Code map (frontend):** `payment-integration-panel.*` (Org Admin > Payment Integration),
  payment card + warnings in `disbursement-preview.*` (polls every 30 s while a payment is in progress
  and reloads when it turns PAID). The disbursements list badge (§5.4) was not built.
- **Tenant codes are not unique** in some databases (e.g. dev has several `F1`/`DEMO3` organizations).
  The webhook resolves tenants the same way login does, so it inherits that limitation.
- **Tests:** `PaymentWebhookServiceTest`, `BasicAuthWebhookAuthenticatorTest`,
  `PaymentIntegrationServiceTest` (Mockito, no DB). The existing `GmsserviceApplicationTests.contextLoads`
  fails independently of this work (the test JVM's `Asia/Calcutta` timezone is rejected by PostgreSQL).
