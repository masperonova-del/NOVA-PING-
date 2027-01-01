# NOVA PAY — Webhook Authentication & Event Evidence Audit v1

**Status:** source audit / design findings only  
**Date:** 2026-12-31  
**Reviewed branch:** `docs/nova-pay-server-contract-v1`  
**Source set:** PR #125 core, PR #126 integrity/state transitions, PR #131 hardening v2, PR #132 checkout-session proposal.  
**Scope:** webhook authenticity, replay/deduplication, event evidence, account/environment binding, durable acceptance and financial-finalization trust boundaries.  
**Non-actions:** no provider selected, no provider documentation assumed, no code or migration applied, no Supabase writes, no deployment, no live payment.

## 1. Executive conclusion

The server contract correctly requires provider-specific authentication of the exact raw request, replay protection where supported, durable event receipt, order/session/account/amount/currency matching, and trusted finalization. The existing SQL provides useful event identity, digest, processing-state, order-binding and append-only protections.

**It does not yet implement webhook authentication or provide a complete durable authenticated-event record.** The checkout-session proposal binds an event to a session attempt, but it does not close the account/environment scoping and authentication-evidence gaps below. No webhook Edge Function or provider adapter exists in the reviewed PR #125 source set.

The design is not ready for provider integration until the provider's official webhook specification is selected and the account-scoped event identity and authenticated receipt model are reviewed.

## 2. Confirmed source facts

### Existing provider-event ledger

The core migration defines `billing.provider_events` with:
- `provider_code`, `provider_event_id`;
- nullable `order_id`;
- `payload_digest` constrained to lowercase 64-character SHA-256 hex;
- JSONB `metadata`;
- `processing_status`, `failure_code`, `received_at`, `processed_at`;
- unique constraint `(provider_code, provider_event_id)`.

The state-transition migration requires new events to start as `received`, constrains subsequent processing transitions, and makes provider code, event ID and payload digest immutable. Hardening v2 makes an assigned order binding immutable, checks terminal processing timestamps, and prevents ledger-row deletion.

The checkout-session proposal adds nullable `checkout_session_id` and validates that its order/provider match the event. It does not add provider account/environment or webhook-authentication evidence to `provider_events`.

### Existing financial identity scopes

The reviewed core schema also scopes these uniqueness constraints by provider code only:
- `orders(provider_code, provider_reference)`;
- `transactions(provider_code, provider_transaction_id)`;
- `provider_events(provider_code, provider_event_id)`.

The new checkout-session proposal introduces provider account/environment identity on orders and checkout sessions, but does not propagate that identity into these financial/event identities.

### Missing implementation

PR #125 contains read-only billing Edge Functions and shared HTTP helpers. The reviewed source set contains no webhook ingress, provider signature verifier, provider adapter, event processor, reconciliation worker or checkout endpoint. The SQL comments explicitly state that the state machine does not authenticate provider messages or orchestrate payment writes.

## 3. Findings

### WHA-01 — No webhook authentication implementation

**Severity: Critical blocker**

The contract describes raw-body signature/MAC verification, timestamp/nonce checks where supported, and rejection before financial state changes. No verifier or webhook ingress exists in the reviewed source set.

**Required before implementation**
- Select a provider and use only its official webhook specification.
- Verify the exact raw bytes and required headers using the provider's specified algorithm, canonicalization, encoding and key version.
- Resolve the expected merchant account and environment from trusted server configuration, not from untrusted JSON fields.
- Enforce provider-specific timestamp, nonce and replay rules where documented.
- Reject invalid authentication before inserting a financial event or invoking any financial write.
- Keep provider secrets in server-side secret storage; never log them or return them to Android.

Do not invent a generic HMAC scheme and assume it is compatible with a future provider.

### WHA-02 — Event identity is not account/environment scoped

**Severity: High — schema compatibility gap**

The current unique key is `(provider_code, provider_event_id)`. The checkout-session design introduces merchant account and sandbox/production binding, but the provider-event key remains provider-wide.

Provider event-ID uniqueness scope is provider-specific and has not been selected or verified. If a provider scopes event IDs by merchant account or environment, the current key can conflate unrelated events or cause false duplicate conflicts.

