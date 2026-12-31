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
8. Apply the subscription policy in §3.1 under a per-user entitlement lock. Create exactly one entitlement effect for the source order; an event or order replay must never apply the duration twice.
9. Mark the provider event processed and commit.
10. Any error before commit rolls back all database effects. A retry must safely re-enter through the event idempotency check.

The database function should be private, narrowly executable by a trusted server role only, use a fixed safe search_path, schema-qualify objects, and reject missing authentication/authorization context as applicable. No public or authenticated-client RPC should be able to mark an order paid or grant an entitlement.

## 3.1. Subscription policy v1 — design contract

This policy is a product rule proposal for test planning; it is not an implemented grant path.

### Time model

- Store and compare timestamps as `timestamptz`; use UTC as the application/database contract.
- Entitlement periods are half-open intervals: `[starts_at, ends_at)`. The start instant is included; the end instant is excluded.
- A plan's snapshotted `duration_days` means an exact number of 24-hour days in v1, not a calendar-month calculation. The computed duration is `duration_days × 24 hours`.
- The server clock is authoritative. Client/device clocks never determine entitlement start or expiry.
- Example: a 30-day entitlement starting at 2027-01-01 00:00:00 UTC ends at 2027-01-31 00:00:00 UTC. The final included instant is immediately before the end timestamp.

### Purchase decisions

| Existing entitlement for the same user and plan | New paid order decision | New interval |
|---|---|---|
| No active entitlement | Grant | `[server_now, server_now + duration)` |
| Active entitlement, same plan | Extend | `[existing.ends_at, existing.ends_at + duration)` |
| Expired entitlement | Grant a new period | `[server_now, server_now + duration)` |
| Active entitlement, different plan | Reject/defer the new entitlement in v1 | No entitlement write |
| Paused/pending entitlement | Not representable in the current v1 schema; if such states are introduced later, reject/defer until explicitly specified | No entitlement write |

“Active” means `starts_at <= server_now AND server_now < ends_at` and `status = 'active'`. The current v1 schema supports only `active`, `expired`, and `revoked`; paused/pending subscription states do not exist and therefore cannot be tested or granted. V1 does not define pause/resume, overlapping plans, upgrades, downgrades, prorations, or automatic renewal. A different-plan purchase can be reconsidered only through a separately reviewed product rule.

For an active same-plan extension, the new period begins exactly at the existing exclusive `ends_at`; this preserves continuous access without overlapping periods. For an expired period, the new grant starts at server time rather than appending to a date already in the past.

### Idempotency and concurrency

- A paid source order may affect entitlement exactly once. Enforce this with a database uniqueness invariant keyed by the source order (or an equivalent durable grant/extension ledger).
- Replaying the same verified provider event, replaying the same paid order, or retrying after an uncertain server response must return the already-committed result; it must not add the duration again.
- Serialize entitlement decisions for the same user and plan using a documented per-entitlement lock. Re-read the current entitlement after acquiring the lock, then validate and write within the same database transaction.
- Two distinct paid orders for the same user/plan must serialize. If both are valid same-plan purchases, the second committed decision extends from the end produced by the first; it must not overwrite or overlap it.
- A conflicting different-plan purchase while an active plan exists must fail closed and leave all entitlement records unchanged.
- Lock acquisition, source-order uniqueness, and the entitlement write must be atomic with the payment-confirmation transaction. Never hold a database lock during a provider network request.

### Refund interaction — deliberately gated

V1 must not automatically revoke or shorten an entitlement merely because a refund event arrives. A refund can race with use of the entitlement or with a later extension, and blindly revoking the current entitlement could remove time paid for by another order. The provider-specific refund policy and the exact treatment of already-started or extended periods remain a separate approval gate. Until that policy is defined and tested, a successful refund updates refund/payment records only; entitlement correction requires a separately authorized, auditable decision. No automatic renewal or recurring charge is permitted by this policy.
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
- A new entitlement starts at server time; an active same-plan extension starts exactly at the previous exclusive `ends_at`; an expired entitlement restarts at server time.
- Different-plan purchases during an active entitlement and paused/pending entitlements fail closed without writes.
- Two distinct same-plan paid orders serialized concurrently produce adjacent, non-overlapping periods whose combined duration equals the sum of their snapshots.
- Replaying one source order or provider event does not extend an entitlement a second time.
- Duplicate webhook delivery creates no duplicate transaction, subscription, or extension.
- A refund does not automatically revoke or shorten an entitlement under v1 until the separate refund/entitlement policy is approved.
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
- Review and approve the subscription policy in §3.1, including the exact-24-hour duration convention and different-plan rejection rule.
- Add disposable-database tests for new grants, active same-plan extension, expired restart, different-plan rejection, duplicate-order replay, and two concurrent same-plan orders. If paused/pending subscription states are added to the schema later, define their transitions before testing or enabling them.
- Define a separate auditable refund/entitlement correction policy before implementing automatic entitlement changes after refunds.
- Confirm the exact transition semantics against the selected provider's real state model.
- Implement and review any future provider-specific orchestration only after authoritative provider and merchant-account requirements are available; keep its first implementation on disposable PostgreSQL/Supabase test infrastructure.
- The current two-session concurrency tests and rollback-injection simulation are test evidence only, not provider integration or a production orchestration implementation.
- Run the complete migration suite, SQL regression tests, and Supabase security review.
- Obtain a separate explicit review before any live Supabase migration or provider integration.

