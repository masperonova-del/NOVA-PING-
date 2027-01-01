# NOVA PAY — Verified refund provider-event RPC contract v1

**Status:** source-backed design contract; implementation not yet written  
**Branch base:** PR #132 head docs/nova-pay-server-contract-v1  
**Scope:** process one already-authenticated provider refund event against one pre-existing local refund reservation.  
**Non-actions:** no provider selected, no provider credentials, no migration applied, no Edge Function, no production database write, no live refund.

## 1. Source baseline and prerequisites

Reviewed source:
- PR #125 Billing core: billing.refunds, billing.transactions, billing.provider_events.
- PR #126 integrity/state transitions: refund idempotency key, reservation serialization trigger, refund/transaction/order state transitions.
- PR #131 hardening: immutable refund identity, provider refund ID assignment-once, append-only financial ledgers and deferred full-refund consistency.
- PR #132 proposal chain: checkout-session identity and payment-proof ledger with account/environment-scoped order/event/transaction identities and immutable verifier receipts.

The proposed RPC MUST NOT be implemented against the live baseline alone. It depends on the complete disposable proposal chain and on the refund identity-scope proposal in this branch.

### Existing verified invariants

- Refund rows have a local idempotency key and a unique (transaction_id, idempotency_key).
- Refund reservations serialize through the parent transaction row and reject aggregate requested/pending/succeeded amounts above the captured amount.
- Allowed refund transitions are requested -> pending|failed and pending -> succeeded|failed.
- A successful refund cannot be changed back to failed.
- A transaction changes from succeeded to refunded only when successful refund amounts equal the captured amount.
- An order changes from paid to refunded only when the full capture is refunded and the transaction is refunded.
- The transaction and order refund transitions must commit together under PR #131's deferred consistency checks.
- Provider refund ID is immutable once assigned in PR #131.

### Missing or incomplete facts

- Core billing.refunds has a globally unique provider_refund_id, but no provider/account/environment columns.
- The PR #132 payment-proof proposal scopes orders, provider events and transactions, but does not propagate that scope into refunds.
- billing.provider_events has no typed normalized event type, normalized refund ID or normalized refund outcome.
- No refund webhook ingress, provider verifier, refund worker or refund RPC exists in the reviewed source.
- No provider has been selected, so event names, signature format, retry/acknowledgement semantics and refund-ID uniqueness scope are unknown.

## 2. Required call boundary

Proposed RPC:

~~~sql
billing.process_verified_refund_provider_event_v1(
  p_provider_event_row_id uuid,
  p_verification_receipt_id uuid
)
~~~

Proposed return shape:

~~~sql
table (
  result_code text,          -- processed | duplicate | ignored
  refund_id uuid,
  transaction_status text,
  order_status text
)
~~~

Only service_role may execute it. Revoke execution from PUBLIC, anon and authenticated. Place it in the private billing schema, use SECURITY DEFINER only because the server must cross private-ledger privilege boundaries, pin search_path = pg_catalog, fully qualify every relation/function, and review the function owner and grants. Never expose a client-callable wrapper.

The RPC takes only the IDs of persisted evidence records. It MUST NOT accept order ID, transaction ID, amount, currency, user ID, provider account, environment, or a client-selected state as mutation authority. Those values are loaded from immutable persisted rows and cross-checked. The verified normalized event fields are persisted by the trusted verifier/normalizer before processing.

## 3. Persisted evidence required before processing

The event row must carry:
- provider code, provider account key and environment;
- provider event ID and exact raw-body SHA-256 digest;
- normalized event type;
- normalized provider refund ID;
- normalized outcome (succeeded or failed);
- provider event timestamp when supplied;
- optional order/session correlation, immutable once assigned.

The linked immutable billing.provider_event_verifications receipt must match:
- exact event row ID;
- provider code, account key and environment;
- raw-body digest;
- successful verifier identity/version and authentication scheme;
- verification timestamp and any provider timestamp/key-version evidence supported by the selected provider.

A verifier receipt is a trusted server claim, not a cryptographic verification performed by SQL. The provider adapter must verify the exact raw bytes and provider-specific headers using the official provider specification before persisting it. Never invent a generic signature algorithm.

## 4. Refund correlation and matching

The normalizer supplies a provider refund ID only after authenticating the event. The RPC resolves the local refund using the exact provider/account/environment/refund-ID identity.

Required matches:
1. Event and receipt identities/digests/scopes match exactly.
2. Event type is one of the selected provider adapter's normalized refund-success or refund-failure types.
3. A local refund already exists and its provider refund ID was bound before the provider request.
4. Refund provider/account/environment match the parent transaction.
5. Parent transaction and order provider/account/environment match the refund.
6. Refund currency and amount match the captured transaction/order.
7. If the event already has an order or checkout-session binding, it matches the resolved refund's parent order/session.
8. The refund state is eligible for the requested transition.

