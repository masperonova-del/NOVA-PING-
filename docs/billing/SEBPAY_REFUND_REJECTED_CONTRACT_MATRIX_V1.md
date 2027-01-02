# SebPay refund rejected / aggregate contract matrix v1

Status: offline characterization plan only. This document does not define SebPay's public contract and does not authorize a production-code change.

## Scope

Characterize the existing NOVA PING refund webhook path across:
- `refund.approved` and `refund.rejected`;
- absent, null, zero, positive-partial and positive-full aggregate refund snapshots;
- duplicate delivery, stale events, local correlation failures and concurrent deliveries.

All fixtures must be synthetic. Do not call SebPay, use merchant credentials, mutate a live Billing database, or deploy migrations.

## Contract evidence boundary

The repository currently encodes these assumptions:
1. A webhook has `refund.payment_refund.status` equal to `partial` or `full`, with a positive numeric `amount` and non-empty `currency`.
2. A read-only payment snapshot has a non-null refund object with the same status, amount and currency as the webhook.
3. The SQL wrapper requires a positive aggregate amount and status `partial` or `full`, then compares the aggregate to the local sum of successful refunds.

These are implementation constraints, not verified statements about SebPay. The exact payload and read-after-rejection semantics remain unconfirmed until SebPay supplies an authoritative schema or signed example.

## Characterization matrix

| ID | Synthetic case | Current implementation expectation | Contract status |
|---|---|---|---|
| REJ-01 | First refund rejected; `payment_refund` absent | Parser rejects with `invalid_refund_event` (HTTP 400) | Provider shape unknown |
| REJ-02 | First refund rejected; `payment_refund: null` | Parser rejects with `invalid_refund_event` (HTTP 400) | Provider shape unknown |
| REJ-03 | First refund rejected; aggregate amount is 0 | Parser rejects because amount must be greater than 0 | Provider shape unknown |
| REJ-04 | First refund rejected; aggregate positive but local successful-refund total is 0 | SQL v2 rejects the aggregate mismatch; handler returns HTTP 503 | Depends on provider's aggregate semantics |
| REJ-05 | Refund rejected after an earlier successful partial refund; aggregate equals the earlier successful total and remains partial | Can pass the aggregate gate if the read-only provider snapshot agrees; v1 marks the current refund failed | Requires provider confirmation |
| REJ-06 | Refund rejected after an earlier successful refund; provider snapshot omits refund aggregate | Sandbox adapter rejects the snapshot or aggregate comparison | Provider shape unknown |
| APP-01 | Approved partial refund; aggregate equals local successful total after applying event | Expected to process if all identities and amounts match | Existing synthetic happy path |
| APP-02 | Approved full refund; aggregate equals captured amount and local successful total | Expected to process if all identities and amounts match | Existing SQL state-machine intent |
| REP-01 | Same event ID and same payload delivered again after processing | Expected duplicate; HTTP 200 | Existing handler behavior |
| REP-02 | Same event ID reused with a different payload digest | SQL rejects digest mismatch; handler returns HTTP 503 | Existing fail-closed behavior |
| STALE-01 | Rejected event arrives after the refund is already succeeded | v1 returns ignored; handler acknowledges HTTP 200 | Existing state-machine behavior |
| CON-01 | Two distinct successful refunds concurrently complete a capture | Must serialize and never exceed captured amount | Existing concurrency test should be run |
| CON-02 | A success event arrives for a refund already marked failed | v1 returns conflict; handler returns HTTP 503 | Retry-loop risk; policy needs design |
| COR-01 | Provider refund ID is not bound to a local refund in the merchant account | Returns unmatched; handler returns HTTP 503 | Retryability depends on provider policy |

## Required test layers

### TypeScript parser
- Preserve the existing positive-aggregate approval case.
- Characterize rejected events with absent, null, zero and positive aggregates.
- Assert the precise parser result; do not silently normalize unknown provider shapes.

### Sandbox snapshot adapter
- Test `refund: null`, absent `refund`, zero aggregate, positive partial and positive full.
- Test agreement and disagreement between webhook aggregate and read-only snapshot.
- Keep the adapter read-only and pinned to the sandbox origin.

### Orchestrator and HTTP handler
- Assert that no RPC is called after identity, amount, currency or aggregate mismatch.
- Assert the HTTP status for processed, duplicate, ignored, unmatched, conflict and thrown errors.
- Test the bounded-body path independently from refund-contract tests.

