# NOVA PAY — Payment Proof Ledger & Finalization Design v1

**Status:** architecture proposal only; not implemented  
**Parent:** PR #132 — provider-agnostic server contract  
**Date:** 2026-12-31  
**Scope:** define what NOVA PAY must prove before recording a successful capture, marking an order paid, or granting an entitlement.  
**Non-actions:** no provider selected, no provider-specific signature scheme assumed, no migration added to `supabase/migrations`, no live Supabase write, no deployment, no credentials, no real payment.

## 1. Objective and central rule

A payment is not proven by an Android callback, a redirect, a screenshot, a client-supplied transaction ID, a database timestamp, or an unverified webhook body.

NOVA PAY must be able to answer four separate questions:

1. **Authenticity:** did this event or status response come from the configured provider account using that provider's documented authentication mechanism?
2. **Correlation:** does it refer to this exact order and checkout attempt, under the expected provider account and environment?
3. **Financial match:** does the provider-confirmed transaction have the exact server-quoted amount and currency, and a final successful status?
4. **Single finalization:** has this capture and its entitlement already been committed, or can they be committed exactly once?

A positive answer to one question does not imply the others. A valid signature does not prove the amount; a matching amount does not prove authenticity; a verified capture timestamp does not independently prove either.

## 2. Evidence chain

The intended chain is:

`authenticated user` → `server price quote` → `immutable order snapshot` → `checkout session attempt` → `authenticated provider evidence` → `matched provider transaction` → `verified capture` → `atomic order finalization` → `entitlement`

Each arrow is a server-side validation boundary. Each record must refer to the immutable identifiers of the preceding stage. No client-supplied field may skip a stage.

### Evidence classes

| Evidence class | What it establishes | What it does not establish |
|---|---|---|
| Order snapshot | What NOVA PAY asked the provider to collect | That any payment was attempted or received |
| Checkout session | Which provider attempt was created for the order | That the customer paid |
| Authenticated webhook receipt | The provider authenticated an event under its documented mechanism | That the event matches this order's amount or is final |
| Authenticated provider status lookup | The provider API returned a status for a referenced payment, under authenticated server credentials | That local order/session matching has passed |
| Matched capture | Provider transaction identity, account/environment, order, amount, currency and final success agree | That entitlement has already been committed |
| Finalization record | The capture/order pair and entitlement were committed atomically | That a later refund or dispute cannot occur |

## 3. Proposed logical records

These are logical design requirements, not a ready-to-apply migration. Names and exact types must be reviewed against the selected provider and existing Billing schema before implementation.

### 3.1 Authenticated event receipt

Extend the conceptual provider-event evidence so each accepted event can be traced to:
- provider code;
- opaque provider account key;
- explicit environment (`sandbox` or `production`);
- provider event ID and event type;
- exact raw-body SHA-256 digest;
- provider event timestamp when supplied;
- server receipt timestamp;
- authentication verifier name/version;
- safe key-version identifier where supported;
- verification timestamp and outcome;
- checkout-session attempt ID when resolved;
- order ID when resolved;
- normalized, redacted event fields required for processing.

**Do not persist** signing secrets, authorization headers, access tokens, private keys, card data, or reusable authentication material.

The existing `provider_events` table already has provider/event identity, digest, order binding, metadata and processing state. The webhook audit identified that account/environment scoping and typed authentication evidence are missing. The design must resolve those gaps without weakening the existing immutable event and append-only protections.

### 3.2 Provider status evidence

When the provider supports an authenticated server-to-server payment lookup, record a separate verification observation:
- provider/account/environment;
- referenced provider payment/transaction ID;
- lookup request correlation ID;
- queried-at timestamp;
- provider response timestamp/version where available;
- normalized provider status;
- returned amount and currency;
- response digest or a safely redacted evidence reference;
- verifier/adapter version;
- outcome: matched, mismatch, pending, unavailable, or manual-review-required.

A status lookup is an observation at a point in time, not a mutable replacement for the original event. Preserve each meaningful observation. Never save a full response containing secrets or unnecessary personal data.

### 3.3 Capture linkage

A capture transaction must link to:
- exactly one order;
- the provider account/environment identity;
- the provider transaction identity;
- the matched checkout session where known;
- the authenticated event or provider-status evidence used for verification;
- exact integer minor-unit amount and ISO currency;
- server verification timestamp and verifier version.

The current transaction schema has `verified_at`, but that field alone is insufficient as a proof record. The application must not set it merely because it parsed a success-shaped JSON body. The database timestamp is a consistency guard, not cryptographic verification.

### 3.4 Finalization record

The finalization operation must be traceable to:
- order ID;
- successful capture transaction ID;
- proof/evidence record ID(s);
- entitlement/subscription ID;
- finalization operation ID and committed timestamp.

The source order remains the unique source of a subscription period under the existing schema. Retries must return the already committed result, not create another period.

