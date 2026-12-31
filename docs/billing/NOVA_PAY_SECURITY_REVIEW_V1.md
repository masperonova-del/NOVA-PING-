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