### SQL state machine
- Add synthetic cases for failed refund with zero successful aggregate, failed refund after prior partial success, and success-after-failure conflict.
- Verify transaction rollback on aggregate mismatch.
- Run the existing concurrency scenario in a disposable PostgreSQL database before treating it as verified.

## Open questions for SebPay

1. For `refund.rejected`, is `refund.payment_refund` always present?
2. If present, does its amount represent successful refunds only, and can it be zero?
3. What status is returned when no refund has succeeded: omitted, null, zero, `none`, or another value?
4. Does the payment lookup endpoint expose the same aggregate after a rejected refund?
5. What are the exact retry and acknowledgement expectations for webhook HTTP 4xx and 5xx responses?
6. Can a refund event be delivered before the payment lookup endpoint reflects the same state?

## Exit criteria before changing production logic

- Obtain an authoritative SebPay schema or signed sandbox examples for both approved and rejected events.
- Confirm the payment lookup response after first rejection and after a rejection following a partial success.
- Agree on terminal versus retryable treatment of `conflict` and `unmatched`.
- Add tests for confirmed provider shapes and run the TypeScript and SQL suites.
- Keep all changes on a feature branch and review through a pull request. No merge, deployment or live payment is part of this matrix.


## Retry and acknowledgement policy audit (static code review)

### Observed current behavior

| Outcome | SQL / orchestration behavior | HTTP handler behavior | Operational interpretation |
|---|---|---|---|
| `processed` | Event persisted as processed | 200 | Acknowledge |
| `duplicate` | Same event identity and digest already terminal | 200 | Acknowledge |
| `ignored` | Stale failure after success is persisted as processed/ignored | 200 | Acknowledge |
| `unmatched` | V1 stores event as failed with `refund_not_correlated`; v1 returns `retryable: true`. The orchestration layer currently reduces this to status `unmatched` and discards the retryable field. | 503 | Retry requested, but retry policy is not represented explicitly in the TypeScript result |
| `conflict` | V1 stores event as failed with `refund_terminal_conflict`; no retryable flag is returned. A repeat with the same event ID/digest remains eligible for processing and reaches the same conflict branch. | 503 | Repeated delivery can create a retry loop without a state transition or operator resolution |
| thrown error | Database/provider/validation error is surfaced to the handler as a generic reconciliation failure | 503 | Retryable versus terminal is not distinguished |

### Design recommendation (not implemented)

1. Keep `unmatched` retryable only when the missing local correlation may legitimately appear later (for example, delayed local persistence). Add bounded retry/backoff and an operational alert/dead-letter threshold; do not retry indefinitely.
2. Treat `conflict` as a durable manual-review condition, not as an ordinary transient failure. Before acknowledging it with HTTP 2xx, persist a dedicated terminal/quarantined event state and enough non-sensitive reason metadata for operators. If the current schema cannot represent that state, design and test the schema change first.
3. Do not simply change the handler to return 200 for every `conflict`: the current SQL result does not prove that the event has been durably quarantined in a distinct terminal state, and a 2xx could suppress provider retries while leaving the discrepancy operationally invisible.
4. Do not use HTTP 4xx for a transient `unmatched` condition unless SebPay's retry contract explicitly says it retries that class. Confirm provider retry semantics before final status mapping.
5. Introduce an explicit result classification such as `retryable`, `terminal_manual_review`, and `acknowledged` only after database state transitions, monitoring, and tests agree. Avoid inferring retryability from an HTTP status alone.

### Required synthetic handler tests

- `unmatched` returns the documented retry response and preserves a retryable classification.
- `conflict` is not acknowledged until a durable manual-review/quarantine record exists.
- Replaying a quarantined conflict does not repeat financial mutation and returns the same terminal classification.
- A transient provider lookup/network failure remains retryable.
- A permanent identity/digest mismatch is surfaced distinctly and alerted, without leaking internal details to the provider.
- Verify the actual provider's retry schedule and acknowledgement contract before adopting any HTTP response policy.

### Important boundary

The above is a design assessment based on the current repository code. It is not evidence of SebPay's webhook retry schedule, and it does not establish that SebPay will retry either HTTP 4xx or HTTP 5xx responses.


## Provider-event quarantine schema design (static audit; not implemented)

### Current schema constraints confirmed from migrations