No correlation by amount, currency, customer email, order amount, or "only refund pending" fallback is allowed. If the provider refund ID is missing, unknown, ambiguous or not pre-bound, quarantine for reconciliation; do not mutate a refund.

## 5. v1 refund policy boundary

**v1 processes full-capture refunds only.** The existing ledger can reserve multiple/partial refund amounts, but the product contract has not approved partial-refund entitlement semantics. Therefore this RPC rejects a refund whose amount is not exactly equal to the captured transaction amount, and it rejects any attempt that would coexist with another active/successful reservation.

Partial refunds, multiple partial refunds, reversals, chargebacks, disputes, fees and entitlement proration remain out of scope until product policy and accounting treatment are approved. Do not infer entitlement revocation or extension from a partial refund.

A failed provider outcome transitions only the matching local refund to failed; it never downgrades a succeeded refund or reverses a refunded transaction/order.

## 6. Atomic processing and lock order

The database operation is one transaction. No network request to the provider occurs inside it.

Required lock order:
1. Provider event row: FOR UPDATE.
2. Resolve the local refund and parent IDs with a non-locking lookup.
3. Parent order row: FOR UPDATE.
4. Refund row: FOR UPDATE.
5. Parent transaction row: acquired by the existing refund-reservation trigger when the refund status is updated; if the implementation needs an explicit lock, it must preserve this order and be proven against the trigger.

Do not lock transaction first. PR #126's refund trigger updates the transaction reservation version and is the serialization point for refund reservations. Keep the order -> refund -> transaction order consistent with the existing C10 lock protocol.

### Success path

- requested may first move to pending inside the same transaction; pending then moves to succeeded.
- The successful refund amount must equal the full captured amount for v1.
- Update the refund first. The existing reservation trigger locks/updates the transaction.
- Verify the successful-refund sum equals the captured amount.
- Transition transaction succeeded -> refunded.
- Transition order paid -> refunded.
- Mark the provider event processing -> processed in the same transaction.
- PR #131 deferred checks must pass at commit. Any exception rolls back every state change.

### Failure path

- requested -> failed or pending -> failed.
- Do not change transaction or order status.
- Mark the event processed only when the authenticated provider outcome has been durably handled.
- Never convert a previously succeeded refund to failed.

### Duplicate/concurrency path

- Same persisted event + same immutable receipt + already processed: return duplicate, with no writes.
- Two workers race on the same event: row locking serializes them; the second observes processed and returns duplicate.
- Event identity/digest collision: reject and route to a separate restricted anomaly/quarantine path; never rewrite the original event or receipt.
- A concurrent different refund reservation is serialized by the existing parent-transaction reservation trigger. Over-reservation must fail with full rollback.
- A committed processing event must not be silently stolen. Recovery/lease ownership belongs to the durable worker/lease layer; the RPC returns a retryable in-progress result unless a valid lease protocol is added.

## 7. Error contract

Use stable internal result/error codes, not provider-specific HTTP status assumptions:
- event_not_found
- verification_receipt_mismatch
- event_not_authenticated
- unsupported_event_type
- refund_identity_unmatched
- refund_identity_ambiguous
- provider_scope_mismatch
- refund_amount_or_currency_mismatch
- partial_refund_unsupported
- invalid_refund_state
- event_processing_in_progress
- event_digest_collision
- reservation_exceeds_capture

The Edge Function maps these to the selected provider's official acknowledgement/retry contract. SQL must not choose HTTP codes or acknowledge a webhook. Durable event acceptance and acknowledgement happen at the ingress boundary; processing is a separate operation.

## 8. Implementation gates

- [ ] Provider official documentation confirms event ID/refund ID uniqueness scope, event types, signature verification, retries and acknowledgement semantics.
- [ ] PR #132 account/environment proof-ledger proposal is reviewed as a dependency; no live migration.
- [ ] Refund identity-scope proposal and preflight tests pass on disposable PostgreSQL 17.
- [ ] The exact refund-ID pre-binding point is implemented and tested before any provider request.
- [ ] RPE-01–RPE-15 run against the actual RPC on disposable PostgreSQL 17.
- [ ] At least two independent PostgreSQL sessions prove same-event worker races and competing refund reservation races.
- [ ] Function ownership, SECURITY DEFINER search path, grants, RLS and service-role boundary are reviewed.
- [ ] Provider-specific signed fixture tests run after a provider is officially selected.
- [ ] No deployment or live migration until explicit approval.

**Current status:** contract only. No executable RPC, no provider integration, no PostgreSQL runtime pass, no Supabase mutation and no deployment.
