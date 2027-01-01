# NOVA PAY — Checkout Idempotency & Session Persistence Design v1

**Status:** Proposed design — documentation only  
**Date:** 2026-12-31  
**Parent review:** PR #132 — provider-agnostic server contract  
**Scope:** Checkout request identity, order idempotency, provider checkout-session attempts, recovery and concurrency.

## 1. Decision summary

Keep the financial order as the immutable commercial record. Persist the canonical checkout request fingerprint on that order, and model provider checkout attempts in a separate billing.checkout_sessions table.

Three identities must remain distinct:

1. Client idempotency key: identifies one logical checkout request from one authenticated user.
2. Billing order ID: identifies the server-priced purchase and its immutable plan, amount and currency snapshot.
3. Provider checkout-session reference: identifies one attempt to start payment at one provider merchant account and environment.

The existing unique constraint on orders(user_id, idempotency_key) remains the first concurrency gate. It is not sufficient by itself: a durable fingerprint must also be stored and compared. A provider session is an attempt associated with an order, not the order itself.

## 2. Existing schema facts confirmed from source

The reviewed core migration currently defines:

- orders.idempotency_key as required, 16–128 characters, unique per user.
- Immutable order identity in Hardening v2, including the idempotency key, price snapshot, owner, plan and lifecycle timestamps.
- orders.provider_code and orders.provider_reference, with provider-reference uniqueness when present.
- transactions.provider_transaction_id as a separate capture identity.
- Provider events deduplicated by provider code and provider event ID.
- No request fingerprint column, checkout-session table, provider-session reference, session attempt counter, or durable checkout recovery record.

The existing provider_reference must not silently be reused for a provider checkout-session ID. The integrity rules use it as the order's provider reference for transaction matching. A checkout-session reference is a different lifecycle object and needs an explicit field/table.

## 3. Required invariants

### 3.1 Client idempotency

For a given authenticated user and idempotency key:

- Same canonical request fingerprint: return/recover the same order and its current checkout operation.
- Different fingerprint: return 409 IDEMPOTENCY_KEY_REUSED; do not mutate the existing order or create another one.
- Concurrent identical requests: at most one order is created.
- Concurrent conflicting requests: at most one fingerprint wins; the other receives a conflict.
- A retry must not create a fresh order merely because the original HTTP response was lost.

The user ID is derived from the verified access token, never from request JSON.

### 3.2 Order identity

The order remains authoritative for user, plan ID and snapshots, server-resolved price, integer amount_minor, currency, market, client idempotency key, fingerprint and lifecycle timestamps. The client cannot set amount, currency, market, plan UUID, user ID, provider state, transaction identity or entitlement.

### 3.3 Provider session identity

Each session attempt is bound immutably to one order, provider code, opaque provider merchant-account/configuration identity, provider environment (sandbox or production), server-generated attempt number, server-generated provider idempotency key, optional provider checkout-session reference, and creation/expiry timestamps.

The account/configuration identity is an opaque non-secret identifier, not an API key, password, signing secret or credential. This design does not select a provider or prescribe a provider-specific signature format.

### 3.4 Financial finalization

A session being created, ready, opened, redirected from, expired or marked paid by the client is never proof of payment. Only an authenticated provider event or trusted provider status lookup may establish capture evidence. Existing verified-capture and paid-order constraints remain authoritative.

## 4. Canonical request fingerprint

Compute the fingerprint server-side only, after authenticating the user and resolving the requested plan and eligible price from trusted server configuration.

Recommended canonical semantic fields:

- Fingerprint schema/version, for example checkout-v1.
- Authenticated user ID or a user-scoped operation namespace.
- Normalized plan_code.
- Resolved internal plan ID and price-row ID.
- Resolved market and currency.
- Resolved integer amount_minor.
- Normalized payment-method code.
- Selected provider code.
- Opaque provider account/configuration ID and configuration version.
- API/operation version.

