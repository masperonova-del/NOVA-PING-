# NOVA PAY — Financial Reconciliation Decision Engine v1

**Status:** proposal and review specification only. This document does not authorize a production migration, provider integration, or payment operation.

## 1. Purpose

Define a deterministic server-side decision boundary that compares the complete payment evidence chain before an order can be finalized or an entitlement can be granted.

The engine must never infer payment success from a client response, a checkout redirect, an event name, a mutable `verified_at` timestamp, or a reconciliation task label.

## 2. Evidence chain and identity joins

A candidate payment is eligible for review only when the trusted server can establish all of the following:

1. **Order:** immutable order ID, user, plan snapshot, integer `amount_minor`, ISO currency, provider code, provider account key and environment.
2. **Checkout attempt:** exact `checkout_sessions.id`, order ID, attempt number, provider/account/environment and immutable provider session reference. An `unknown` attempt remains unresolved until independently reconciled.
3. **Authenticated event:** exact provider event row, scoped identity (provider + account + environment + provider event ID), payload digest and immutable verifier receipt for the same digest.
4. **Capture correlation:** an explicit, durable relationship between that authenticated event/receipt and the exact provider transaction/capture. Matching only on order ID is insufficient. The provider transaction ID and capture ID must be distinguished if the provider defines them separately.
5. **Financial match:** the provider-confirmed captured amount and currency must equal the amount and currency expected for the order under the provider's documented semantics. Values are integer minor units; no floating-point comparison or implicit currency conversion.
6. **Provider state:** the trusted adapter must normalize the provider's documented terminal capture state. Only a confirmed successful capture is eligible. Pending, unknown, failed, cancelled, reversed, refunded or contradictory evidence is not a successful capture.
7. **Finalization:** a narrowly scoped server finalizer re-reads all evidence under transaction locks, performs the final state transition exactly once, creates the entitlement and records the immutable finalization in the same database transaction.

The provider adapter must derive account and environment from trusted server configuration. It must authenticate the exact raw request bytes before persisting an accepted verification receipt. SQL constraints can enforce relationships; they cannot prove signature authenticity or adapter correctness.

## 3. Decision matrix

| Condition | Decision | Order / entitlement effect |
|---|---|---|
| Every identity, session, receipt, capture, amount, currency and terminal-status check matches | `ELIGIBLE_TO_FINALIZE` | Finalizer may attempt one atomic finalization |
| Provider lookup is pending, unavailable, or the checkout attempt is `unknown` | `HOLD_FOR_RECONCILIATION` | Keep unpaid; no entitlement |
| Event is authenticated but cannot yet be correlated to one exact order/session/capture | `QUARANTINE_UNCORRELATED` | No financial mutation; manual/retry workflow |
| Provider/account/environment, order, session or transaction identity differs | `REJECT_IDENTITY_MISMATCH` | No entitlement; security/operations anomaly |
| Amount or currency differs, is absent, or cannot be represented exactly | `REJECT_FINANCIAL_MISMATCH` | No entitlement; manual review, never auto-correct |
| Authenticated events or provider lookups contradict one another | `MANUAL_REVIEW_CONFLICT` | Freeze finalization until authoritative evidence resolves conflict |
| Capture is partial, split, incremental, reversed, refunded or chargeback-affected and v1 rules do not explicitly support it | `UNSUPPORTED_FINANCIAL_FLOW` | No v1 entitlement grant; preserve evidence for review |
| A matching finalization already exists for the same order/capture | `ALREADY_FINALIZED` | Return the existing result; do not create another entitlement |
| A stale worker/lease attempts finalization or a required row changed before lock/re-read | `RETRY_STALE_STATE` | Roll back; re-read and retry through the durable queue |

A decision is an internal server result, not a client-supplied field. Only `ELIGIBLE_TO_FINALIZE` can reach the finalizer. Even then, the finalizer must repeat the checks while holding the relevant locks.

## 4. Blocking findings in the current proposal set

