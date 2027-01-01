# NOVA PAY — Refund provider-event acceptance tests RPE-01..RPE-15

**Status:** test specification; SQL runner is blocked until the RPC and prerequisite schema proposals exist.  
**Target:** disposable PostgreSQL 17 only.  
**No production Supabase writes, provider calls or live refunds.**

## Test prerequisites

Apply, in order, to a disposable database only:
1. Billing core, integrity, state-transition and hardening migrations from PR #125/#126/#131.
2. Checkout-session proposal SQL from PR #132.
3. Payment-proof/account-environment proposal SQL from PR #132.
4. Refund provider-scope proposal in this branch.
5. The future executable RPC migration after independent review.

The test harness must create an isolated fixture user/order/capture/refund/event/verification receipt. Use test-only provider identifiers, deterministic amounts in integer minor units, and rollback/cleanup. Do not point the harness at the dedicated live nova-ping Supabase project.

## Acceptance matrix

| ID | Scenario | Setup / action | Required assertion |
|---|---|---|---|
| RPE-01 | Exact authenticated full-refund success | One pending full-value refund; event and immutable verification receipt match exact scope/digest; invoke RPC | Refund becomes succeeded, transaction refunded, order refunded, event processed, all in one commit |
| RPE-02 | Exact retry after success | Invoke same event/receipt again | Returns duplicate; no second state transition, ledger row or timestamp rewrite |
| RPE-03 | Two workers, same event | Two independent DB sessions invoke same event concurrently | One effective processing result; second returns duplicate; no deadlock or duplicate effects |
| RPE-04 | Receipt belongs to another event | Pass receipt ID from a different event | Reject; no refund, transaction, order or event mutation |
| RPE-05 | Digest mismatch | Receipt digest differs from persisted event digest | Reject/quarantine; original event and receipt remain immutable |
| RPE-06 | Provider/account/environment mismatch | Event/receipt/refund/transaction scope differs in one dimension | Reject; no financial state change |
| RPE-07 | Unknown provider refund ID | Authenticated event references no pre-bound local refund | Quarantine/reconciliation result; no amount-based or order-only fallback |
| RPE-08 | Duplicate scoped provider refund identity | Insert a second refund with the same provider/account/environment/refund-ID tuple | Unique constraint rejects it; existing row remains unchanged. Also verify the retained global index still rejects a duplicate refund ID across scopes until provider documentation authorizes relaxing it |
| RPE-09 | Partial refund unsupported in v1 | Refund amount is less than captured amount | Reject with partial_refund_unsupported; all rows unchanged |
| RPE-10 | Over-reservation race | Two independent sessions reserve refunds whose sum exceeds capture | At most one reservation commits; other fails; total active reservations never exceeds capture |
| RPE-11 | Provider failure outcome | Matching requested/pending refund receives authenticated failed outcome | Refund becomes failed; transaction and order remain succeeded/paid |
| RPE-12 | Late success after local failure | Refund is already failed, then a later success event arrives | No silent failed->succeeded transition; quarantine/manual reconciliation; no parent state change |
| RPE-13 | Duplicate event ID, different digest | Same scoped event identity arrives with a different raw-body digest | Security anomaly/quarantine; original event/receipt unchanged; no refund mutation |
| RPE-14 | Client-role invocation | Invoke RPC as anon/authenticated and attempt direct writes to event/receipt/refund ledgers | RPC execution and direct writes denied; no state change |
| RPE-15 | Atomic rollback at each boundary | Inject failure after refund update, after transaction update, after order update and before event completion | Entire transaction rolls back; no partial financial state or processed event remains |

## Required concurrency protocol

RPE-03 and RPE-10 are not valid as a single-session SQL script. The runner must use at least two independent PostgreSQL connections and explicit barriers:

- Session A starts transaction, invokes the RPC/reservation and holds the relevant lock at a test-controlled point.
- Session B attempts the competing operation and blocks.
- Release A; verify B observes the committed terminal state or fails the over-reservation guard.
- Repeat with A rollback to prove B can proceed safely.
- Apply a bounded statement timeout to detect deadlocks; capture SQLSTATE and verify all resulting rows.

A Python/psycopg or Node pg runner may orchestrate sessions, but the dependency/version must be pinned and the CI environment must provide PostgreSQL 17. Do not substitute sequential calls for concurrency.

## Test-fixture and assertion rules

- Use exact schema names and real trigger/function names from the applied proposal chain.
- Assert both expected state and unchanged state of every related row on negative paths.
- Verify successful-refund sum, active reservation sum, and captured amount using integer/bigint arithmetic.
- Assert the event verification receipt still matches the exact raw-body digest and provider scope.
- Assert no subscription entitlement is changed by this refund RPC; entitlement reversal/proration is outside v1 and requires separate product policy.
- Never treat a static grep, mocked test, or single-session script as PostgreSQL concurrency proof.
- Every test must run inside a disposable database; all valid fixture writes are rolled back or the database is discarded.

## Explicit coverage limits

- RPE-01..RPE-15 are acceptance definitions, not passing results.
- Provider signature cryptography, header canonicalization, key rotation and provider HTTP acknowledgement are outside SQL RPE; they require provider-specific signed-fixture/Edge Runtime tests after provider selection.
- No live provider refund or Supabase migration is part of this suite.
- The RPC itself does not contact a provider. Provider API calls happen outside the database transaction.
