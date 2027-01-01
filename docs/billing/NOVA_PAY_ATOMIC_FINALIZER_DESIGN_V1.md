# NOVA PAY — Atomic Verified-Capture Finalizer Design v1

**Status:** design proposal only. No executable finalizer is introduced by this document.
**Target branch:** `docs/nova-pay-server-contract-v1`.
**Database target for future tests:** disposable PostgreSQL 17 only.
**Explicit exclusions:** live Supabase, provider credentials, real payments, deployments, and production activation.

## 1. Decision

The finalizer must be a single database transaction that consumes one exact immutable capture-evidence record and creates, atomically:

1. the order transition `pending -> paid` with `paid_at`;
2. exactly one subscription sourced from that order;
3. exactly one immutable `payment_finalizations` row linked to the same transaction, verifier receipt and capture evidence;
4. the exact checkout attempt transition to `completed`.

A rollback at any point must leave none of these effects committed. A retry with the same complete identity tuple returns the already committed finalization; a retry with any different identity must fail closed.

This design does not authenticate provider messages. The trusted provider adapter must authenticate raw bytes and persist the verifier receipt before the finalizer is callable.

## 2. Source-confirmed schema constraints

Reviewed source on the PR #132 base branch confirms:

- `orders` supports `pending -> paid`; the order transition trigger requires `paid_at` and at least one `succeeded` transaction.
- `transactions` supports `pending -> succeeded`; the hardening trigger requires `verified_at` for a successful transaction and freezes its financial identity.
- `subscriptions.source_order_id` is unique and has a composite foreign key to the source order's user and plan.
- The subscription guard requires a paid order and an exact duration-derived period.
- The checkout-session state graph permits `ready|pending|unknown -> completed`; completed is terminal. A deferred constraint requires a paid/refunded order and a succeeded/refunded transaction.
- The financial-evidence proposal adds an immutable capture-evidence row binding order, checkout attempt, authenticated provider event, verifier receipt and exact successful transaction.
- The finalization ledger has unique order and transaction keys. The financial-evidence proposal adds `capture_evidence_id` and requires it to be non-null.
- A deferred finalization constraint requires the source-order subscription to exist by commit.

These are structural constraints, not proof that a provider signature was actually verified.

## 3. Required entry contract

The future server-only function should accept explicit UUIDs for:

- order;
- checkout session;
- provider event row;
- verifier receipt;
- transaction;
- capture-evidence row.

It must not accept a client-supplied `verified`, `paid`, amount, currency, provider account, or environment as authority. Those values must be read from locked database rows and compared.

The function should return the existing/new finalization ID and a stable result code such as `finalized` or `already_finalized`. It should not return secrets, checkout URLs, or provider payloads.

Execution must be revoked from `public`, `anon`, and `authenticated`, and granted only to the trusted server role. Use `SECURITY DEFINER` only with a fixed minimal search path and fully qualified object references.

## 4. Lock and revalidation protocol

Use one documented lock order for every finalizer invocation:

1. order row (`FOR UPDATE`);
2. exact checkout-session row (`FOR UPDATE`);
3. exact provider-event row (`FOR UPDATE`);
4. exact transaction row (`FOR UPDATE`);
5. exact capture-evidence row (`FOR UPDATE`);
6. verifier receipt row (read after the event lock; lock if a later schema permits mutation, although the receipt is append-only).

After acquiring locks, re-read and validate every join:

- all supplied IDs match the same order/session/event/receipt/transaction/capture tuple;
- event and receipt provider/account/environment and payload digest match;
- order, session, event, transaction and capture provider/account/environment match;
- event is bound to the exact order and checkout attempt;
- transaction references the exact checkout attempt and provider transaction identity;
- capture status and transaction status are exactly `succeeded`;
- transaction `verified_at` is present;
- captured amount and currency equal the immutable order snapshot and transaction values;
- checkout session has a provider session reference and is in `ready`, `pending`, or `unknown`;
- order is `pending` and has not expired or entered a terminal state;
- no refund, reversal, partial capture, or conflicting evidence exists under v1's single-full-capture scope.