The reviewed proposal SQL exposes important gaps that must be resolved before treating the proof ledger as an executable financial gate:

### FRC-G01 — Refunded transaction is currently accepted as capture evidence

In `20261231_payment_proof_ledger_v1.sql`, `guard_payment_finalization_v1()` accepts transaction status `succeeded` **or** `refunded`. A refunded transaction is not a successful capture to authorize a new entitlement. v1 must require the exact capture-success state only; refunds and reversals belong to a separate post-capture adjustment flow.

### FRC-G02 — Receipt is not explicitly bound to the exact capture

The current finalization row references a transaction and an event-verification receipt. The guard checks that the receipt's event belongs to the same order and provider scope, but it does not prove that the event describes the referenced transaction/capture. Two different payment events for the same order could satisfy those broad joins. Add an immutable capture-evidence/correlation record that binds the exact event, receipt, checkout attempt, provider transaction identity and normalized capture facts.

### FRC-G03 — Checkout attempt is not part of transaction finalization identity

The event may carry a checkout-session reference, but the finalization guard does not prove that the capture belongs to the exact reserved checkout attempt. The capture-evidence relation must include and validate `checkout_session_id` and its order/provider/account/environment tuple. Late events from superseded or expired attempts must not silently authorize a different attempt.

### FRC-G04 — Provider status observations are not themselves a finalization proof

Status observations are append-only and scoped to provider/account/environment/transaction ID, but they are not directly linked to an order, checkout attempt, event receipt or finalization row. A trusted adapter must correlate the lookup response to the exact capture-evidence record. A generic `succeeded` observation is not enough.

### FRC-G05 — Capture/refund lifecycle is underspecified

The current proposal uses a single transaction status field. v1 should explicitly support only one full, single-capture payment per order unless a provider-specific specification and separate ledger model prove otherwise. Partial/multiple captures, refunds, chargebacks, reversals and disputes must be quarantined as unsupported rather than squeezed into the success state.

These are design blockers, not claims that a live payment system is currently exposed. The SQL remains a proposal under `docs/billing/proposals/`.

## 5. Proposed additive evidence model (design only)

Before writing migration SQL, review this logical relation:

`billing.payment_capture_evidence` (append-only, one accepted capture-evidence record per exact capture):
- `id`
- `order_id`
- `checkout_session_id`
- `provider_event_row_id`
- `verification_receipt_id`
- `provider_code`, `provider_account_key`, `provider_environment`
- `provider_transaction_id` and, where distinct in provider documentation, `provider_capture_id`
- `captured_amount_minor`, `currency`
- `normalized_capture_status` (v1 accepted value: `succeeded` only)
- `adapter_name`, `adapter_version`, `normalization_rule_version`
- `provider_occurred_at`, `recorded_at`

Required invariants:
- Composite identity matches the order and exact checkout attempt.
- Receipt references the same persisted event and digest, and the event is correlated to the same order/session.
- Capture identity is unique within provider + account + environment.
- Amount and currency exactly match the immutable order snapshot.
- Only the trusted server adapter can create evidence; client roles have no write path.
- Evidence is immutable. Corrections are new linked observations/anomalies, never edits.
- A finalization references the capture-evidence row, not merely an arbitrary receipt.
- A finalization can be created only once per order and capture, with entitlement creation in the same transaction.
- Finalizer locks order, checkout attempt, transaction/capture and evidence rows in a fixed documented order, then rechecks all predicates.
- The worker's lease token is checked before work, but database locks and unique constraints remain the final concurrency controls.

The first proposal-only SQL representation now exists at `docs/billing/proposals/20261231_financial_reconciliation_evidence_v1.sql`. It adds an immutable capture-evidence relation and makes finalization reference that evidence. It is still a review artifact, not a ready-to-apply migration; provider-specific capture identity semantics and the remaining race-safe finalizer must be reviewed before implementation.

## 6. v1 scope and explicit exclusions