## 4. Verification policy

### Stage A — authenticate the source

- Resolve the provider account/environment from trusted endpoint configuration or a trusted account routing table.
- Verify exact raw request bytes and required headers using only the selected provider's official documentation.
- Apply documented timestamp, nonce, key-rotation and replay rules.
- Record the verifier version and safe key identifier.
- If authentication fails, do not create a successful capture, mark an order paid, or grant entitlement.

### Stage B — correlate the event

Verify all available identity bindings:
- provider code;
- provider account key;
- environment;
- provider event ID;
- provider checkout-session reference;
- local checkout-session attempt;
- local order reference;
- provider transaction reference.

An event that cannot yet be correlated may be durably quarantined for reconciliation, but must not be finalized.

### Stage C — verify financial values

Compare provider-confirmed amount and currency against the immutable server-side order snapshot. Use integer minor units; do not compare formatted display strings or floating-point values.

Also verify that:
- the provider status is terminal success under the provider's documented semantics;
- the transaction is not already captured for another order;
- the event is not a duplicate with conflicting evidence;
- the order has not entered a state requiring manual review;
- the event belongs to the same provider account/environment as the order/session.

A mismatch is not a retryable success. Quarantine it and alert safely.

### Stage D — independent lookup when required

The chosen provider's documentation determines whether a signed webhook is sufficient evidence or whether a server-to-server status lookup is required. NOVA PAY must not impose an invented universal rule.

When lookup is required or an event is ambiguous:
- query the exact provider transaction/session using server credentials for the same account/environment;
- authenticate the response according to the provider API's documented method;
- compare status, order reference, amount, currency and provider transaction ID;
- retain the verification observation;
- keep the order pending/unknown if the provider is unavailable or the result is inconclusive.

A customer redirect is never a substitute for this lookup.

## 5. Atomic finalization boundary

Only trusted server-side code may invoke finalization. It must run as one database transaction and lock the target order.

Preconditions:
1. The event/status evidence has an authenticated result.
2. The provider account/environment matches the order and checkout attempt.
3. The provider transaction reference is immutable and correctly scoped.
4. The order reference, amount and currency exactly match the server snapshot.
5. Provider status is terminal success according to provider-specific mapping.
6. The capture has not already been committed elsewhere.
7. The order state is eligible for finalization under the existing state machine.

Atomic writes:
1. Insert or transition the capture transaction to verified success with its proof linkage.
2. Transition the order to paid with `paid_at`.
3. Create the subscription/entitlement sourced uniquely from that order, applying the approved extension policy.
4. Mark the event processed and record its terminal processing time.
5. Commit all changes together.

If any operation fails, the transaction must roll back as a unit. A retry must re-read the durable evidence and return the existing committed result if finalization already succeeded.

**Important:** current SQL deferred triggers verify relational consistency (for example, paid order requires a successful capture). They do not cryptographically validate a webhook or prove that the caller ran the required provider checks. The application trust boundary and restricted write permissions remain essential.

## 6. Uncertain and exceptional cases

| Case | Required behavior |
|---|---|
| Invalid webhook authentication | Reject; no financial mutation |
| Valid authentication, unknown order/session | Durable quarantine; no entitlement |
| Amount/currency mismatch | Quarantine and alert; no paid state |
| Provider says pending | Keep pending/unknown; reconcile |
| Provider API unavailable | Keep pending/unknown; bounded retry |
| Duplicate event, same scoped identity and digest | Idempotent acknowledgement; no repeated effect |
| Same scoped event identity, different digest | Preserve original evidence; record security anomaly; quarantine |
| Late success from superseded attempt | Preserve its original attempt binding; reconcile; never double-grant |
| Two successful events race | One capture and one entitlement; other delivery resolves to existing result |
| Success after order expiry/cancellation | Manual/reconciliation policy; no silent entitlement |
| Refund or chargeback after payment | Separate audited reversal/entitlement policy; do not rewrite original proof |

## 7. Authority and permissions

- Android: may request checkout and read its own order/subscription state. It cannot submit proof, write captures, or finalize.
- Webhook ingress: may authenticate and persist event receipts. It must not directly grant entitlements.
- Event processor: may correlate and persist normalized evidence under restricted server authority.
- Reconciliation worker: may create provider-status observations and queue eligible events.
- Finalizer: narrowly scoped server-only operation; accepts internal evidence identifiers, re-reads evidence and order under lock, and independently enforces every precondition.
- Client roles: no direct write access to evidence, capture, order status or entitlement tables.
- Provider credentials: server-only secret store, isolated by account and environment.

Do not grant a generic client-callable SECURITY DEFINER function that accepts `verified=true`, `paid=true`, or a caller-supplied `verified_at` as proof.

## 8. Minimum proof acceptance tests

