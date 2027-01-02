# Provider-event quarantine — operational review design v1

**Status:** design only; not an executable runbook or production capability.  
**Depends on:** PR #151 (quarantine schema) and PR #153 (durable quarantine RPC).  
**Safety boundary:** no live provider access, payment/refund mutation, migration deployment, or webhook acknowledgement change is authorized by this document.

## 1. Purpose and invariants

A quarantined provider event records a contradiction that must not be silently resolved by replaying the webhook. The current database design makes `quarantined` terminal and makes `quarantined_at` and `quarantine_code` immutable.

The operational process must preserve these properties:

- Quarantine is evidence of an unresolved exception, not proof that the provider or local ledger is correct.
- Reviewing an event must never change a refund, transaction, order, entitlement, or provider-event row.
- The original event identity, digest, quarantine timestamp, and reason remain immutable.
- No raw webhook body, signature, credential, or unfiltered provider metadata is exposed to an operator.
- A reviewer cannot resolve an exception solely by trusting a client redirect, screenshot, customer statement, or unverified webhook.
- An unresolved or ambiguous case remains quarantined. There is no time-based auto-release.

## 2. Read-only inspection surface

A future implementation may expose a narrowly scoped, read-only database function or administrative API. It must not expose the `billing.provider_events` table directly to browser clients.

### Minimum projection

Return only fields needed to identify and triage the exception:

| Field | Purpose |
|---|---|
| Internal event UUID | Stable internal reference |
| Provider code and account environment | Identify the configured integration boundary |
| Provider event ID | Correlate with provider support records |
| Processing status | Confirm the row is still quarantined |
| Quarantine code and timestamp | Explain why and when it was quarantined |
| Safe failure code | Internal classification, if present |
| Related internal refund/order IDs | Navigate to independently authorized ledger views |
| Received timestamp | Establish event chronology |

Do not return the raw payload, signature headers, secrets, unrestricted metadata, full payload digest, customer PII, or payment instrument data. If a provider support case needs event evidence, generate a separately reviewed redacted evidence bundle.

### Access controls

- The surface must be server-side only, protected by authenticated staff identity and an explicit billing-review permission.
- Deny access to `anon` and `authenticated` database roles; do not add a broad table grant or expose the `billing` schema.
- Use a fixed safe `search_path`, schema-qualified objects, parameterized inputs, and least-privilege execution.
- Enforce account/environment scoping on every request; never allow a caller to choose an arbitrary provider account without authorization.
- Record each inspection in an append-only access audit log (actor, timestamp, event UUID, action, result). Do not log secrets or raw payloads.
- Rate-limit and alert on bulk enumeration or repeated denied access.
- A read-only interface must be technically incapable of issuing financial writes.

## 3. Review workflow

1. **Open case:** create an internal case reference linked to the quarantined event UUID. Do not modify the provider-event row.
2. **Verify local ledger:** inspect the refund, transaction, order, provider account, and their immutable identifiers through separately authorized read-only views.
3. **Obtain provider evidence:** use the provider's documented merchant portal or a verified support response. Record the source, retrieval time, provider case/reference, and reviewer. Do not infer provider state from an undocumented endpoint or guessed payload.
4. **Compare identities:** confirm merchant account/environment, provider refund ID, original provider transaction ID, external reference, currency, amount, and provider's final refund state against local records.
5. **Classify:** choose one of the review outcomes below. If evidence conflicts or is incomplete, retain the case as unresolved.
6. **Second-person review:** any proposed financial correction requires a second authorized reviewer who independently checks the evidence and proposed effect.
7. **Close the review case:** append the decision and evidence references to a separate immutable review record. The original event remains `quarantined`.

### Review outcomes (case metadata only)

- `provider_confirms_failure` — provider evidence supports the local failed-refund state.
- `provider_confirms_success_conflict` — provider evidence supports success while the local refund is terminally failed; requires a separately designed correction path.
- `provider_state_unknown` — provider cannot establish a final state; keep unresolved.
- `identity_mismatch` — account, refund, transaction, or reference does not match; escalate as a security/reconciliation incident.
- `duplicate_or_replayed_evidence` — evidence is a replay or duplicate and does not justify a ledger change.
- `insufficient_evidence` — retain unresolved.

These labels describe the review conclusion only. They do not authorize a refund status transition or acknowledge a webhook.

## 4. Separate append-only review ledger

A future migration should consider a separate table, for example `billing.provider_event_quarantine_reviews`, rather than adding mutable "resolved" fields to `billing.provider_events`.

Proposed properties:

- Foreign key to the quarantined event UUID.
- Immutable review record ID, case reference, outcome code, concise non-sensitive rationale, evidence reference IDs, reviewer identity, and recorded timestamp.
- Optional second-review record linked to the first decision, with reviewer identity and timestamp.
- No raw provider payload, signature, API key, card data, or unnecessary customer PII.
- No UPDATE or DELETE for application roles; corrections are additional superseding review records, never edits to history.
- Unique/idempotency rules to prevent duplicate submission of the same review action.
- Access limited to the internal review service; no direct client access.
- Audit logs for reads and writes.

The table must not contain an action that changes the quarantined event's status. A "case closed" state belongs to the review case, not to the immutable provider event.

## 5. Financial correction is a separate change

A review outcome of `provider_confirms_success_conflict` must not directly revive the failed refund. Refunds are terminal under the current state machine, and PR #153 intentionally quarantines the contradiction without changing financial rows.

Before any correction RPC is proposed, the team must define and test:

- The authoritative provider evidence required and how it is authenticated.
- Whether correction is represented as a separate adjustment/compensating ledger entry rather than rewriting the terminal refund.
- The exact accounting treatment for captured funds, refunds, fees, and customer balance.
- How order and transaction states remain consistent with partial/full refund totals.
- Idempotency keys, concurrency/locking order, and replay behavior.
- Dual approval, actor attribution, immutable audit history, and reversal/correction-of-correction rules.
- Customer communication and support escalation requirements.

Until that design is separately approved, the only permitted action is to record the review decision and escalate. Do not run ad hoc SQL updates against refunds, transactions, orders, or quarantined events.

## 6. Concurrency and abuse tests required before implementation

- A read-only reviewer cannot INSERT, UPDATE, DELETE, or execute financial RPCs.
- Cross-account event UUIDs and provider IDs cannot be enumerated or read.
- A review decision cannot alter the event's status, digest, timestamp, quarantine code, refund, transaction, order, or entitlement.
- Two reviewers submitting the same decision concurrently produce one idempotent record or a clearly rejected duplicate.
- Concurrent conflicting decisions are retained as separate attributed records and force escalation; last-write-wins is forbidden.
- A reviewer cannot approve their own proposed financial correction.
- Audit records are append-only and survive application retries.
- Bulk access, invalid case references, and privilege escalation attempts are denied and audited.
- Redacted evidence export contains no raw payload, signature, credentials, or unnecessary PII.
- Existing SQL and Deno suites remain green; all new SQL tests run only in disposable PostgreSQL.

## 7. Explicit non-goals

This design does not implement a dashboard, staff identity provider, review table, inspection RPC, case-management system, financial correction RPC, retry schedule, or HTTP acknowledgement policy. It does not establish SebPay's retry semantics or resolve the open provider-contract questions.

No live Supabase migration, Edge Function deployment, provider request, payment, or refund is performed by this design.
