# NOVA PING Billing — Advanced Concurrency Test Plan

**Status:** test specification only; no production implementation.
**Target:** `feature/billing-integrity-v1` (PR #126).
**Execution boundary:** disposable PostgreSQL 17 in CI only. No deployed Supabase writes, provider calls, credentials, checkout, webhook endpoint, or real refund.
**Purpose:** close concurrency and recovery gaps not covered by the current SQL regression suite.

## 1. Existing evidence and limits

The current suite already covers:
- Two concurrent refund reservations competing for the same captured balance.
- Two concurrent inserts for one provider event identity (unique constraint permits one row).
- Two concurrent successful captures for one order (one capture survives).
- Two same-plan subscription grants serialized by a test-only per-user advisory lock.
- Sequential replay of a processed event and rejection of a mismatched digest.
- Rollback injection at five points inside one test-only PostgreSQL transaction.

These checks do **not** yet prove that two workers can safely execute the same production orchestration, that different success events cannot grant twice, or that a remote provider operation can be recovered after an ambiguous network result. The atomic helper is a session-local `pg_temp` simulation; it assumes a pre-verified provider result.

## Implementation progress

- **C01 and C02:** automated two-worker tests are present in `supabase/tests/billing_advanced_concurrency_v1.py`.
- **C03:** automated concurrent same-provider-event identity / different-digest test is present in the same test file. It verifies that the unique identity admits only one immutable digest, the conflicting insert is rejected, and order/transaction/subscription counts do not change.
- **C04:** automated tests exercise both notification commit orders. A success committed first leaves the order paid and causes a later failure notification to be ignored; a failure committed first closes the order and a later success is rejected while its event remains `received` for reconciliation.
- **C05:** automated tests cover a partial refund that must leave the capture/order active, then two independent workers completing valid refund reservations whose sum equals the captured amount. The parent transaction row lock serializes the results; the capture/order transition to `refunded` is asserted only after both refund results commit.
- **C06:** automated two-worker source-order entitlement replay test is present.
- **C07:** automated end-to-end test-only event-to-entitlement concurrency test is present. Two independent event workers for separate same-user/same-plan orders serialize on a per-user advisory lock and produce contiguous, non-overlapping periods whose total duration equals the two order snapshots. A different-plan purchase during an active entitlement is rejected with order, event, transaction, and subscription state unchanged. This is test-only orchestration on disposable PostgreSQL, not production code.
- **C08:** automated connection-loss tests terminate independent clients at five uncommitted checkpoints (event claim, capture insert, order paid, entitlement insert, event finalized) and assert full rollback. A separate committed-but-lost-response case retries the same event and verifies the existing entitlement is returned without duplicate effects. All helpers are test-only and run on disposable PostgreSQL. Both workers attempt an insert without relying on the advisory-lock path; the unique `source_order_id` constraint makes the second attempt wait and resolve to the existing subscription. Both sessions must return the same subscription ID, with one exact-duration row. This validates the database uniqueness backstop and a test-only `ON CONFLICT` replay pattern, not a production grant RPC.
- **C09:** automated test-only outbox/fake-provider test is present. The fake adapter records one operation under an immutable idempotency key; the test commits fake-provider acceptance, rolls back the local acknowledgement to simulate a lost response, retries with the same key, reconciles against the fake ledger, and confirms exactly one provider operation and one delivered outbox row. It performs no network I/O and does not implement a production outbox worker.
- **C10:** two independent workers execute a consistent event → order → refund → transaction (the refund trigger locks the parent transaction) → subscription sequence. A deliberately reversed refund/transaction acquisition creates a controlled cycle; PostgreSQL must abort exactly one whole transaction with SQLSTATE `40P01`, and the surviving transaction plus final row state are verified. This proves the database deadlock detector and the test harness, not a production retry policy.
- These are test-only simulations against disposable PostgreSQL 17. They do not implement provider signature verification or a production webhook receiver. C10 verifies the PostgreSQL deadlock detector and one test-only lock sequence; it does not prove every production code path follows that order or retries `40P01`/serialization failures.

## 2. Test scenarios to add

### C01 — Same event delivered to two workers simultaneously

**Setup:** one pending order and one `received` provider event with a fixed digest. Start two independent database sessions invoking the same test-only processing operation with the same event identity and digest.

**Expected:**
- Exactly one transaction/capture, one paid-order transition, and one source-order entitlement effect.
- The event ends in `processed`.
- Both workers return the same durable outcome, or the losing worker returns an explicit already-processed/idempotent result.
- No duplicate side effects and no unhandled deadlock.
- A retry after the first worker commits returns the prior outcome.

**Failure variants:** worker A aborts before commit; worker A loses its connection before commit. The second worker must be able to process the event after rollback, without partial rows.

### C02 — Two distinct success events target the same order

**Setup:** one pending order; two distinct provider event IDs and digests both refer to that order. Run both processing attempts concurrently.

**Expected:**
- At most one successful capture and one entitlement effect for the order.
- The order is paid once; `paid_at` is set once and remains immutable.
- The losing event is not silently marked successful. It is retained for safe reconciliation or classified as a conflict according to the eventual provider contract.
- No second provider transaction or second entitlement is created.

**Additional variant:** both events claim the same provider transaction ID. The test must prove provider transaction identity is unique within the provider's documented identity scope.

### C03 — Same event ID, different payload digest under concurrency

**Setup:** two workers submit the same `provider_code/provider_event_id`, but different payload digests.

**Expected:**
- One immutable event identity/digest wins insertion.
- The conflicting delivery is rejected and surfaced as a security/reconciliation anomaly.
- The original digest and event row remain unchanged.
- No order, transaction, or entitlement write occurs from the conflicting delivery.

### C04 — Out-of-order success and failure notifications

**Setup:** one pending order receives distinct success and failure events. Exercise both commit orders.

**Expected:**
- If success commits first, the later failure cannot downgrade the paid order or successful transaction.
- If failure commits first and the state is terminal under the selected provider contract, the later success must not silently reopen it; it must enter explicit reconciliation.
- Results must follow the selected provider's documented event ordering and status lookup semantics. Until a provider is selected, tests assert fail-closed behavior, not a provider-specific resolution.

### C05 — Two refunds complete concurrently

**Setup:** one succeeded capture of 1,000 minor units and two valid refund rows whose amounts together equal 1,000. Run both provider-result applications concurrently. Add an over-refund variant where their sum exceeds 1,000.

**Expected:**
- Successful refund totals never exceed the captured amount.
- The transaction/order become refunded only after successful refunds total exactly the captured amount.
- A partial refund leaves the transaction/order in their non-refunded state.
- Replaying either refund event does not count the refund twice.
- A failed refund releases its reservation according to the existing policy.

### C06 — Concurrent replay of one source order entitlement grant

**Setup:** one paid source order; two workers attempt the same entitlement grant simultaneously.

**Expected:**
- One durable grant/extension record tied to the source order.
- Both workers observe the same resulting entitlement.
- The plan duration is applied exactly once.
- The uniqueness invariant is the final defense even if a worker bypasses the expected advisory-lock path.

### C07 — Two orders and two event workers contend for one user entitlement

**Setup:** two distinct paid same-plan orders and distinct success events for the same user. Run event processing concurrently, not merely the isolated grant helper.

**Expected:**
- Both orders can be applied once.
- The entitlement periods are contiguous, non-overlapping, and equal the sum of the two duration snapshots.
- Lock acquisition follows one documented order and bounded retry behavior.
- A different-plan conflict leaves entitlement rows unchanged.

### C08 — Worker crash and retry boundaries

**Setup:** inject termination/connection loss before transaction start, after event row lock, after capture insert, after order update, after entitlement insert, and after event finalization but before commit.

**Expected:**
- Before commit: all database effects roll back together.
- After commit but before the worker receives the response: retry returns the committed result without duplicating effects.
- The test distinguishes a database rollback from a committed transaction with a lost response.
- No event remains indefinitely in `processing` without an explicit lease/recovery policy.

### C09 — Outbox dispatch and ambiguous provider response (fake adapter only)

**Setup:** model a durable outbox row and a fake provider adapter in tests. Simulate timeout after the fake provider has accepted a request but before the application receives the response.

**Expected:**
- The outbox operation remains durably retryable.
- Retries use the same provider idempotency key where supported.
- The fake provider records one logical operation, not multiple charges/refunds.
- A status lookup/reconciliation resolves the ambiguous outcome before local state is finalized.
- No real provider network call is permitted in this suite.

### C10 — Lock-order and deadlock regression

**Setup:** use at least two independent sessions. The test-only path acquires locks in this sequence: provider event → order → refund row → transaction row (the refund reservation trigger updates the parent transaction) → subscription. A second scenario deliberately reverses the refund/transaction pair: worker A holds the refund row while worker B holds the transaction row, then each requests the other's lock.

**Expected:**
- Two valid workers using the same sequence complete without a deadlock and preserve refund totals and entitlement state.
- The deliberately reversed path produces exactly one PostgreSQL deadlock victim with SQLSTATE `40P01`; the other transaction completes.
- The victim's entire transaction rolls back; no partial reservation or financial state remains.
- Process and lock waits are bounded so CI fails rather than hanging.
- A bounded whole-transaction retry policy remains a production requirement; this test does not implement or claim to validate that policy.

## 3. Test harness requirements

- Every scenario uses independent PostgreSQL sessions/processes; no single-session imitation of concurrency.
- Use deterministic barriers (advisory locks or explicit marker rows) rather than relying only on sleeps.
- Add bounded statement and process timeouts.
- Each test owns isolated fixture IDs and cleans up through a transaction rollback or disposable database reset.
- Assert final row counts, statuses, identity/digest immutability, sums, timestamps, and entitlement interval boundaries.
- Capture SQLSTATE and classify expected conflicts separately from unexpected database errors.
- Avoid asserting exact lock timing; assert ordering and final invariants.
- Keep provider signature verification and provider API behavior outside this PostgreSQL-only suite. Those require a separately selected provider's authoritative test vectors and sandbox contract.

## 4. Implementation order

1. C01 same-event two-worker processing.
2. C02 distinct success events for one order.
3. C03 digest conflict under concurrency.
4. C06 concurrent source-order grant replay.
5. C04 out-of-order success/failure.
6. C05 concurrent refund completion.
7. C08 crash/retry boundaries — automated test coverage added; production orchestration/recovery remains unimplemented.
8. C10 lock-order/deadlock tests — automated test coverage added; production retry orchestration remains unimplemented.
9. C09 outbox/fake-provider ambiguity tests — automated fake-adapter coverage added; production outbox/worker remains unimplemented.
10. C07 full event-to-entitlement concurrency — automated test-only coverage added.

C01–C10 are database-only test work. C09 uses only a fake adapter and disposable storage; it must not contact a real provider.

## 5. Exit criteria before any production orchestration

- All applicable scenarios pass repeatedly on PostgreSQL 17 with independent sessions.
- The tests fail when the relevant lock, uniqueness invariant, idempotency check, or rollback boundary is deliberately removed in a local mutation test.
- Every event outcome has a defined retry/reconciliation path.
- Provider-specific signature, replay-window, merchant-account, status-lookup, and idempotency rules are backed by authoritative documentation and test vectors.
- A separate security review approves the server-only execution boundary and secret handling.
- A separate explicit approval is obtained before any live migration, provider integration, or payment activation.

**This document does not authorize production code, live Supabase changes, provider onboarding, real payment/refund operations, or PR merge.**
