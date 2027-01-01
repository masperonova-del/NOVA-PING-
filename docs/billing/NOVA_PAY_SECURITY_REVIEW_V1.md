# NOVA PAY — Security Review v1

**Date:** 2026-12-31  
**Branch:** `docs/nova-pay-server-contract-v1`  
**Status:** preliminary source review; proposal-only  
**Scope:** verified-capture finalizer, payment evidence permissions, webhook trust boundary, event processing grants.  
**Explicit exclusions:** no live Supabase access, migrations, provider credentials, provider calls, deployments or payments.

## Executive result

The PostgreSQL 17 proposal suite passed at the previous branch head. A separate security review identified one least-privilege defect in the proposal's finalization ledger grants. The proposal has been corrected and a regression assertion added; that correction awaits a fresh CI run on the latest branch head.

This review is not a production security certification. No webhook verifier or provider adapter exists in the reviewed scope.

## SEC-01 — Direct finalization-ledger INSERT was granted to service_role

**Severity:** High — atomic-authority boundary weakened  
**Evidence:** the payment-proof proposal granted `SELECT, INSERT` on `billing.payment_finalizations` to `service_role`. The finalizer itself is `SECURITY DEFINER` and is intended to be the only write path that atomically updates the order, entitlement, finalization ledger and checkout session.

**Risk:** trusted backend code holding the service-role credential could insert a ledger row directly, outside the finalizer's six-ID protocol and transaction boundary. The row trigger performs relational checks, but a direct write is still an alternate authority path.

**Correction committed:** service_role now receives SELECT only on `billing.payment_finalizations`; INSERT/UPDATE/DELETE/TRUNCATE are revoked. The SECURITY DEFINER function owner performs the ledger insert. FIN-16 asserts that anon/authenticated/service_role cannot directly INSERT while service_role can SELECT.

**Validation:** pending fresh PostgreSQL 17 CI at the latest PR head.

## SEC-02 — Webhook authentication is not implemented

**Severity:** Critical production blocker  
The source audit records no webhook ingress or provider-specific signature verifier. A verifier receipt table is evidence storage, not cryptographic verification. Before any provider integration, select a provider and implement its official raw-body authentication, freshness/replay rules, account/environment resolution and signed-fixture tests. Never treat a database timestamp or client callback as proof of payment.

## SEC-03 — Provider identity scope requires provider-specific confirmation

**Severity:** High integration gate  
The proposal now carries account/environment identity through event, transaction and capture evidence. The provider's official documentation must still confirm the uniqueness scope of event IDs, transaction IDs, capture IDs and merchant references. The selected provider's semantics must be recorded before enabling the adapter or performing any legacy identity backfill.

## SEC-04 — Evidence and worker boundary

The reviewed proposal separates authenticated receipt creation from asynchronous processing and uses database-backed leases/tokens. These controls are not a substitute for the missing ingress verifier and worker implementation. Before production, add end-to-end signed webhook tests for invalid authentication, raw-byte mismatch, replay, same-ID/different-digest anomaly, cross-account isolation, persistence failure, worker crash and concurrent claims.

## SEC-05 — Product policy remains unapproved

Same-plan extension and different-active-plan rejection are encoded from disposable fixtures, not approved commercial policy. Product owner approval is required before production acceptance.

## Required gates before production

1. Latest CI passes FIN-01–FIN-16 and all existing proposal suites.
2. Independent review confirms no direct service-role write path bypasses the finalizer.
3. Provider-specific webhook authentication and sandbox end-to-end tests exist.
4. Provider/account/environment identity scopes are backed by official provider documentation.
5. Entitlement, refund, reversal, chargeback and partial-capture policies are approved and tested.
6. Operational controls, secret management, monitoring, reconciliation and rollback procedures are reviewed.
7. A separate explicit production rollout approval is obtained.

## Non-actions

This review changes proposal files and tests only. It does not authorize merging PR #132, modifying `main`, applying Supabase migrations, configuring a merchant account, deploying functions or processing real payments.


## SEC-06 — Broad direct-write privileges on core billing tables

**Severity:** High — production least-privilege blocker  
**Evidence:** the core Billing migration enables RLS and then grants `ALL` on every table in schema `billing` to `service_role`. The hardening v2 migration removes only `DELETE` and `TRUNCATE` from `orders`, `transactions`, `provider_events`, `subscriptions` and `refunds`. Consequently, `service_role` retains broad direct `INSERT`/`UPDATE` authority on those financial tables. The checkout-session proposal likewise grants `ALL` to `service_role` and revokes only `DELETE`/`TRUNCATE`, leaving direct `INSERT`/`UPDATE`.

**Why this matters:** RLS is not a boundary against the Supabase service role. Triggers and constraints protect selected identities and transitions, but a backend process holding this credential can still perform permitted direct writes without invoking the verified-capture finalizer. In particular, direct writes to orders/subscriptions can alter entitlement state through paths other than the atomic finalizer.

**Current writer inventory:** the checked-in Billing Edge Functions are GET-only read endpoints (`billing-history`, `billing-plans`, `billing-subscription`) that call read RPCs. No checkout creation, provider ingress, payment worker or refund writer was found in the reviewed `supabase/functions` tree. The proposal's reservation and finalization routines are `SECURITY DEFINER`; the finalizer is service_role-executable. This makes a least-privilege redesign feasible, but the future provider and order-creation writers must be designed first.

**Recommendation — do not blindly revoke grants yet:** define narrow, purpose-specific `SECURITY DEFINER` entry points for order creation, provider/session transitions, capture evidence ingestion, refunds and subscription lifecycle operations. Then revoke direct `INSERT`/`UPDATE` on the protected tables from `service_role` where no approved writer requires them. Keep read access narrowly scoped. Add role-level regression tests proving the service role cannot directly set an order paid, create or extend a subscription, forge a successful transaction, or directly transition a checkout session around the approved routines. Test the approved routines still work.

**Disposition:** unresolved; no grant changes made because the provider/order/refund writer contract is not implemented and its required operations have not yet been inventoried. This is a production blocker, not a claim that an unauthenticated client can currently write these rows.

## Table-by-table permission observations

| Table | Current proposal/core access for service_role | Assessment |
|---|---|---|
| `orders` | Core `ALL`; hardening removes DELETE/TRUNCATE | Direct INSERT/UPDATE remain |
| `transactions` | Core `ALL`; hardening removes DELETE/TRUNCATE | Direct INSERT/UPDATE remain |
| `subscriptions` | Core `ALL`; hardening removes DELETE/TRUNCATE | Direct INSERT/UPDATE remain; entitlement-sensitive |
| `checkout_sessions` | Proposal `ALL`; DELETE/TRUNCATE revoked | Direct INSERT/UPDATE remain |
| `payment_finalizations` | SELECT only after SEC-01 correction | Direct INSERT denied; FIN-16 passed |
| `provider_event_verifications` | SELECT/INSERT; UPDATE/DELETE/TRUNCATE revoked | Server-only append path; depends on trusted verifier |
| `provider_status_observations` | SELECT/INSERT; UPDATE/DELETE/TRUNCATE revoked | Server-only append path |
| Event/reconciliation queue tables | All table privileges revoked from service_role | Narrow SECURITY DEFINER routines granted |

## Updated security disposition

The finalization-ledger bypass identified in SEC-01 is corrected and FIN-16 passed in CI run #67 at commit `7671a608b182921aeaffc6d861013785ac7f7247`. SEC-06 remains open. The current branch also contains a documentation-only commit after that tested head; no claim is made that CI #67 tested the latest documentation commit.
