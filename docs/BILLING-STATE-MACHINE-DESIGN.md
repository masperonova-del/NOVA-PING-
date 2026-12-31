# NOVA PING Billing — State Machine and Atomic Orchestration Design

**Status:** design specification plus partial SQL transition guards; not an executable payment path.
**Scope:** database state transitions and transaction boundaries for a future provider integration.
**Safety boundary:** no provider is selected, no merchant account is verified, no payment credentials exist, and no live financial writes are enabled by this document.

## 1. Design principles

1. A state may move only along an explicitly permitted edge. Repeated delivery of the same verified event is idempotent.
2. Terminal states cannot be reopened. A retry after a terminal provider failure requires a new provider attempt and a new event identity where the provider contract permits it; it must not rewrite the old record.
3. The database is authoritative for order and entitlement state. Client redirects, SMS, screenshots, device time, and client-submitted status are never evidence of payment.
4. Provider authenticity and merchant-account identity must be verified server-side against the provider's documented contract before any database mutation is attempted.
5. A payment confirmation must commit the provider event, transaction, order transition, and entitlement grant in one database transaction or commit none of them.
6. A database transaction cannot make a remote provider call atomic. Provider status lookup and signature verification happen before the short database transaction; ambiguous outcomes remain pending for reconciliation.

## 2. Proposed transition graph

### Orders

| Current | Allowed next state | Conditions |
|---|---|---|
| created | pending | A valid provider checkout reference has been recorded. |
| created | cancelled, expired | Explicit local cancellation or server-side expiry policy. |
| pending | paid | A verified successful capture matches provider, merchant account, provider reference, amount, and currency. |
| pending | failed, cancelled, expired | Authenticated provider result or server-side expiry policy. |
| paid | refunded | Only after successful refunds cumulatively equal the captured amount. |
| failed, cancelled, expired, refunded | none | Terminal; never reopen or downgrade. |

A partial refund does not change the order to refunded; the order remains paid until the entire captured amount has been successfully refunded. The existing schema's refund reservations include requested and pending amounts, but only successful refunds count toward the final refunded state.

### Transactions

| Current | Allowed next state | Conditions |
|---|---|---|
| pending | succeeded | Provider-confirmed capture passes all reconciliation checks. |
| pending | failed, cancelled | Provider-confirmed terminal outcome. |
| succeeded | refunded | Successful refunds cumulatively equal the captured amount. |
| failed, cancelled, refunded | none | Terminal. |

A transaction represents one full capture in v1. Partial captures remain unsupported. A new provider attempt must not mutate a failed or cancelled transaction into a successful one.

### Refunds

| Current | Allowed next state | Conditions |
|---|---|---|
| requested | pending, failed | A validated refund request is accepted for processing or rejected. |
| pending | succeeded, failed | Provider-confirmed final outcome. |
| succeeded, failed | none | Terminal. A new attempt requires a new refund row and idempotency key, subject to remaining refundable balance. |

Requested and pending refunds reserve refundable capacity. Failed refunds release their reservation. Successful refunds permanently consume capacity.

### Provider events

| Current | Allowed next state | Conditions |
|---|---|---|
| received | processing, ignored | Event is claimed for processing or safely classified as irrelevant. |
| processing | processed, failed | All database effects commit, or the event is marked failed with a safe internal failure code. |
| failed | processing | Controlled retry after reconciliation; retain the same event identity and payload digest. |
| processed, ignored | none | Terminal. Duplicate delivery returns an idempotent result and causes no second financial effect. |

A repeated provider_code/provider_event_id with a different payload digest is a security/reconciliation anomaly, not a new event and not an update to the original event.

## 3. Atomic successful-payment orchestration

The future server-side operation must follow this sequence:

1. Verify the raw webhook signature, timestamp/replay policy, provider identity, and merchant-account identity outside the database transaction using the provider's documented protocol.
2. Parse and normalize only the minimum required fields. Never trust a client-supplied order status.
3. Begin a database transaction and lock the provider-event identity and target order in a consistent order. Enforce unique provider_code/provider_event_id and compare the stored payload digest.
4. If the event is already processed, return the prior idempotent outcome without writing a second transaction or entitlement.
5. Validate that the order is still pending, has not expired under the server's policy, and that provider code, merchant account, provider reference, amount, and currency match exactly.
6. Insert or validate the one full-capture transaction. Enforce uniqueness of provider transaction identity and one successful capture per order.
7. Transition the order from pending to paid, setting paid_at once. A conditional update must affect exactly one row; otherwise abort and reconcile rather than guessing.
8. Create exactly one subscription using the source order's owner, plan, duration snapshot, and server timestamps. If the product policy extends an existing subscription, define and test that extension rule separately before implementation; do not silently overwrite an existing entitlement.
9. Mark the provider event processed and commit.
10. Any error before commit rolls back all database effects. A retry must safely re-enter through the event idempotency check.

