# NOVA PAY — SQL/API Compatibility Audit v1

**Date:** 2026-12-31  
**Scope:** source review of PR #125, PR #126, PR #131 and the provider-agnostic contract in PR #132.  
**Environment:** GitHub source only; no database writes, migration execution, provider calls, or deployments.  
**Conclusion:** the current SQL is a useful financial ledger and integrity foundation, but it is not yet a checkout/payment API. The proposed contract is directionally compatible, with several details that must be corrected or implemented before coding.

## 1. Reviewed source set

- PR #125, branch `feature/nova-pay-core-v1`: four base migrations, read-only Edge Functions, HTTP helpers, tests.
- PR #126, branch `feature/billing-integrity-v1`: order/transaction/refund integrity, state-transition migration and tests.
- PR #131, branch `feature/billing-hardening-v2`: immutable identities, deferred financial consistency, append/transition-only ledger protections.
- PR #132: provider-agnostic server contract.

This review is not a substitute for a fresh CI run, Supabase deployment inspection, or a provider's official integration documentation.

## 2. Compatibility matrix

| Area | Existing SQL/source | Contract requirement | Assessment |
|---|---|---|---|
| Plan catalog | `plans`, `plan_prices`; only 7/30/365-day plans seeded inactive | Server resolves an active plan and price | Compatible foundation; no active price exists |
| Market/currency | Read RPC filters specifically to `GA` / `XAF` | Contract request currently includes market and currency | Must correct: client must not choose authoritative market/currency; v1 is GA/XAF only |
| Order creation | `orders` table exists; no checkout/write RPC or Edge Function | Authenticated checkout creation | Missing implementation |
| Order idempotency | Unique `(user_id, idempotency_key)` | Same key + same request returns same operation; different payload conflicts | Partial: no request fingerprint column or equivalent durable record |
| Provider binding | Order has `provider_code` and `provider_reference`; transaction/event triggers enforce provider match | Bind order to selected provider/account | Provider code/reference supported; merchant-account identity is not represented as a dedicated field |
| Capture integrity | Transaction must match order provider, amount and currency; one successful capture per order | Verified capture matches the order | Strong structural checks; authenticity still requires trusted server verification |
| Webhook deduplication | Unique `(provider_code, provider_event_id)`, payload digest, event state | Replay-safe webhook processing | Good base; no webhook ingress or signature verification implementation |
| Event-to-order binding | Event order reference checked against provider; hardening freezes binding once assigned | Reconcile event to exact order | Compatible when order is known; unmatched-event quarantine policy needs explicit design |
| Subscription source | Composite FK ties subscription source order, user and plan; trigger requires paid order and duration match | Grant only for paid order, once | Strong foundation; no production grant operation |
| Subscription extension | Multiple source-order subscriptions possible; source order unique | Same-plan extension serialized exactly once | Not implemented as production orchestration; extension and cross-plan rules need tests and lock protocol |
| Refunds | Refund idempotency key; reservation locking; successful full-refund consistency | Safe refund processing | Structural foundation only; no provider refund API, worker, or entitlement correction policy |
| Client access | Private billing schema, RLS, no direct client table privileges; authenticated read RPCs | Android can read own state, never write financial state | Aligned |
| Edge Functions | Existing plans/subscription/history functions are GET-only | Checkout, webhook, reconciliation | Missing; current functions are read-only |
| Ledger deletion | PR #131 rejects deletes and revokes service-role DELETE/TRUNCATE on financial ledgers | Durable financial audit trail | Aligned, subject to migration review/deployment |

## 3. Findings requiring contract or implementation changes

### COMP-01 — Do not accept client-authoritative market or currency

**Severity:** High  
The current read RPC returns only active prices for `GA` and `XAF`. The contract's checkout request currently includes `market` and `currency`. A client may provide a requested display/market hint, but the server must determine the permitted market and currency from trusted account/product configuration. For the first implementation, explicitly constrain the operation to Gabon / XAF. Do not accept a client currency as a price-selection authority.

**Required change:** checkout input should identify the plan by the public plan `code` (the read catalog returns `code`, not plan UUID) and a supported payment-method code. The server loads the active plan/price itself. The server response returns the exact stored `amount_minor` and `currency`.

### COMP-02 — Checkout idempotency needs a request fingerprint

**Severity:** High  
The schema enforces one order per `(user_id, idempotency_key)`, which prevents duplicate rows for the same key. It does not persist a canonical request fingerprint. Consequently, the desired rule “same key + same request returns the original result; same key + different request conflicts” is not yet enforceable from the current schema alone.