No schema changes, live Supabase writes, provider calls, Edge deployments, or Android changes are performed by this design document.


## 6.1 Hardening v2 follow-up (PR #131)

A separate draft branch, `feature/billing-hardening-v2`, adds a follow-up migration `20261231094000_billing_hardening_v2.sql`. It is intentionally layered after Billing Integrity v1 and is not applied to the deployed Supabase project.

The follow-up adds:
- Immutable transaction-to-order/provider/amount/currency identity. A provider transaction ID may be assigned once and is immutable thereafter; a verification timestamp is immutable once set.
- Immutable provider-event order binding once assigned.
- Immutable subscription owner, plan, source order, and entitlement interval after insertion.
- Additional order owner/plan snapshot/market immutability after payment activity begins.
- Initial-state guards preventing unsupported terminal states (for example failed/cancelled/expired/refunded orders and failed/cancelled/refunded transactions); verified `succeeded` captures and `paid` orders are allowed only when deferred consistency checks pass.
- Deferred commit-time checks: a paid order must have a succeeded/refunded capture; a succeeded transaction must carry verification evidence; a refunded transaction/order must have successful refund totals equal to the capture/order amount.
- A provider refund ID may be assigned once and cannot later be rebound.

A verified capture may exist while its order remains pending as a recoverable intermediate state; the existing order transition guard still requires a succeeded capture before the order can become paid. This is deliberate so a later server-side reconciliation process can finalize an order after an interrupted local update. The initial-state trigger therefore does not reject `succeeded` transactions or `paid` orders categorically: the deferred consistency checks validate the required verification evidence and matching capture at commit. A directly inserted `paid` order must have its successful capture present in the same committed transaction. This is a schema-level allowance for trusted server-side reconciliation/finalization, not permission for clients to set payment status.

The regression suite `supabase/tests/billing_hardening_v2.sql` covers these additional invariants and is included in the disposable PostgreSQL 17 workflow. CI must pass the full existing suite, including C01-C10, before this follow-up can be considered validated.

This migration is schema hardening only. It does not implement provider authenticity, merchant account verification, a production orchestration worker, outbox dispatch, remote reconciliation, or production refund execution. PR #131 remains a draft targeting `feature/billing-integrity-v1`; no live migration, provider activity, or merge is authorized by this work.


The v2 review also closes two additional integrity gaps:
- A transaction may enter `refunded` only in the same database transaction that moves its parent order to `refunded`. A paid order must still reference a `succeeded` capture; a refunded capture cannot leave its order marked paid.
- Orders, transactions, provider events, subscriptions, and refunds are append/transition-only: row deletion is rejected by triggers, and `service_role` is explicitly denied `DELETE` and `TRUNCATE` on those five ledger tables. This prevents deletion from bypassing deferred consistency checks.

The C05 test now commits the transaction/order refund transition atomically, matching the deferred cross-row invariant. The hardening regression suite also tests rejection of a refunded-transaction/paid-order mismatch, ledger row deletion, and retained `service_role` bulk-delete privileges. GitHub Actions run #160 passed the complete suite, including C01-C10, on disposable PostgreSQL 17. This remains CI evidence only; no live Supabase migration was applied.


The final static review also freezes the order price/idempotency/lifecycle snapshot at creation, permits provider identifiers to be assigned once but not rebound, and protects provider-event audit metadata/timestamps and refund reason/creation metadata from rewriting. Transaction and subscription creation timestamps are likewise immutable. The corresponding negative-path cases are included in `billing_hardening_v2.sql`.

GitHub Actions run #164 passed the full Billing SQL suite and C01-C10 concurrency suite on disposable PostgreSQL 17 at code commit `63ac8509aa275092cbfd4f2d96eba6f887d88088`. The review remains source-and-test based; it does not include a live catalog/ACL inspection or provider integration assessment.