The database function should be private, narrowly executable by a trusted server role only, use a fixed safe search_path, schema-qualify objects, and reject missing authentication/authorization context as applicable. No public or authenticated-client RPC should be able to mark an order paid or grant an entitlement.

## 4. Locking and race handling

- Use one documented lock order for every writer, for example provider event → order → transaction → subscription/refund rows. All payment/refund paths must follow the same order to reduce deadlocks.
- Lock the order before validating and changing its state. A conditional state update is still required; a prior read alone is insufficient.
- Unique constraints remain the final defense against duplicate event IDs, provider transaction IDs, and source-order entitlement grants.
- Refund reservation must serialize on the captured transaction row. The current version-increment mechanism is a reservation conflict signal, not proof of a two-session stress test.
- Under SERIALIZABLE or REPEATABLE READ, serialization/deadlock failures must be retried as bounded whole-transaction retries. Never retry only the last SQL statement.
- Do not hold database locks while making network calls to a payment provider.

## 5. Required invariants

Before any write endpoint is approved, tests must prove:

- Every listed transition succeeds and every unlisted transition fails.
- Paid orders cannot regress to pending, failed, cancelled, or expired.
- A paid order has exactly one successful full-capture transaction.
- A transaction cannot become succeeded unless the provider identity, merchant account, order reference, amount, and currency all match.
- A subscription cannot be granted unless the matching order is paid in the same committed transaction.
- Duplicate webhook delivery creates no duplicate transaction, subscription, or extension.
- Reusing an event ID with a different payload digest is rejected and flagged for reconciliation.
- An out-of-order failure/cancellation event cannot downgrade a paid order.
- A failure at each intermediate orchestration step rolls back every earlier effect.
- Two simultaneous deliveries of the same event result in one committed entitlement.
- Two different success events for one order cannot create two captures or two entitlements.
- Concurrent refund reservations cannot exceed the captured amount; failed refunds release reserved capacity.
- A partial refund leaves the order/transaction in their non-refunded state; only a fully successful refund moves both to refunded.

## 6. Implemented database guard scope

Migration `20261231093000_billing_state_transitions_v1.sql` now implements the structural transition guards for orders, transactions, refunds, and provider events. It rejects unlisted transitions, prevents terminal-state reopening, requires a succeeded capture before an order can move to paid, requires successful refunds to cover the full capture before a transaction/order can move to refunded, and protects provider-event identity/digest and refund identity/terms from mutation.

The PostgreSQL 17 regression suite includes `supabase/tests/billing_state_transitions_v1.sql`, the two-session harness `supabase/tests/billing_concurrency_v1.py`, and `supabase/tests/billing_atomic_orchestration_v1.sql`. The concurrency harness exercises competing refund reservations, duplicate provider-event identities, and competing successful captures. The atomic test defines a session-local `pg_temp` simulation (not a production function or endpoint), injects failures after event claim, capture, order payment, entitlement creation, and event finalization, and checks that every intermediate write rolls back. It also checks exact-event replay and digest mismatch rejection. The complete PostgreSQL 17 test workflow passed on HEAD `db6cd2619ffd66683110fb328a8ce492f727b1c4`: push run `52947469816` and pull-request run `52947471411`.

The test-only orchestration simulation demonstrates PostgreSQL transaction rollback and event replay mechanics, but it is deliberately not a production implementation. It does not authenticate a provider, verify merchant-account identity, prove a provider response genuine, or implement a remote status lookup/reconciliation flow. A trusted server-side orchestration operation remains absent. The product rule for extending an already-active subscription is also unresolved; the test covers only a new entitlement from one paid order. These tests are not permission to enable checkout, webhook, refund, or entitlement write endpoints.

## 7. Implementation gates

This design is not yet a migration or endpoint. Before implementation:

- Select and contractually onboard a provider through an authorized merchant representative.
- Obtain authoritative provider documentation for webhook signatures, merchant/account identifiers, event ordering, retries, refund semantics, and status lookup.
- Resolve the existing product policy for extending an already-active subscription.
- Confirm the exact transition semantics against the selected provider's real state model.
- Implement and review any future provider-specific orchestration only after authoritative provider and merchant-account requirements are available; keep its first implementation on disposable PostgreSQL/Supabase test infrastructure.
- The current two-session concurrency tests and rollback-injection simulation are test evidence only, not provider integration or a production orchestration implementation.
- Run the complete migration suite, SQL regression tests, and Supabase security review.
- Obtain a separate explicit review before any live Supabase migration or provider integration.

No schema changes, live Supabase writes, provider calls, Edge deployments, or Android changes are performed by this design document.