**Supported target:** one order, one checkout attempt selected as authoritative, one full successful capture, one currency, one entitlement, one atomic finalization.

**Not supported without a separately reviewed design:** partial capture, multiple captures, split tender, incremental authorization, multi-currency conversion, refunds, partial refunds, chargebacks, disputes, reversals, chargeback representment and automatic entitlement revocation.

A refund or chargeback after successful finalization must not rewrite the original capture evidence or pretend that the original capture never occurred. It requires a separate append-only adjustment ledger and a separately defined entitlement policy.

## 7. Acceptance tests required before implementation

| ID | Fixture / attempt | Required result |
|---|---|---|
| FRC-01 | Exact full capture and all identities match | Eligible; one finalization and one entitlement |
| FRC-02 | Transaction status is `refunded` | Rejected as capture; no new entitlement |
| FRC-03 | Receipt is valid but belongs to another event for the same order | Reject exact-capture correlation |
| FRC-04 | Capture evidence points to another checkout attempt | Reject; no entitlement |
| FRC-05 | Event is from another provider account or environment | Reject identity |
| FRC-06 | Provider transaction/capture ID reused across different orders in same scope | Unique conflict; quarantine |
| FRC-07 | Amount differs by one minor unit | Reject financial mismatch |
| FRC-08 | Currency differs or is missing | Reject financial mismatch |
| FRC-09 | Provider status is pending/unknown/failed/cancelled | Hold or reject; no entitlement |
| FRC-10 | Authenticated event conflicts with later authoritative lookup | Manual review; no automatic finalization |
| FRC-11 | Late success arrives for an expired/superseded attempt | Reconcile exact attempt; never silently rebind |
| FRC-12 | Partial or multiple captures | Unsupported v1; no entitlement |
| FRC-13 | Duplicate webhook with same scoped ID and same digest | Idempotent; no duplicate evidence |
| FRC-14 | Same scoped event ID with a different digest | Security anomaly; no financial effect |
| FRC-15 | Two finalizers race on the same order | Exactly one commit; second returns existing result |
| FRC-16 | Finalizer crashes before commit | Full rollback; retry can safely complete |
| FRC-17 | Finalizer crashes after commit but before queue acknowledgement | Retry returns existing finalization |
| FRC-18 | Stale event-worker or reconciliation lease token | Fenced out |
| FRC-19 | Entitlement insert fails | Entire finalization transaction rolls back |
| FRC-20 | Client attempts to forge evidence or invoke finalizer | Permission denied |

Tests must run on disposable PostgreSQL 17 with synthetic fixtures. Add independent-connection tests for competing queue workers and competing finalizers; sequential SQL tests alone do not prove race safety.

## 8. Proposal SQL and current test coverage

The additive proposal creates `billing.payment_capture_evidence`, binds it to the exact order, checkout attempt, provider event, verifier receipt and transaction, enforces exact amount/currency and `succeeded` only, and requires finalization to reference that evidence. A provider status observation may be attached when the provider's official contract requires independent status lookup; when attached, its account, environment, transaction, checkout reference, status, amount and currency must match. The evidence table is append-only and client roles receive no insert privilege.

The fixture suite currently targets FRC-01 through FRC-08 and FRC-20 on disposable PostgreSQL 17. It does **not** yet prove independent-connection finalizer races, lease fencing during finalization, authoritative provider API semantics, signature verification, crash recovery after an external provider call, or refund/chargeback lifecycle handling. Those remain explicit gates.

## 9. Implementation gates

1. Review and approve this decision matrix and v1 exclusions.
2. Review provider-specific official documentation before defining capture status, identifiers, amount units, event semantics, lookup authentication and replay rules.
3. Design exact capture-evidence foreign keys and unique constraints against the current schema.
4. Add migration proposal and regression fixtures under `docs/billing/proposals/` only.
5. Add independent-connection tests for event queue claims, reconciliation claims and competing finalizers.
6. Run the complete disposable PostgreSQL 17 workflow and inspect the exact tested commit.
7. Keep production Supabase, live provider credentials, real payments and deployments outside this proposal stage.