Canonicalization requirements:

1. Normalize case/whitespace only where the field's domain explicitly permits it.
2. Serialize fields in a fixed, versioned order and unambiguous encoding (canonical JSON or length-prefixed fields).
3. Hash the canonical bytes with SHA-256.
4. Persist the fingerprint version and digest; do not rely on re-creating an old canonicalization algorithm after it changes.
5. Never include raw credentials, card/bank details, OTPs, secrets, full webhook bodies, or unnecessary personal data.
6. Treat any change to a price row, amount, currency, payment method, provider account or provider configuration version as a different semantic request.

Non-semantic navigation metadata such as a UI screen name should not change the fingerprint unless it changes the payment operation. Store safe navigation context separately if needed.

The fingerprint is a consistency digest, not an authentication mechanism and not a substitute for provider signature verification.

## 5. Persistence model proposal

### 5.1 Add fields to billing.orders

Proposed fields:

- request_fingerprint_version — small integer or short version code, NOT NULL for new checkout-created orders.
- request_fingerprint — fixed-format SHA-256 hex digest, NOT NULL for new checkout-created orders.

Both fields are immutable after order creation, consistent with Hardening v2. Existing historical rows, if any, require a deliberate nullable/backfill rollout plan; do not invent fingerprints for legacy requests. Keep the unique (user_id, idempotency_key) constraint. A matching key with a mismatching fingerprint is a conflict, not an update.

A separate generic idempotency table is not required for v1 because the order already owns the user-scoped key and commercial snapshot. Future non-order operations should receive their own scoped records.

### 5.2 Add billing.checkout_sessions

Proposed logical columns:

| Field | Purpose |
|---|---|
| id | Internal UUID primary key |
| order_id | Required FK to one billing order |
| provider_code | Provider adapter identity |
| provider_account_key | Opaque merchant-account/configuration identity |
| provider_environment | Explicit sandbox/production namespace |
| attempt_number | Monotonic per-order attempt number |
| provider_idempotency_key | Stable key reused for retries of this exact attempt |
| provider_session_reference | Provider-issued checkout-session ID, nullable until known |
| status | Controlled session lifecycle state |
| checkout_url_ciphertext | Optional encrypted hosted URL only if provider cannot recover it safely |
| url_expires_at | Provider URL expiry, distinct from order expiry |
| created_at, updated_at | Audit timestamps |
| last_error_code | Safe normalized code; never raw secret-bearing provider response |

Do not store payment credentials, card data, OTPs, provider API secrets, signing keys, or unrestricted raw provider responses.

Suggested constraints:

- Unique (order_id, attempt_number).
- Unique provider session reference within provider + account + environment when non-null.
- Unique provider idempotency key within provider + account + environment.
- FK to order with delete restricted.
- Immutable binding of order/provider/account/environment/attempt/provider idempotency key.
- No client table privileges; access only through narrowly scoped server-side functions.
- Append/transition-only audit posture consistent with the existing billing ledger.

### 5.3 Session lifecycle

Proposed normalized states:

- creating: durable attempt recorded; provider creation request may be in flight.
- ready: provider session created and safe continuation data is available.
- pending: user may be completing payment; provider has not confirmed terminal capture.
- unknown: provider outcome is ambiguous, for example timeout after request; reconciliation required.
- expired: provider session expiry confirmed or safely elapsed under provider semantics.
- failed: provider definitively rejected session creation.
- completed: linked order finalized from verified capture.
- superseded: a newer attempt replaced this one under an explicit safe retry rule.

Do not treat unknown as failed. A timeout does not prove that the provider failed to create a session.

At most one non-terminal session should be active per order. The exact partial unique index/state set must be checked against PostgreSQL concurrency semantics during migration implementation. Serialize attempt allocation per order (for example by locking the order row); do not rely on an application-side count.

## 6. Checkout orchestration protocol