**Required change:** add a reviewed schema design for a canonical request hash (or a dedicated idempotency record) bound to user, operation, key, and order. Define canonicalization and hash algorithm; never store sensitive payment credentials in the fingerprint. Test same-key/same-payload and same-key/different-payload races.

### COMP-03 — Provider merchant-account identity is not a first-class ledger field

**Severity:** High  
Current order/transaction/event identities bind provider code, provider references and event IDs, but do not include a dedicated provider merchant-account/environment identity. The adapter can select credentials from server configuration, but reconciliation and audit need to prove that a webhook/lookup belongs to the configured merchant account and environment.

**Required change:** before choosing a provider, decide whether a dedicated provider-account/environment key is required on orders/events/transactions or whether a strictly versioned server-side provider configuration reference plus immutable audit metadata is sufficient. Document the trust source and test cross-account event rejection. Do not store provider secrets in these columns.

### COMP-04 — Public plan identifier in the contract does not match read API output

**Severity:** Medium  
The authenticated catalog RPC returns plan `code`, duration, amount and currency; it does not return plan UUID. The proposed checkout body uses `plan_id`.

**Required change:** use `plan_code` in the public request and resolve the UUID only on the server. Keep internal UUIDs private unless a deliberate API version exposes them.

### COMP-05 — Subscription extension policy is not implemented

**Severity:** High  
The schema can store multiple subscription periods linked to distinct paid source orders. It enforces source-order/user/plan consistency and duration, but there is no production function that serializes entitlement extension for a user/plan. The state-machine document explicitly says active same-plan extension and concurrent distinct-order tests remain outstanding. Different-plan purchase behavior is a product rule proposal, not an implemented feature.

**Required change:** before enabling payment, approve one policy for active same-plan extension, expired restart, active different-plan purchase, and concurrent orders. Implement a trusted transaction/lock protocol and disposable-database tests for each case. Do not infer that the existence of the subscription table implements extension.

### COMP-06 — Webhook authentication and durable orchestration remain absent

**Severity:** Critical  
The schema's event digest and unique event ID support deduplication, but they do not prove a webhook signature is valid. The state-machine SQL contains transition guards only. The test-only atomic orchestration simulation is not a production function. No current Edge Function handles checkout, webhook receipt, provider lookup, or reconciliation.

**Required change:** implement provider-specific raw-body authentication from official provider documentation, merchant-account matching, durable event ingestion, asynchronous processing, provider status lookup, and atomic finalization. Keep all writes server-only. Do not interpret a signed-looking JSON field or app redirect as proof.

### COMP-07 — Refund and entitlement policy must remain separate

**Severity:** High  
SQL can reserve refund capacity and enforce a full-refund state transition. The state-machine design deliberately does not automatically revoke or shorten subscription time after a refund because this can affect later purchases/extensions. No production refund provider call or entitlement correction policy exists.

**Required change:** retain the gate. Define a separately authorized, auditable entitlement-correction policy before implementing automated refund-driven access changes.

## 4. State model confirmed by source review

The current SQL transition graph includes:
- Order: `created → pending`; `pending → paid | failed | cancelled | expired`; `paid → refunded`.
- Capture: `pending → succeeded | failed | cancelled`; `succeeded → refunded`.
- Refund: `requested → pending | failed`; `pending → succeeded | failed`.
- Provider event: `received → processing | ignored`; `processing → processed | failed`.

PR #131 adds deferred commit-time checks for verified successful captures, paid orders, and full refunds. It also freezes financial identities and prevents deletion/truncation of ledger records. These constraints are valuable guardrails, but they do not authenticate a provider or implement orchestration.

## 5. Recommended implementation order

1. Correct PR #132 contract inputs to `plan_code` + payment-method code; remove client-authoritative market/currency.
2. Design and review the checkout idempotency fingerprint persistence.
3. Decide provider-account/environment identity and audit representation after a provider is selected.
4. Approve subscription extension and cross-plan rules; add missing SQL tests before any write endpoint.
5. Complete review of PR #125 → #126 → #131 in dependency order; keep all drafts unmerged until reviewed.
6. Verify Supabase Data API exposed schemas and privileges in the dashboard; the source review cannot prove project dashboard configuration.
7. Only after authorized merchant onboarding and provider documentation: implement checkout, webhook authentication, durable event processing, provider reconciliation and atomic finalization on a dedicated branch.
8. Run disposable DB tests and provider sandbox end-to-end tests before Android integration.
9. Require separate explicit approval for any live migration, deployment, or production payment activation.

## 6. Explicit non-actions

This audit did not change SQL migrations, modify Edge Functions, write to Supabase, activate plans/prices, select a provider, create credentials, deploy functions, change Android, or initiate a payment.