## 10. Current validation boundary

The previous event-processing CI run validated the proposal migrations and sequential regression suites on disposable PostgreSQL 17. Its eight independent-connection scenarios covered checkout reservation/recovery, not event-worker races or finalizer races. No provider adapter, signature verification, live Supabase migration, deployment or payment was tested.

**Next technical checkpoint:** resolve FRC-G01 through FRC-G05 in a reviewed design before producing executable SQL. Do not describe the financial reconciliation engine as implemented or production-ready.


## 11. Checkout concurrency fixture compatibility

The existing CKS-08 disposable atomic-finalization fixture has been updated to satisfy the financial-evidence proposal: it now creates an exact checkout-session-bound transaction, provider event, verifier receipt, capture evidence, paid order, entitlement and finalization in one database transaction. This is a fixture update only. It does not implement or prove a production finalizer, and it does not substitute for competing-finalizer multi-connection tests.


## 12. Atomic finalizer design checkpoint

A source-backed design specification now exists at `docs/billing/NOVA_PAY_ATOMIC_FINALIZER_DESIGN_V1.md`. It records the confirmed order, transaction, checkout-session, subscription and finalization constraints; defines the six-ID evidence input; specifies row-lock/revalidation requirements; reuses the tested per-user subscription serialization policy; and defines rollback, idempotency and independent-connection acceptance tests.

This is deliberately a design artifact, not executable finalizer SQL. Source review exposed lock-order interactions between capture-evidence insertion, the finalization guard, order/session state triggers and per-user entitlement serialization. Those writers must be reviewed together before a finalizer is implemented. The finalizer remains unimplemented, and FIN-01–FIN-14 have not run. The existing CKS-08 fixture is not a substitute for those tests.

## 13. Verified-capture finalizer proposal checkpoint

A proposal-only function draft now exists at `docs/billing/proposals/20261231_atomic_verified_capture_finalizer_v1.sql`. It performs exact six-ID proof revalidation under a consistent row-lock order, serializes per-user entitlement decisions, and writes the paid order, entitlement, immutable finalization and completed checkout attempt in one transaction. Exact retries return the existing finalization; conflicting evidence is rejected.

The initial independent-connection tests are in `docs/billing/proposals/test_atomic_verified_capture_finalizer_v1.py`. The disposable PostgreSQL 17 workflow was extended to apply the SQL proposal and run those tests. This wiring is committed, but no passing CI run has yet been observed for the current head.

The initial tests cover exact success, idempotent retry, two concurrent connections, wrong capture rejection without partial state, and function privilege scope. They do not yet cover the full FIN-01–FIN-14 matrix, rollback injection, cross-order races, all plan-policy branches, or stale worker lease acknowledgments.

The same-plan extension / different-plan rejection behavior is copied from an existing disposable policy fixture and remains an unapproved product decision. This SQL is a test proposal only and must not be applied to live Supabase.

## 14. First successful finalizer proposal validation

GitHub Actions run **#49** passed on disposable PostgreSQL 17 at tested commit `827ea80b7b95bd82b8cc4a1510fd0ddbab693c26`. The complete proposal migration stack and all SQL regression suites passed, including all eight checkout concurrency/recovery tests and the initial finalizer test set.

Finalizer tests passed:
- FIN-01 exact evidence finalization;
- FIN-02 idempotent retry with one finalization/entitlement;
- FIN-03 two independent concurrent connections, one finalization and one entitlement;
- FIN-04 wrong capture identity rejected without partial state;
- FIN-13 execution privilege limited to service_role.

This validates only those tested disposable scenarios. It does not complete FIN-01–FIN-14, approve the proposed entitlement policy, authenticate any provider, or authorize production use. Run #49 is linked at https://github.com/masperonova-del/NOVA-PING-/actions/runs/53031166358.