### Step A — Authenticate and resolve

1. Verify the Supabase access token.
2. Derive user ID from the verified token.
3. Validate idempotency-key format and length.
4. Validate plan_code and payment-method code.
5. Resolve active plan, active price, market/currency and provider account from trusted server configuration.
6. Compute the versioned request fingerprint.

No provider call occurs yet.

### Step B — Atomically reserve the logical order

In one database transaction:

1. Attempt to create the order using the user-scoped idempotency key and fingerprint.
2. On unique-key conflict, load the existing order under the same user scope.
3. Compare fingerprint version/digest.
4. If different, return a conflict without changing any record.
5. If identical, return the existing order/session state for recovery.
6. If newly created, create the first checkout_sessions row in creating state with a stable server-generated provider idempotency key and attempt number 1.
7. Commit before making the remote provider request.

Implement the insert-and-recover path with explicit SQL concurrency tests. Do not use a read-then-insert sequence without a unique constraint and conflict-safe handling.

### Step C — Create or recover the provider session

1. Call the provider adapter outside the database transaction.
2. Pass the same persisted provider idempotency key whenever retrying the same attempt.
3. If the provider returns a session, persist the provider session reference, expiry and normalized status.
4. Return only safe continuation data required by Android.
5. If the request times out or the connection drops, retain/mark the attempt as unknown and reconcile using the same provider idempotency key or provider lookup. Do not immediately create attempt 2.

If the process crashes after the provider creates a session but before the response is persisted, recovery must query/retry with the same provider idempotency key. This is why the key must be stored before the remote call.

### Step D — Client retry and recovery

For the same user/key/request:

- If order/session is creating or unknown, return a retryable recovery response and let the server reconcile.
- If session is ready or pending and still valid, return the same session continuation.
- If session is expired, verify expiry with provider semantics before replacement.
- If order is paid/refunded/failed/cancelled/expired, return authoritative state; do not create another attempt from that same idempotency key.

A deliberate new checkout request must use a new client idempotency key and still respect duplicate-active-purchase policy.

## 7. Retry, replacement and late-event policy

### Ambiguous provider outcome

Keep the attempt unknown. Query provider status or repeat session creation with the same provider idempotency key. Do not create a new attempt while the old one may still be payable. Escalate to manual review if provider semantics cannot establish the outcome.

### Definitively failed session creation

A new attempt may be created only after the provider response establishes that no payable session exists for the previous attempt. Allocate the next attempt number while holding the order lock.

### Expired session

A replacement is permitted only after expiry is confirmed and the prior session cannot still accept payment under the provider's documented rules. The new attempt gets a new provider idempotency key and attempt number; the order commercial snapshot and client request fingerprint remain unchanged.

### Late webhook from an older attempt

- Authenticate the webhook first.
- Match provider account, environment, session reference, order reference, amount and currency.
- Never discard a valid successful capture solely because its session is marked superseded.
- If a late success conflicts with a newer attempt or terminal order state, route it to explicit reconciliation/manual-review handling; do not silently grant a second entitlement or overwrite the ledger.
- Existing unique-capture and deferred constraints remain in force. Conflicting captures must be quarantined/reconciled, not force-written.

## 8. Provider account and environment binding

Provider code alone is insufficient when one provider can have multiple merchant accounts or environments.

Persist an immutable opaque provider_account_key and explicit environment for each session. At order creation, the selected provider/account binding must also be auditable. This can be represented by an immutable order-level provider configuration reference or a separately versioned server-side routing record; the final choice depends on the selected provider and merchant setup.

Never store provider secrets in these fields. Resolve credentials from server-side secret storage using the opaque account key. Webhook authentication and provider lookups must resolve to the same account/environment as the order/session. Cross-account and sandbox/production mismatches must be rejected before any financial state transition.

## 9. Privacy and client response