The initial `billing.provider_events` definition and subsequent guards establish:
- `processing_status` CHECK permits only `received`, `processing`, `processed`, `ignored`, `failed`.
- The transition trigger permits `received -> processing/ignored`, `processing -> processed/failed`, and `failed -> processing`.
- New provider events must be inserted as `received`.
- `metadata` and `received_at` are immutable; `processed_at` is immutable once set and is valid only for `processed`.
- The deferred terminal-state trigger requires `processed_at` when status is `processed`.
- The ledger is append/transition-only; DELETE is blocked and revoked from `service_role`.
- RLS is enabled and client roles have no table privileges. The private refund RPC is executable only by `service_role`.

There are currently no retry-attempt, next-retry, quarantine timestamp, or manual-resolution columns. The event status CHECK and transition trigger must both change before a quarantined state can be written.

### Proposed additive migration boundary

Proposed migration name: `20270102001000_billing_provider_events_quarantine_v1.sql`.

This is a design target only. Do not create or deploy it until the SQL test cases below are reviewed and run against a disposable PostgreSQL database.

1. Extend the `processing_status` CHECK with `quarantined`; do not overload `ignored` or `processed`.
2. Permit only `processing -> quarantined` as the initial quarantine transition. A later operator resolution must use a separate, explicitly authorized transition; do not permit `quarantined -> processing` by default.
3. Add nullable `quarantined_at timestamptz` and `quarantine_code text`. Require both when status is `quarantined`, and require `quarantined_at` to be set at the transition. Do not store raw webhook payloads, secrets, personal data, or provider credentials in these fields.
4. Keep `processed_at` null for quarantined rows. The existing processed-at invariant must remain specific to `processed`, not be weakened.
5. Extend audit immutability so a quarantined event's identity, digest, quarantine timestamp and quarantine code cannot be silently rewritten. Keep the existing immutable `metadata` and `received_at` behavior.
6. Add a partial index for operational review, keyed by `quarantined_at` and event identity. Do not add retry scheduling columns in this migration: bounded retry policy for `unmatched` is a separate design because the provider's actual retry contract is still unknown.
7. Preserve RLS, deny client access, and retain service-role-only write paths. Any operator resolution must be a separate privileged workflow with an audit trail; no direct client updates.

### Required SQL migration tests (synthetic only)

| ID | Setup / action | Expected invariant |
|---|---|---|
| QEV-01 | Insert a new event with `quarantined` | Rejected; new events must start as `received` |
| QEV-02 | Move `received -> quarantined` | Rejected; processing must begin before quarantine |
| QEV-03 | Move `processing -> quarantined` with both quarantine fields | Accepted |
| QEV-04 | Move `processing -> quarantined` without quarantine code or timestamp | Rejected and transaction rolled back |
| QEV-05 | Set `processed_at` on a quarantined event | Rejected |
| QEV-06 | Change quarantine code or timestamp after quarantine | Rejected |
| QEV-07 | Replay the same event ID and digest after quarantine | Returns stable terminal classification; no financial mutation |
| QEV-08 | Replay same event ID with a different digest | Rejected as identity/digest conflict; quarantine record remains unchanged |
| QEV-09 | Attempt `quarantined -> processing` | Rejected by default |
| QEV-10 | Attempt client-role SELECT/INSERT/UPDATE | Denied by grants/RLS |
| QEV-11 | Attempt DELETE as service_role | Rejected by append-only ledger protection |
| QEV-12 | Commit unrelated processed event without `processed_at` | Existing deferred processed-state invariant still rejects it |

### RPC and handler integration tests required later

The schema migration alone must not alter webhook acknowledgement behavior. A later, separate change to the refund RPC must atomically persist `quarantined` and return a distinct `manual_review` outcome for `refund_terminal_conflict`. Only after the orchestrator and handler prove that the quarantine commit succeeded may an acknowledgement policy be considered.

Required integration assertions:
- The conflict path writes no refund, transaction, or order financial state.
- The event row is durably quarantined before the RPC returns the terminal outcome.
- Exact replay of a quarantined event returns the same terminal outcome and does not retry financial mutation.
- Digest mismatch remains a distinct integrity error and cannot overwrite the existing quarantine reason.
- `unmatched` remains separate and retryable only under an explicitly bounded policy; do not map it to quarantine automatically.
- A transaction rollback leaves neither a partial quarantine nor partial financial changes.

### Design decision

Keep the quarantine state migration and the RPC/HTTP behavior change in separate reviewed steps. First validate the additive schema and QEV tests in disposable PostgreSQL; then implement the atomic RPC transition and test replay; only then decide provider acknowledgement behavior after SebPay confirms its retry contract.

No SQL migration, RPC, TypeScript handler, workflow, deployment, or live provider behavior has been changed by this design note.