**Required decision**
- Confirm from official provider documentation whether event IDs are globally unique or scoped to an account/environment.
- If scoped, add immutable `provider_account_key` and `provider_environment` to event identity and use a corresponding unique constraint.
- Define a safe migration for the existing provider-only unique constraint; do not simply drop it without checking historical rows and the provider's identity semantics.
- Ensure duplicate handling distinguishes a byte-identical/redelivery event from the same event ID arriving with a different digest.

### WHA-03 — Account/environment binding stops short of the financial ledger

**Severity: High — cross-account collision risk**

The proposed order/session account binding is useful, but the existing order provider-reference, transaction provider-transaction-ID and provider-event uniqueness scopes do not include account/environment. The transaction and provider-event rows also have no first-class account/environment fields.

Before supporting multiple merchant accounts or both sandbox and production, propagate a stable opaque account key and environment through the order, checkout session, event, capture and any provider refund identity that requires it. Use those fields in uniqueness and match checks where the provider's identity scope requires them.

Do not store credentials in these identity fields. They are opaque configuration identifiers only.

### WHA-04 — No persisted authentication-verification receipt

**Severity: High — auditability gap**

The provider-event row records a digest and processing state, but no typed verification timestamp, verified account/environment, signature scheme/version, key identifier/version, provider timestamp/nonce evidence, or verifier result. A JSONB metadata field is not a substitute for a defined, immutable authentication receipt.

**Required design**
- Persist a minimal immutable verification record after successful authentication: verifier version, provider/account/environment identity, verification time, provider event timestamp where present, and safe key-version identifier where supported.
- Never persist signing secrets or reusable authentication material.
- Keep the verifier result distinct from event-processing status. An event can be authentic but not yet matched or processed.
- Restrict write authority to the trusted ingress/verification service.

### WHA-05 — Raw payload retention policy is unresolved

**Severity: High — evidence and privacy decision**

The schema stores a SHA-256 digest and JSONB metadata, not the exact raw request body. The server contract says original payload evidence is retained securely, but the current schema does not implement that requirement.

Choose one explicit policy before coding:
1. Store encrypted raw payload bytes in a tightly restricted server-only store with documented retention, access logging and deletion/retention controls; or
2. Store only the raw-body digest plus a normalized, redacted event representation, and explicitly revise the contract so it does not promise full raw-payload retention.

If the raw body is stored, hash the exact bytes used for signature verification. Do not parse and reserialize JSON before computing the evidence digest. Never put secrets or payment credentials in logs.

### WHA-06 — Duplicate event ID with a different body needs an anomaly path

**Severity: High — processing rule missing**

The unique constraint prevents a second row for the same current provider/event key, but the reviewed design does not define the behavior when a duplicate event ID arrives with a different payload digest.

Required behavior:
- Same scoped event identity + same digest: treat as a redelivery; do not repeat effects.
- Same scoped event identity + different digest: do not overwrite the original event or treat it as a harmless duplicate. Record a security anomaly through a separate restricted audit path and quarantine for investigation.
- Do not change the original event's immutable digest or normalized evidence.

The exact HTTP response for each case must follow the provider's documented retry behavior.

### WHA-07 — Durable receipt and worker-claim semantics are not implemented

**Severity: High — orchestration gap**

The schema supports event processing states and an index for `received`/`failed` rows, but no worker, lease, attempt counter, claim token, retry schedule, dead-letter policy or outbox is present in the reviewed source set.

Required behavior:
- Authenticate first, then durably persist the accepted event before acknowledging it.
- If persistence fails, return the provider-documented retryable response.
- Claim work with database-backed concurrency control, not process-local locks.
- Make processing idempotent and safe after worker crashes.
- Bound retries; preserve permanent mismatch/authentication failures for review.
- Alert on event age, repeated failure and backlog growth.

The final acknowledgement code and retry semantics must be provider-specific.

### WHA-08 — A verified timestamp is not proof by itself

**Severity: High — trust-boundary requirement**

Hardening v2 requires `transactions.verified_at` for a successful capture. That is a useful database guard, but a timestamp column cannot independently prove that provider authentication, order matching or amount/currency checks occurred.