Do not trust an earlier worker read or a queue task name as authorization. A queue lease is operational coordination; row locks, evidence joins, and uniqueness constraints remain the final safety boundary.

The existing capture-evidence insert guard locks order, session, event and transaction rows. The finalizer's lock order must remain compatible with that order. The existing finalization guard also re-reads transaction, capture evidence and order; those locks must already be held by the finalizer when it inserts the finalization row.

## 5. Entitlement policy and serialization

The existing disposable subscription-policy test serializes plan decisions per user using a transaction-scoped advisory lock derived from the user ID. A future finalizer must reuse the approved policy rather than inventing a separate extension rule:

- acquire the per-user advisory transaction lock before evaluating active entitlements;
- re-check whether this source order already has a subscription after acquiring the lock;
- reject multiple active plans or an active different plan;
- extend the same active plan from the latest active `ends_at`;
- otherwise start at the finalization timestamp;
- derive `ends_at` from the immutable order duration snapshot;
- insert exactly one subscription with `source_order_id = order.id`.

Hash collisions in the advisory-lock key may serialize unrelated users; they must not weaken correctness. The unique source-order constraint remains mandatory.

## 6. Atomic write order

After all locks and evidence checks pass, the future function should:

1. detect an existing finalization first; return it only when every supplied identity matches exactly;
2. reject an existing finalization whose order/transaction/receipt/capture tuple differs;
3. transition the pending order to paid and set `paid_at`;
4. acquire the user entitlement serialization lock and re-check the source-order subscription;
5. evaluate the approved plan policy and insert the entitlement;
6. insert the immutable finalization row, referencing the exact capture evidence;
7. transition the exact checkout session to completed;
8. return the finalization result.

The entire function call must execute in the caller's one PostgreSQL transaction. Any constraint, trigger, uniqueness, or insert failure must abort the entire transaction. Do not catch and suppress such failures inside a sub-block that could preserve partial writes.

The precise ordering of entitlement lock acquisition versus order/session locks must be confirmed against all future write paths before SQL is authored. No other writer may acquire these same row locks in a conflicting order.

## 7. Idempotency and conflict behavior

| Situation | Required behavior |
|---|---|
| Same exact six-ID tuple after a committed finalization | Return the existing finalization; no writes |
| Same order but different transaction, session, event, receipt or capture | Reject identity conflict |
| Another finalizer races on the same order | Serialize on order lock; exactly one inserts |
| Different orders for the same user race to grant entitlement | Serialize on the user advisory lock; apply the plan policy once at a time |
| Order is paid but finalization row is absent | Quarantine/investigate; do not silently create entitlement from incomplete evidence |
| Session is expired, failed, superseded or completed without matching finalization | Reject or manual-review; never reopen terminal session |
| Evidence is missing, mismatched, refunded, pending or contradictory | Reject/hold; no paid transition and no entitlement |

## 8. Mandatory disposable PostgreSQL 17 tests

The SQL implementation is not accepted until the following run on independent database connections:

- **FIN-01 exact success:** one finalization, one subscription, paid order, completed exact session.
- **FIN-02 duplicate retry:** same six IDs return the same finalization; counts remain one.
- **FIN-03 competing workers:** two independent connections invoke the same tuple concurrently; exactly one finalization and one subscription commit.
- **FIN-04 conflicting evidence race:** two workers use different transaction/capture identities for one order; at most one can commit and the other fails closed.
- **FIN-05 cross-order/session/event/receipt mismatch:** no financial state change.
- **FIN-06 wrong account/environment:** no financial state change.
- **FIN-07 refunded/pending/failed capture:** no finalization or entitlement.
- **FIN-08 expired/failed/superseded checkout session:** no finalization or entitlement.
- **FIN-09 active same-plan entitlement:** period extends from the latest active end.
- **FIN-10 active different-plan entitlement:** rejected with no subscription for the new order.
- **FIN-11 concurrent different orders for one user:** serialized policy result, no overlapping/contradictory active plan state.
- **FIN-12 rollback injection:** force entitlement or finalization insertion failure; order and session remain unchanged and no subscription exists.
- **FIN-13 client execution:** `anon` and `authenticated` cannot invoke the function or write proof/finalization rows.
- **FIN-14 crash/retry boundary:** simulate failure before commit, then retry; only the successful transaction's complete set is visible.

