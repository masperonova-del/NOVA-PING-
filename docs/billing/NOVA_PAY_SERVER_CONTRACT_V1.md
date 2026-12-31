# NOVA PAY — Server Payment Contract v1

**Status:** design specification only  
**Scope:** provider-agnostic server contract for NOVA PING billing  
**Parent:** `feature/billing-hardening-v2` (PR #131)  
**Non-goals:** live checkout, provider selection, production secrets, database migration, deployment, Android payment UI.

## 1. Security invariants

1. The authenticated user identity comes exclusively from the verified Supabase access token. Never accept a user ID supplied in the request body as authority.
2. The server resolves the plan, market, currency, amount, duration, and provider configuration from trusted server-side records. Client-supplied prices and durations are ignored or rejected.
3. Android may request checkout and read its own payment state. It cannot create a successful transaction, mark an order paid, activate a subscription, or call provider-verification internals.
4. An entitlement is granted only after an authentic provider confirmation has been verified and the financial state is committed by trusted server-side code.
5. All mutating operations are idempotent. Repeated requests and repeated provider events must not create duplicate orders, captures, or subscription periods.
6. Financial records are append/transition-only. Preserve provider references and immutable identity fields established by the database integrity migrations.
7. Provider secrets are server-only. Never ship them in Android, public app configuration, logs, analytics, or client-readable database rows.
8. Amount, currency, order reference, provider account, and event identity must agree before a payment can be finalized.
9. A provider timeout or ambiguous response is **unknown/pending**, not success and not proof of failure.
10. Refunds change financial and entitlement state only through a separately authorized, audited server workflow.

## 2. Trust boundaries

| Component | Permitted responsibility | Must never do |
|---|---|---|
| Android client | Ask for checkout; open provider checkout; read own order/subscription/history | Set price, payment status, provider verification, or entitlement |
| Checkout API | Authenticate; validate request; quote from active server catalog; create idempotent order; request provider session | Trust client amount or client user ID |
| Provider adapter | Translate the normalized request/response to one provider's API | Decide entitlement independently of verified provider state |
| Webhook ingress | Verify raw request authenticity; persist event durably; acknowledge safely | Trust an unverified JSON body |
| Event processor | Reconcile event against order/provider/amount/currency; finalize once | Process the same capture twice |
| Reconciliation worker | Resolve delayed/ambiguous provider states using authenticated provider queries | Infer success from a redirect or client callback |
| Entitlement service | Create/extend the subscription after a verified capture | Accept direct client writes |

## 3. Normalized API contract

These are proposed logical routes. Their concrete Supabase Edge Function names and deployment configuration must be decided in implementation review.

### 3.1 Create checkout

`POST /billing/v1/checkout-sessions`

**Authentication:** valid Supabase user access token.  
**Headers:**
- `Authorization: Bearer <access-token>`
- `Idempotency-Key: <opaque-client-generated-key>`
- `Content-Type: application/json`

**Request:**

```json
{
  "plan_code": "weekly",
  "payment_method": "provider-method-code",
  "return_context": "android"
}
```

The client does not send a plan UUID, market, currency, amount, discount, duration, entitlement expiry, provider transaction ID, or user ID. The public catalog currently exposes plan `code`, not plan UUID, so the request uses `plan_code`. The server resolves the plan and price from trusted records. Billing v1 currently supports only the `GA` / `XAF` catalog exposed by the existing read RPC; the client cannot choose or override either value. The server validates the active plan and eligible price for the configured market/currency/payment method.

**Success response (shape, not a promise of a selected provider):**

```json
{
  "order_id": "opaque-order-id",
  "status": "pending",
  "checkout": {
    "provider": "configured-provider-code",
    "url": "https://provider-hosted-checkout.example/...",
    "expires_at": "ISO-8601 timestamp"
  },
  "amount": 0,
  "currency": "XAF"
}
```

The example amount is a placeholder; production responses must contain the exact server-resolved integer minor-unit amount and currency. If the provider does not support hosted checkout, the adapter contract must define an equally secure provider-specific flow before implementation.

**Errors:** `401` unauthenticated; `403` user/account not eligible; `409` idempotency-key conflict with different request fingerprint; `422` inactive/unavailable plan or unsupported market/method; `429` rate limited; `5xx` temporary server/provider failure. A provider timeout after order creation returns a recoverable pending/unknown result and the same idempotency key must safely retrieve/reconcile the original operation.

### 3.2 Read an order

`GET /billing/v1/orders/{order_id}`

Requires authentication and ownership. Returns only the caller's order summary: order ID, status, amount, currency, plan label/snapshot, timestamps, and safe next-step guidance. Never return provider secrets, raw webhook payloads, internal risk signals, or another user's data.

### 3.3 Read current subscription

Use the existing authenticated read-only subscription RPC/wrapper where suitable. The result must be derived from server-controlled subscription records, not from client cache or checkout redirect parameters.

### 3.4 Provider webhook ingress

`POST /billing/v1/webhooks/{provider_code}`

No user JWT is required; provider authentication is mandatory and provider-specific.

Processing sequence:
1. Enforce request-size and content-type limits.
2. Preserve the exact raw request bytes needed for signature verification.
3. Verify signature/MAC using the provider's documented algorithm and secret; validate timestamp/nonce/replay window where supported.
4. Reject invalid authentication before any financial state change.
5. Validate event ID, provider account/environment, event type, order reference, provider transaction reference, amount, currency, and terminal provider status.
6. Insert the provider event using a unique provider + provider-account + event-ID identity. Duplicate delivery must be recognized without repeating effects.
7. Durably record receipt before acknowledging. Return the provider-required success response only after durable acceptance; if persistence fails, return a retryable error.
8. Process asynchronously or through a transactionally safe processor. Do not hold webhook acknowledgement open for lengthy downstream work.
9. Reconcile against the provider API for events whose authenticity or finality requires an independent lookup.
10. Record processed/failed state and a safe terminal error code. Never overwrite the original event evidence.

A valid signature alone does not prove that the event belongs to the expected order or has the expected amount/currency.

### 3.5 User return/deep link

The return URL is navigation only. It may carry an opaque order reference, but the app must then call the authenticated order-read endpoint. Query parameters such as `success=true`, provider redirect status, or a client callback are never payment proof.

## 4. Provider adapter interface

Implement one adapter per provider behind a narrow server-only interface:

- `createCheckout(orderSnapshot, idempotencyKey)`
- `verifyWebhook(rawBody, headers)`
- `normalizeEvent(verifiedEvent)`
- `fetchPaymentStatus(providerReference)`
- `requestRefund(...)` — deferred until refund policy and authorization are approved.

Normalized event fields:
- provider code and provider account/environment;
- provider event ID and event type;
- merchant/order reference;
- provider transaction reference;
- normalized status;
- amount in integer minor units;
- ISO currency code;
- provider event timestamp;
- verified-authentication result and verification metadata;
- original payload retained securely for audit, with secrets/redaction rules.

Provider-specific signatures, timestamp rules, amount formats, status mappings, and API semantics must be documented from the chosen provider's official integration guide. Do not invent a generic HMAC format and assume every provider uses it.

## 5. State and finalization rules

The database migrations define the authoritative allowed values and transitions. Before implementation, map this contract to the actual SQL enums/check constraints; do not add a parallel state machine in application code.

Logical lifecycle:
- Order: created/pending → paid, failed, canceled, or expired, subject to the database's allowed transitions.
- Capture: pending/unknown → succeeded or failed; succeeded is terminal except through the explicit refund flow.
- Subscription: inactive/pending → active → expired/canceled, according to the existing subscription policy.
- Refund: requested → pending → succeeded/failed, with successful refund and parent-order/transaction consistency committed atomically.

Required behavior:
- A verified successful capture may be durably recorded while its order remains pending during trusted reconciliation, as permitted by the current hardening model.
- The entitlement is not granted until finalization atomically validates the order/capture pair and writes the subscription.
- Repeated finalization returns the already committed result.
- A failed or canceled payment never grants entitlement.
- A late success after cancellation/expiry must enter explicit reconciliation/manual-review policy; it must not silently reactivate an entitlement.
- Partial refunds, chargebacks, disputes, and reversals remain unsupported until their business and database semantics are specified.
- Refund completion must update the capture and parent order consistently in one database transaction, as required by the hardening rules.

## 6. Idempotency and concurrency

- Scope checkout idempotency by authenticated user + operation + idempotency key.
- The current schema only enforces unique `(user_id, idempotency_key)`; it does not store a checkout request fingerprint. Add a durable fingerprint field or idempotency table before claiming that same-key/different-payload requests are detected.
- Define canonicalization over server-resolved plan, price, market, currency, payment method, and provider configuration; hash the canonical non-sensitive representation. Same key + same fingerprint returns the original order/session result; same key + different fingerprint returns conflict.
- Enforce uniqueness in the database, not only in process memory.
- Enforce provider event uniqueness in the database.
- Enforce one successful capture per order using the existing integrity constraint.
- Serialize finalization per order (database transaction/row lock or equivalent); never rely on a process-local mutex.
- Make subscription creation/extension idempotent and traceable to the source order/capture.
- Retry only transient failures with bounded exponential backoff and jitter. Permanent signature/identity/amount mismatches go to a quarantined failure state, not infinite retry.

## 7. Observability and privacy

Log correlation IDs, order IDs, provider event IDs, transition outcomes, retry counts, and safe error codes. Never log access tokens, provider secrets, full payment credentials, sensitive raw headers, or unnecessary personal data. Restrict raw provider payload access and apply retention/redaction rules before production.

Operational metrics: checkout creation success/failure, webhook authentication failures, duplicate event rate, event processing lag, pending-order age, reconciliation outcomes, finalization conflicts, refund outcomes, and provider API latency.

## 8. Acceptance test matrix

All tests must run in provider sandbox or disposable infrastructure until an authorized merchant setup exists.

| ID | Scenario | Expected invariant |
|---|---|---|
| PAY-T01 | Missing/invalid user token | No order or provider session created |
| PAY-T02 | Body contains another user ID | Ignored/rejected; authenticated identity remains authoritative |
| PAY-T03 | Client submits a forged amount/duration | Rejected or ignored; server catalog value wins |
| PAY-T04 | Inactive plan or missing market price | Checkout refused; no payable order/session |
| PAY-T05 | Same idempotency key + same request | Same logical order; no duplicate provider session/capture |
| PAY-T06 | Same idempotency key + different request | Conflict; original order unchanged |
| PAY-T07 | Provider create-session timeout | Pending/unknown; retry/reconcile safely; never mark paid |
| PAY-T08 | Invalid webhook signature | No financial state change |
| PAY-T09 | Stale/replayed webhook | Rejected or deduplicated; no duplicate effect |
| PAY-T10 | Duplicate valid event ID | One durable event identity and one effect |
| PAY-T11 | Correct signature, wrong order reference | Quarantined; no entitlement |
| PAY-T12 | Correct signature, wrong amount/currency | Quarantined; no entitlement |
| PAY-T13 | Success redirect without webhook/provider confirmation | Order remains pending |
| PAY-T14 | Valid verified capture | Capture recorded; finalization grants entitlement once |
| PAY-T15 | Two concurrent success events | One capture and one entitlement period |
| PAY-T16 | Delayed success after order expiry/cancel | Reconciliation/manual review; no silent activation |
| PAY-T17 | Provider says pending then later succeeded | Reconciliation finalizes once |
| PAY-T18 | Provider says failed | No entitlement |
| PAY-T19 | Worker crashes after event persistence | Retry resumes from durable event; no lost payment |
| PAY-T20 | Worker crashes during finalization | Atomic rollback or fully committed state; never partial entitlement |
| PAY-T21 | Another user reads order ID | No data disclosure |
| PAY-T22 | Refund succeeds | Refund + transaction + order consistency committed atomically |
| PAY-T23 | Duplicate refund event | No duplicate refund or state transition |
| PAY-T24 | Provider API unavailable during reconciliation | Remains pending/unknown; bounded retry and alert |
| PAY-T25 | Rate-limit checkout attempts | Controlled response; no duplicate orders or provider abuse |

CI must include SQL integrity tests, endpoint unit tests, adapter contract tests with signed fixtures, webhook replay tests, and concurrency tests. Sandbox end-to-end tests are a separate gate and must not be represented as passed until actually run.

## 9. Production gates — all required

- [ ] Authorized adult/company representative confirms merchant eligibility, account ownership, provider terms, and required legal/tax obligations.
- [ ] Provider selected after confirming Gabon availability, XAF collection/settlement, sandbox, webhook authentication, idempotency, refunds, fees, settlement timing, and support.
- [ ] Exact prices, tax/fee treatment, plan durations, renewal/cancellation policy, and customer disclosures approved.
- [ ] PR #125/#126/#131 reviewed and merged in the intended dependency order; no direct merge or live migration from this document.
- [ ] Database backup, migration preflight, rollback plan, and staging rehearsal completed.
- [ ] Supabase Data API exposed-schema configuration verified in dashboard; only intended public wrappers exposed.
- [ ] Checkout idempotency fingerprint persistence implemented and concurrency-tested.
- [ ] Provider account/environment binding and audit representation reviewed.
- [ ] Server-side checkout and provider adapter implemented with secrets stored server-side.
- [ ] Signed webhook ingress, durable event processing, reconciliation, and monitoring implemented.
- [ ] Sandbox acceptance matrix passed, including duplicate, mismatch, timeout, concurrency, and refund cases.
- [ ] Android UI integrated only after server contract is stable; no client-side entitlement authority.
- [ ] Production rollout approved by an authorized operator with a rollback and incident plan.

## 10. Current known blockers

At the time this specification was prepared, the read-only audit found: no selected provider, no active plan prices, no deployed billing Edge Functions, no checkout/order-creation endpoint, no webhook ingress, no reconciliation worker, no checkout request fingerprint in the current schema, and no sandbox end-to-end payment evidence. The hardening/integrity migrations were present in open draft PRs but not applied to the live `nova-ping` project. These are blockers, not completed capabilities.

**This document does not activate plans, configure a provider, deploy code, apply migrations, or initiate a payment.**
