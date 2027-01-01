# NOVA PAY — Event Processing & Reconciliation Engine v1

**Status:** proposal and disposable test suite; no production implementation.  
**Parent:** PR #132 — NOVA PAY server contract.  
**Scope:** durable event intake after authentication, duplicate anomaly handling, worker leases, retries, dead-letter isolation, and reconciliation tasks.  
**Non-actions:** no provider selected, no provider API calls, no production migration, no live Supabase writes, no deployment, no payment operations.

## 1. Goal

The event engine must tolerate duplicate delivery, delayed events, concurrent workers, worker crashes, provider API outages and retries without duplicating a capture or entitlement.

The core invariant is:

> Receiving an event is not processing it; processing an event is not proof of payment; scheduling a finalization task is not authorization to finalize.

Only the provider-specific trusted server adapter authenticates provider evidence. The finalizer independently reloads the proof, order, transaction and entitlement state under database locks.

## 2. Event lifecycle

1. Webhook ingress receives the exact raw request bytes.
2. Trusted provider adapter verifies authentication, timestamp/replay rules and configured account/environment using official provider documentation.
3. In one database transaction, ingress persists the scoped event identity and exact raw-body digest, then its immutable verification receipt.
4. The event trigger creates a durable job in `waiting_for_auth`; receipt insertion releases it to `queued`.
5. A worker claims jobs using `FOR UPDATE SKIP LOCKED`, receives a fresh lease token, and records an attempt.
6. The worker correlates event, order and checkout attempt. It validates account/environment, event type, amount/currency and provider status according to provider-specific rules.
7. The worker records a durable outcome and either completes, ignores, schedules bounded retry, or dead-letters the job.
8. Ambiguous or delayed cases create deduplicated reconciliation tasks.
9. Reconciliation workers perform only the action named by the task. Provider lookup uses a trusted adapter; finalization remains a separate server-only boundary.

## 3. Durable queue model

### Event processing job

One job per persisted provider event. States:

- `waiting_for_auth`: event row exists but no accepted verifier receipt exists.
- `queued`: accepted evidence is present and ready to process.
- `leased`: one worker owns a time-limited lease.
- `retry_wait`: retryable failure with server-controlled backoff.
- `completed`: normalized event handling completed.
- `ignored`: authenticated event is valid but has no business effect.
- `dead_letter`: permanent failure or retry budget exhausted; manual review required.

Claims use `SKIP LOCKED` so concurrent workers do not receive the same active job. Every claim increments an attempt number and gets a new random lease token. Expired leases are reclaimable. A stale worker cannot complete a job using an old token.

### Attempt history

Attempt claims and terminal attempt results are separate records. The history is retained for diagnosis; it does not store raw payloads, authorization headers, secrets or payment credentials.

### Duplicate event anomaly

The scoped event identity is provider + account + environment + provider event ID.

- Same identity + same payload digest: idempotent duplicate; no second job or financial effect.
- Same identity + different payload digest: preserve the original event and record a security anomaly containing only both digests and identity fields.
- The anomaly does not overwrite the original event and does not trigger payment finalization.

The ingress must compare an existing identity after a uniqueness conflict. The database helper records a conflict only when the incoming digest differs.

## 4. Reconciliation tasks

Tasks are deduplicated by a deterministic key and can represent:

- `provider_status_lookup`: request an authenticated provider-side status observation where supported or required.
- `manual_review`: isolate an unresolved mismatch, late success or conflicting event.
- `finalize_verified_capture`: signal that a separately verified capture may be eligible for finalization.

The task name is not authority. A task cannot assert that payment succeeded. A finalizer must re-read immutable evidence and independently validate the order, checkout attempt, provider account/environment, capture identity, amount, currency and state machine under lock.

## 5. Retry and dead-letter policy

- Retry only classified transient failures (timeouts, temporary provider unavailability, internal transient errors).
- Use bounded exponential backoff and a finite attempt budget.
- Permanent authentication failures, financial mismatches, contradictory evidence and invalid correlation do not retry as successful payment.
- Exhausted jobs enter dead-letter/manual review; they do not become paid.
- Worker lease expiry permits recovery after a crash; lease tokens fence off the old worker.
- Error codes are normalized identifiers, not arbitrary exception text or secrets.