| ID | Test | Expected result |
|---|---|---|
| PPF-01 | Android submits a forged proof object | No financial state change |
| PPF-02 | Redirect contains `success=true` | Order remains pending until server evidence arrives |
| PPF-03 | Validly authenticated event for wrong account | Quarantined; no capture |
| PPF-04 | Valid event for wrong environment | Quarantined; no capture |
| PPF-05 | Valid event, wrong checkout attempt | Quarantined/reconciled; no entitlement |
| PPF-06 | Valid event, wrong order reference | No finalization |
| PPF-07 | Valid event, wrong amount or currency | No finalization |
| PPF-08 | Event has pending/non-terminal provider status | No finalization |
| PPF-09 | Provider lookup unavailable | Remains pending/unknown |
| PPF-10 | Provider lookup contradicts webhook | Quarantine and alert; no finalization |
| PPF-11 | Duplicate event with identical digest | One effective processing result |
| PPF-12 | Duplicate scoped event ID with different digest | Security anomaly; immutable original |
| PPF-13 | Two workers finalize same capture concurrently | One capture and one entitlement |
| PPF-14 | Crash between capture and entitlement writes | Entire transaction rolls back |
| PPF-15 | Retry after successful commit | Existing finalization returned; no second period |
| PPF-16 | Late success from expired attempt | Reconciliation; no duplicate grant |
| PPF-17 | Caller supplies `verified_at` without trusted evidence | Rejected by service boundary; no finalization |
| PPF-18 | Client role calls finalizer or writes evidence | Permission denied |
| PPF-19 | Evidence record identity or digest is modified | Rejected |
| PPF-20 | Refund/chargeback arrives after finalization | Separate reversal workflow; original capture evidence preserved |

## 9. Provider-specific decisions still required

No provider has been selected. Before adapter implementation, obtain the official documentation and confirm:
- webhook authentication scheme and exact raw-body canonicalization;
- timestamp, nonce and replay behavior;
- event-ID uniqueness scope;
- account and environment identification;
- event retry/acknowledgement semantics;
- transaction lookup API and response authentication;
- terminal success, pending, reversal and refund status semantics;
- amount minor-unit and currency representation;
- retention and compliance requirements.

Do not guess any of these details or claim sandbox validation before it has been run against an authorized sandbox account.

## 10. Exit criteria

This design can move to implementation review only when:
- a provider and merchant account are legitimately selected and eligible for Gabon/XAF;
- official provider documentation is attached and mapped to the adapter contract;
- account/environment-scoped event and transaction identity migration is reviewed;
- immutable proof/evidence records and retention rules are approved;
- finalization is isolated behind a server-only boundary;
- all PPF tests are implemented in disposable infrastructure;
- webhook authentication, replay, concurrency and crash recovery tests pass.

Until then, NOVA PAY remains at contract/design stage. The existing checkout concurrency tests do not validate webhook authenticity or real payment evidence.

## 11. SQL proposal v1 — review status

A separate proposal-only SQL artifact now translates the logical model into a reviewable PostgreSQL design:

- `docs/billing/proposals/20261231_payment_proof_ledger_v1.sql`
- `docs/billing/proposals/payment_proof_ledger_v1.sql`

The schema proposal adds:
- account/environment identity to provider events and transactions;
- a preflight that refuses to replace provider-wide uniqueness until every existing provider identity has been classified and backfilled;
- account/environment-scoped uniqueness for provider event IDs, provider transaction IDs and provider order references;
- immutable event-authentication receipts tied to the exact persisted raw-body digest;
- append-only provider status observations;
- relational account/environment and order/session matching guards;
- a unique finalization ledger tied to the same order, successful capture and authenticated event receipt;
- a deferred entitlement-existence check so finalization cannot commit without the source-order subscription;
- no direct client access to evidence or finalization tables.

### Important trust-boundary limits

This SQL cannot authenticate a webhook, prove that a verifier implementation is correct, or stop a compromised `service_role` from forging evidence. It checks that a trusted server's recorded evidence is internally consistent. Only provider-specific server code can verify the exact raw request or authenticated status response using the selected provider's official protocol. The database must never accept a client-supplied `verified=true` flag as proof.

The proposal intentionally retains nullable account/environment fields for legacy compatibility at the table level, while the preflight prevents the identity-scope cutover if old provider identities remain unclassified. A production migration would require a reviewed backfill and a provider-specific identity-scope decision.

### Disposable validation

The checkout proposal workflow now applies this additional SQL proposal and runs its regression suite on disposable PostgreSQL 17. The new cases cover event digest binding, account/environment mismatch, amount mismatch, immutable evidence, duplicate finalization and the requirement that an entitlement exists at commit. The workflow does not connect to Supabase or contact a provider.

**Status:** proposal SQL and regression suite passed in [GitHub Actions run #24](https://github.com/masperonova-del/NOVA-PING-/actions/runs/53021516103) on disposable PostgreSQL 17; no live migration, deployment, provider setup or payment has occurred.