Android may receive order ID, normalized order/session status, server-resolved amount and currency, provider display name/code where appropriate, hosted checkout URL or continuation token only if safe and required, URL expiry and retry guidance.

Android must never receive provider credentials/signing secrets, raw webhook payloads, internal provider-account secrets, another user's order/session data, or unfiltered provider error bodies. Fingerprint internals are not needed by the client.

If a hosted URL must be persisted for recovery, encrypt it with server-managed keys, restrict reads to the server, rotate keys safely, and avoid logging it. Prefer provider-side session retrieval by opaque session reference when supported.

## 10. Required tests before migration approval

### Idempotency and race tests

- Same user, same key, same canonical request, sequential retry → one order and same response identity.
- Same user, same key, same request, concurrent requests → one order and one initial session attempt.
- Same user, same key, different plan → deterministic 409; no second order.
- Same user, same key, changed resolved price/amount → conflict; no silent repricing.
- Same user, same key, changed payment method/provider account → conflict.
- Different users, same key → isolated orders.
- Different keys, same user and same plan → distinct logical requests, subject to duplicate-active-purchase policy.

### Provider failure/recovery tests

- Provider timeout before session creation.
- Provider timeout after provider-side creation but before local persistence.
- Worker crash after attempt reservation and before provider call.
- Worker crash after provider response and before local persistence.
- Repeated worker retry uses identical provider idempotency key.
- Unknown outcome does not allocate a second active session.
- Expired-session replacement allocates exactly one next attempt.
- Definitively failed session may be replaced only under documented provider semantics.

### Event and account-binding tests

- Duplicate webhook delivery is idempotent.
- Same event ID under a different account/environment is not conflated.
- Wrong provider account or environment is rejected.
- Wrong session reference, order reference, amount or currency is rejected.
- Valid late success from a previous attempt enters reconciliation and cannot double-grant entitlement.
- Redirect/callback without verified provider capture cannot mark an order paid.

### Database invariants

- Session order/provider/account/environment/attempt identity cannot be rewritten.
- Provider session references and idempotency keys are unique in their proper scopes.
- Attempt numbers cannot race or duplicate.
- A session cannot be deleted to bypass audit.
- Client roles cannot insert/update/delete session or order records.
- Financial finalization still passes the existing Hardening v2 deferred checks.

All tests must run on disposable PostgreSQL with the full existing billing suite. Provider-specific sandbox tests are a later gate after an authorized provider and adult-managed merchant account exist.

## 11. Open decisions — deliberately not guessed

1. Provider and official idempotency semantics.
2. Whether provider session retrieval by idempotency key is supported after timeout.
3. Provider session expiry and whether payment can arrive late.
4. Whether hosted checkout URL is a bearer capability and must be encrypted/not persisted.
5. Merchant-account/configuration key lifecycle and rotation policy.
6. Whether the provider supports multiple concurrent sessions for one merchant order.
7. Policy for late successful payment after order expiry/cancellation.
8. Policy for distinct concurrent purchases by the same user.

These decisions require the selected provider's official documentation and product/merchant approval. Do not fill them with invented generic behavior.

## 12. Implementation gates

Do not write a migration until:

- this model is reviewed against the exact base, integrity and hardening migrations;
- provider-account/environment identity has a reviewed representation;
- provider idempotency and session recovery semantics are documented from official provider documentation;
- legacy-row rollout and rollback strategy is defined;
- same-key and session-race tests are specified;
- the migration is tested on disposable PostgreSQL with all prior billing tests.

No live Supabase migration, deployment, provider credential, payment activation or real transaction is authorized by this design.

## 13. Conclusion

Recommended v1 model: fingerprint on the immutable order plus separate append-only checkout-session attempts. Existing order uniqueness remains the first guard; the fingerprint supplies semantic conflict detection; the session table supplies recoverable provider-attempt identity. This closes the current design gap without confusing a provider checkout session with a financial capture or changing the financial ledger's authority.
