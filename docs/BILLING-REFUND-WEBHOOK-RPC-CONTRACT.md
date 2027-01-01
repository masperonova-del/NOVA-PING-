# NOVA PAY — Verified refund webhook RPC contract

**Status:** implemented as draft SQL on `feature/refund-webhook-contract-rpe-v1`; not deployed. The RPC assumes its caller has already verified the provider signature.

## 1. Trust boundary

The Edge Function is responsible for transport-level verification:
- Read the request body exactly once as raw bytes.
- Verify the provider signature and timestamp/replay window using the correct configured account secret.
- Compute SHA-256 from the exact raw bytes.
- Parse and normalize only the provider fields required for correlation and outcome.
- Never pass client-supplied `order_id`, `transaction_id`, amount, currency, user ID, or arbitrary metadata as mutation authority.

The database RPC accepts only a verified, normalized event. Calling the RPC is not itself proof of provider authenticity; execute permission must be restricted to `service_role`, and only the verified Edge Function may call it.

## 2. Proposed RPC

Name: `billing.process_verified_refund_provider_event_v1`

Proposed inputs:
- `p_provider_account_id uuid` — resolved from trusted server configuration
- `p_provider_event_id text` — provider event identity
- `p_payload_digest text` — lowercase SHA-256 hex of exact raw bytes
- `p_provider_refund_id text` — stable provider refund identity
- `p_outcome text` — normalized to `succeeded` or `failed`

Do not accept amount, currency, order ID, transaction ID, user ID, provider code, or environment as authoritative mutation inputs. Resolve the account's provider code/environment from the account registry. Resolve the refund by exact account-scoped provider refund ID, then derive its transaction and order from foreign keys.

Actual result is JSONB. Normal paths return `status` values `processed`, `duplicate`, `unmatched`, `ignored`, or `conflict`, with the event/refund identifiers where applicable. An unmatched event is retained as `failed` with `failure_code='refund_not_correlated'` and `retryable=true`. Digest collisions, inactive accounts, invalid arguments and invalid transitions raise SQLSTATE errors; the Edge Function must map them to safe HTTP responses without leaking SQL details.

## 3. Correlation race

A provider may emit a webhook before the create-refund response has been persisted locally. Therefore the contract must not assume the provider refund ID is always already bound.

If no exact refund match exists:
- Persist the event as a recoverable failed/unmatched event, associated with the verified account and immutable digest.
- Do not mutate any refund, transaction, order, or subscription.
- Return a retryable/unmatched result to the trusted worker path.
- Permit a same-digest retry from the failed event state after reconciliation has bound the provider refund ID.
- Never correlate using amount/currency alone.

The provider adapter must use a stable idempotency key for refund creation and persist the returned provider refund ID as soon as available. A reconciliation worker is a prerequisite for safely recovering unmatched events.

## 4. Idempotency and digest rules

- Event uniqueness is scoped by `(provider_account_id, provider_event_id)`.
- Same event identity + same digest + already processed => return `duplicate` with no financial mutation.
- Same event identity + different digest => security collision; do not overwrite the stored digest or mutate financial rows.
- Same digest in `failed` may be retried through the allowed event transition, after checking current correlation.
- A provider event must be associated with at most one refund and must not be rebound after processing begins.

## 5. Locking and atomicity

Required logical lock order:
1. Provider event row.
2. Parent order row (after a non-locking lookup establishes the candidate relationship).
3. Refund row.
4. Transaction row, acquired by the existing refund-reservation trigger when applicable.

All status changes and event finalization occur in one database transaction. Do not call the provider network from inside the SQL transaction.

Partial success:
- Mark only the matched pending refund as succeeded.
- Keep transaction `succeeded` and order `paid` while successful refunds are below the captured amount.
- When successful refunds exactly equal the captured amount, transition transaction `succeeded -> refunded` and order `paid -> refunded` atomically.
- If the total would exceed the captured amount, reject and roll back the whole event-processing transaction.

Failure:
- Only a `pending -> failed` refund transition is permitted.
- A late failure must never downgrade a succeeded refund.
- A late success after a terminal failed refund must not silently revive it; route it to reconciliation/manual exception handling.

## 6. Privileges and implementation requirements

- Use a non-exposed `billing` schema.
- If `SECURITY DEFINER` is necessary, set a fixed safe `search_path`, schema-qualify every object, avoid dynamic SQL, and validate the caller role explicitly.
- Revoke execution from `PUBLIC`, `anon`, and `authenticated`; grant only to `service_role`.
- Keep all provider secrets outside Postgres.
- Keep event payload storage to a strict allowlist; do not store raw body or signature headers.
- The RPC must be transactionally atomic and must not create subscriptions or extend entitlements as a side effect of refund events.

## 7. Blocking dependencies

This RPC is blocked until:
- PR #125 baseline, #126 integrity/state transitions, and #131 hardening are reviewed and integrated in the intended dependency order.
- Account/environment isolation migration is implemented and tested.
- Refund ID binding and unmatched-event reconciliation behavior are implemented.
- The RPE test suite passes on disposable PostgreSQL with independent sessions for concurrency tests.

No production migration, provider integration, Edge Function deployment, or live refund is authorized by this contract.