The SQL proposal uses a capped retry delay and a configurable maximum attempt count. Production timing and alert thresholds remain operational policy decisions.

## 6. Permissions and trust boundaries

- Client roles receive no direct access to queue, attempt, anomaly or reconciliation tables.
- Narrow server-only functions claim and finish jobs, record digest conflicts, and enqueue deduplicated tasks.
- Provider authentication remains in trusted server code, not PostgreSQL.
- Provider status lookup is performed only by a provider-specific adapter.
- A `finalize_verified_capture` task is only a queue signal. The finalizer is independently protected.
- Never persist signing secrets, tokens, authorization headers, raw payment bodies, card data or unnecessary personal information in queue metadata.

The database can enforce leases, deduplication, immutability boundaries and relational consistency. It cannot prove that a provider signature is authentic or that the adapter's implementation is correct.

## 7. SQL artifacts

- `docs/billing/proposals/20261231_event_processing_reconciliation_v1.sql`
- `docs/billing/proposals/event_processing_reconciliation_v1.sql`

The proposal adds:
- durable event jobs released only after a verifier receipt exists;
- `SKIP LOCKED` claims, lease expiry/reclaim and fencing tokens;
- append-only attempt and result records;
- conflicting duplicate digest anomaly records;
- deduplicated reconciliation tasks with their own leases and attempt history;
- restricted server-only function grants.

## 8. Disposable acceptance tests

The regression suite covers:

| Test | Expected result |
|---|---|
| Event without verifier receipt | Remains waiting; cannot be claimed |
| Verifier receipt inserted | Job becomes queued |
| Same scoped event ID with a different digest | One redacted anomaly; idempotent repeat |
| Retryable worker failure | Job enters retry wait with another attempt on retry |
| Completed job | Cannot be claimed or completed again |
| Expired lease | New lease token and attempt are issued |
| Old worker token | Rejected |
| Duplicate reconciliation key | Existing task ID is returned |
| Reconciliation completion | Task reaches completed once |

The GitHub Actions workflow applies all proposal SQL only to disposable PostgreSQL 17. It does not connect to Supabase and does not contact a provider.

## 9. Exit criteria before implementation

- Review provider-specific official webhook and lookup documentation.
- Define event types, status normalization and replay policy for the chosen provider.
- Decide retention and alerting for dead-letter and anomaly records.
- Add independent-connection concurrency tests for competing queue workers and reconciliation claims.
- Review function ownership, SECURITY DEFINER grants and secret isolation.
- Prove finalizer idempotency and rollback in disposable infrastructure.
- Keep all live provider credentials and production writes out of this proposal stage.

**Current state:** design and SQL proposal only. CI evidence must be recorded against the latest branch head before calling this stage validated.

## 10. Validation result

The proposal migration and regression suite passed in [GitHub Actions run #29](https://github.com/masperonova-del/NOVA-PING-/actions/runs/53024220983), on proposal-validation commit `0e8ed4737e6b667f49274530bbdef7109ea5a4ad`.

Confirmed in the disposable PostgreSQL 17 workflow:
- all existing Billing migrations and the checkout, proof-ledger and event-processing proposal SQL applied;
- checkout-session SQL regressions passed;
- payment-proof SQL regressions passed;
- event-processing/reconciliation regressions passed, including verifier-receipt gating, retry/attempt history, duplicate digest anomaly, completed-job protection, expired-lease reclaim, stale-token rejection and reconciliation-task deduplication;
- the existing eight independent-connection checkout concurrency/recovery scenarios passed.

**Validation limit:** the eight independent-connection scenarios exercise checkout reservation/recovery, not competing event-queue workers. A dedicated multi-connection queue-claim race test remains an implementation exit criterion. No provider adapter, webhook authentication implementation, live Supabase migration or payment was tested.