Only trusted server-side code may write successful captures and paid orders, after verifying:
- provider/account/environment and event/session identity;
- order reference and ownership binding;
- provider transaction reference;
- exact integer amount and currency;
- terminal success semantics according to the provider;
- duplicate-capture and finalization constraints.

The database constraints remain a second line of defense; they are not a webhook verifier. No client role may invoke the finalization path.

## 4. Required event processing sequence

1. Route to a configured provider endpoint and resolve the expected account/environment from trusted configuration.
2. Enforce request-size, method and content-type limits.
3. Preserve exact raw bytes and required headers in memory for verification.
4. Verify provider authentication and freshness/replay rules using the provider's official specification.
5. Normalize the authenticated event and derive its scoped event identity.
6. Persist the authenticated receipt durably with immutable digest and account/environment identity.
7. Handle exact duplicate redelivery idempotently; quarantine identity/digest conflicts.
8. Acknowledge only after durable acceptance, using the provider's documented response semantics.
9. Process asynchronously with database-backed claims and retries.
10. Match the event to the exact checkout attempt/order and verify amount, currency and transaction identity.
11. Reconcile against the provider API when required by the provider's specification or when event state is ambiguous.
12. Commit capture, order and entitlement finalization atomically through trusted server-side code.

A redirect, Android callback, client-provided status, unsigned body or database timestamp alone never proves payment.

## 5. Required tests before provider sandbox approval

| ID | Scenario | Expected result |
|---|---|---|
| WH-T01 | Missing signature/authentication data | Rejected; no financial event or state change |
| WH-T02 | Invalid signature | Rejected before financial persistence |
| WH-T03 | Valid signature over different raw bytes | Rejected |
| WH-T04 | Stale timestamp or reused nonce, where provider supports these checks | Rejected according to provider policy |
| WH-T05 | Key rotation / old and new valid key versions | Only documented active/grace keys accepted |
| WH-T06 | Same event ID and same digest redelivered | One event identity; no duplicate effect |
| WH-T07 | Same scoped event ID with different digest | Quarantined anomaly; original evidence immutable |
| WH-T08 | Same provider event ID across two accounts/environments | Correctly separated or rejected according to documented provider scope |
| WH-T09 | Correct signature, wrong merchant account/environment | No capture or entitlement |
| WH-T10 | Correct signature, wrong order/session reference | Quarantined; no entitlement |
| WH-T11 | Correct signature, wrong amount or currency | Quarantined; no entitlement |
| WH-T12 | Persistence failure after successful authentication | Retryable provider response; no false acknowledgement |
| WH-T13 | Worker crashes after durable receipt | Retry resumes once; no lost or duplicate effect |
| WH-T14 | Two workers claim the same event concurrently | One effective processing result |
| WH-T15 | Late valid event from an older checkout attempt | Bound to original attempt; reconciliation policy applies |
| WH-T16 | Authenticated event with unsupported event type | Safely ignored/quarantined; no financial transition |
| WH-T17 | Raw payload retention/redaction | No secrets in logs; access and retention policy enforced |
| WH-T18 | Client attempts event/capture/finalization write | Denied; no entitlement change |

All tests must first use signed fixtures and disposable infrastructure. Provider sandbox end-to-end tests remain pending until an authorized provider setup exists.

## 6. Required next artifacts

Before writing a webhook implementation:
1. Select a provider only after confirming Gabon/XAF support and merchant eligibility through an authorized adult/company representative.
2. Attach the provider's official webhook documentation and record the exact signature, timestamp, event-ID, account, environment, retry and acknowledgement semantics.
3. Review a migration proposal for account-scoped event and transaction identities, immutable authentication receipts and evidence retention.
4. Implement a provider-agnostic ingress boundary with a provider-specific verifier adapter.
5. Add signed-fixture tests, replay tests, digest-conflict tests, account-isolation tests and worker crash/concurrency tests.
6. Keep sandbox validation separate from live provider activation.

## 7. Explicit non-actions

This audit did not select a provider, infer a signature format, add webhook code, add or apply a migration, change Supabase, deploy a worker, create merchant credentials, activate prices, or initiate a payment.