Sequential fixtures are necessary but insufficient. A test that calls the function twice in one connection does not prove concurrency safety.

## 9. Blocking reviews before executable SQL

1. Confirm all migrations from PR #125, #126, #131 and #132 are assembled in the exact CI dependency order.
2. Review every writer of orders, checkout sessions, transactions, capture evidence, subscriptions and finalizations for lock-order compatibility.
3. Confirm the product owner has approved the same-plan extension and different-plan rejection policy for this v1.
4. Confirm how a finalization task's lease is fenced and acknowledged; do not mark a task completed before the database transaction commits.
5. Run the full disposable PostgreSQL 17 workflow against the exact commit and inspect its logs.

Until those gates pass, the finalizer remains a design, not an implemented API. No live payment path is authorized.

## 10. Proposal SQL implementation checkpoint

A disposable-only SQL draft now exists at `docs/billing/proposals/20261231_atomic_verified_capture_finalizer_v1.sql`. It:

- accepts the six explicit evidence identifiers;
- locks order, session, event, transaction and capture in that order;
- checks the exact event digest against the immutable verifier receipt;
- requires a pending, unexpired order; an eligible nonterminal checkout attempt; a successful verified transaction; and exact provider/account/environment, amount and currency equality;
- rejects an existing refund record, a pre-existing entitlement without a finalization, and any conflicting prior finalization;
- serializes entitlement decisions with the same per-user advisory-lock strategy used by the existing disposable policy fixture;
- transitions order, inserts entitlement and finalization, and completes the exact checkout attempt in one function transaction;
- returns the existing finalization only for an exact six-ID retry;
- grants function execution only to `service_role`.

The function deliberately does not mutate event-job leases or acknowledge queue work. The worker must still finish its event/reconciliation job using the existing lease-token-fenced function, after the database finalization call commits. A stale worker may repeat the exact finalizer tuple safely, but it must not be allowed to acknowledge a newer lease.

## 11. Disposable test and CI wiring

A separate independent-connection test script now exists at `docs/billing/proposals/test_atomic_verified_capture_finalizer_v1.py`. It covers exact success, exact retry, two concurrent connections on the same capture, a wrong capture ID failing without partial state, and service-role-only execution privileges.

The PostgreSQL 17 proposal workflow now applies the finalizer proposal after financial-evidence SQL and invokes the new test script. A fresh CI run is required before these tests can be considered validated. The current script is an initial subset of FIN-01–FIN-14, not full acceptance coverage.

## 12. Explicit product-policy and safety limitations

The SQL draft encodes same-plan extension and different-active-plan rejection by mirroring the existing disposable subscription-policy fixture. That fixture is not product-owner approval. This policy must be explicitly approved or changed before any production design is accepted.

No production migration, live Supabase write, provider integration, credential, payment operation or deployment is included. The proposal is not production-ready. Provider authenticity remains the responsibility of a trusted provider-specific adapter, and service-role compromise remains outside the database's ability to prevent.

## 13. CI result — initial proposal tests passed

GitHub Actions run **#49** completed successfully on disposable PostgreSQL 17 at tested commit `827ea80b7b95bd82b8cc4a1510fd0ddbab693c26`:

- all seven existing Billing migrations applied;
- checkout-session, payment-proof, event-processing and financial-evidence proposal migrations applied;
- all corresponding SQL regression suites passed;
- all eight checkout concurrency/recovery tests passed;
- the atomic finalizer SQL proposal applied successfully;
- finalizer tests FIN-01, FIN-02, FIN-03, FIN-04 and FIN-13 passed.

The independent-connection race demonstrated exactly one finalization and one entitlement for two simultaneous calls using the same six-ID tuple. The exact retry returned the same finalization, and an unknown capture ID failed without partial writes.

This is an initial passing proposal test set, not full FIN-01–FIN-14 coverage and not production readiness. Rollback injection, concurrent different-order entitlement races, all plan-policy branches, expiry/refund permutations, and lease acknowledgment fencing remain untested. The same-plan extension/different-plan rejection rule still needs product approval.
