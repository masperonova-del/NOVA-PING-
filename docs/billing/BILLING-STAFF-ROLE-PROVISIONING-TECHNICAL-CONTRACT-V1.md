# Billing staff-role provisioning — technical contract v1

**Status:** design specification only; not an implementation  
**Date:** 2027-01-02  
**Parent:** PR #160  
**Base commit:** c326bba93f15ab8188bf2df5503c2a7c9bce605d

## 1. Scope

Define the security and transaction contract for a future private staff-role registry used by Billing quarantine reviews. This document does not create the registry, choose a real administrator, or authorize production execution.

In scope:
- staff roles `billing_reviewer` and `billing_approver`;
- grant, revoke, and authorization checks;
- trusted actor attribution;
- append-only audit evidence;
- atomicity and fail-closed behavior.

Out of scope:
- payment/refund execution or status changes;
- provider webhook acknowledgement/retry behavior;
- staff identity enrollment;
- production migration or deployment.

## 2. Root of trust — mandatory design decision

A registry cannot authenticate its own first administrator. The initial grant must originate from a separately trusted administrative authority that exists before the registry.

Before implementation, the owner must choose and document one supported bootstrap mechanism:
1. a provider-supported, individually attributable project-owner/admin operation with independent approval and verifiable audit evidence; or
2. a separately controlled provisioning service with authenticated operator identity, independent approval, narrowly scoped authority, and durable audit evidence.

Do not assume that a Supabase service-role key identifies the human operator. It is a machine credential, not human identity. Do not accept a caller-supplied grantor UUID, approver UUID, email, role, or ticket as proof of authorization.

If neither mechanism can provide trustworthy actor attribution and independent approval, provisioning remains disabled. No fallback SQL statement or seeded default human account is permitted.

## 3. Proposed logical records

The eventual schema may use these logical records; names and columns are proposals, not migration instructions.

### Assignment projection

One current-state record per subject and role:
- immutable Auth subject UUID;
- role code;
- active/revoked state;
- grant timestamp and grant event reference;
- optional expiry/review timestamp;
- revocation timestamp and revocation event reference.

Enforce uniqueness for an active subject/role assignment. Avoid storing email as the authorization key.

### Append-only event ledger

One event per grant, revoke, expiry, or emergency action:
- event UUID;
- subject UUID and role code;
- action;
- authenticated actor UUID or trusted provisioning principal;
- independent approver UUID/principal where required;
- UTC timestamp;
- opaque change-ticket reference;
- reason code;
- correlation ID.

No secrets, access tokens, payment data, or raw webhook payloads belong in either record.

## 4. Authorization contract

- Every review request must validate the caller's Supabase JWT using the established server-side authentication path.
- Derive the caller subject UUID only from the validated authentication context.
- Determine role from the private active assignment projection on the server.
- Ignore client-provided role, email, admin flag, metadata, and asserted reviewer identity.
- Reviewer permission allows only the primary review stage.
- Approver permission allows only the second review stage, subject to the existing two-person rule.
- The same subject cannot perform both review stages.
- Neither role may grant/revoke staff roles, edit provider events, or change payment/refund state.
- Missing, expired, revoked, ambiguous, or unavailable authorization state must deny the operation.

## 5. Grant/revoke transaction contract

A grant or revocation must be one atomic database transaction:
1. validate the trusted actor and required independent approval;
2. validate the target subject and role against the approved change record;
3. lock the relevant assignment key to serialize concurrent changes;
4. reject self-grant, duplicate active assignment, invalid transition, or unauthorized role elevation;
5. write the assignment projection;
6. append the corresponding immutable event;
7. commit only if every step succeeds.

If any step fails, roll back the entire transaction. A projection update without an audit event, or an audit event without its matching projection change, is not an acceptable committed state.

Revocation must take effect for the next authorization decision. Review insertion and role authorization must also be designed to avoid a race in which a role is revoked while a privileged review is being committed. The implementation must document its transaction/locking strategy and test it under concurrency.

## 6. Database and API boundaries

- Registry tables remain private to the server-side authorization path.
- Enable RLS and deny direct client access to anonymous and authenticated roles.
- Do not expose public grant/revoke endpoints.
- Any privileged database function must have a fixed safe search path, narrow execute grants, validated inputs, and explicit authorization checks.
- Service-role credentials remain server-only and must never be shipped to the Android app or browser.
- Do not weaken existing provider-event quarantine or review-ledger immutability controls.
- Do not grant broader privileges to make tests pass.

## 7. Required failure behavior

| Condition | Required result |
|---|---|
| No trusted bootstrap authority | Provisioning disabled |
| Unauthenticated caller | Deny |
| Caller role supplied only by client | Ignore/reject |
| Unknown or inactive subject assignment | Deny |
| Expired assignment | Deny |
| Grantor equals target | Reject |
| Required independent approver missing or same as grantor | Reject |
| Duplicate active assignment | Reject |
| Audit append fails | Roll back grant/revoke |
| Projection write fails | Roll back event |
| Authorization store unavailable | Fail closed |
| Concurrent revoke and review | Deterministic serialized outcome; no stale authorization |
| Audit history update/delete attempt | Reject |

## 8. Required local-only test groups

All tests use synthetic identities and disposable local infrastructure.

- **Bootstrap:** no authority, valid two-person bootstrap, wrong subject, missing approval, forged actor, replayed ticket.
- **Grant:** reviewer grant, approver grant with second approval, self-grant, duplicate, expired ticket, invalid role, concurrent duplicate grants.
- **Revoke:** normal revoke, repeated revoke, unauthorized revoke, missing audit write, audit/projection atomicity.
- **Authorization:** reviewer/approver separation, revoked role denial, expiry denial, client claim forgery, database outage.
- **Concurrency:** review racing with revocation; two approvers attempting the same review; grant racing with revoke.
- **Privileges:** direct table access denied; unauthorized function execution denied; service credentials absent from client artifacts.
- **Audit:** append-only enforcement, complete actor provenance, correlation to change ticket, no sensitive payload leakage.

## 9. Existing CI wiring audit

The workflow configuration on this PR branch was inspected:

- `.github/workflows/billing-integrity-sql-tests.yml` runs on pull requests only when files under `supabase/migrations/**`, `supabase/tests/**`, or that workflow itself change. A documentation-only PR such as this one does not match its path filter, so no Billing SQL CI run is expected.
- That workflow applies all matching Billing migration files to disposable PostgreSQL 17, but invokes test SQL/Python files through an explicit list of commands. A future staff-role test file must therefore be added explicitly to the workflow; merely adding a test file does not guarantee it will execute.
- `.github/workflows/billing-edge-tests.yml` is scoped to Supabase function paths and pull requests targeting `main`; it is not a validation path for this documentation-only PR.

Observed for this commit: GitHub reports no workflow runs, no check runs, and no commit statuses. This is an absence of CI execution, not a passing result.

Required CI change when implementation is separately approved:
1. Add the registry migration and rollback-only SQL regression tests.
2. Add explicit test commands for each new SQL/Python test to `billing-integrity-sql-tests.yml`.
3. Include privilege, actor-forgery, audit atomicity, and concurrency cases.
4. Verify the pull-request run reaches a completed successful conclusion and inspect its jobs before calling it validated.

## 10. Implementation gate checklist

Implementation must not start until all are true:

- [ ] Owner approves the registry architecture.
- [ ] Root-of-trust/bootstrap mechanism is selected and technically verified.
- [ ] Actual operator and independent approver authority are documented through the owner's process.
- [ ] Required audit evidence and retention period are approved.
- [ ] Existing review ledger and Edge Function integration points are re-audited on the implementation base.
- [ ] Transaction and concurrency strategy is reviewed.
- [ ] Disposable local tests cover all groups above.
- [ ] CI executes the tests and reports a verified successful run.
- [ ] Separate production change approval exists before any deployment or migration.

## 11. Current non-actions

No registry table, SQL migration, RPC, Edge Function, staff identity, or role assignment was created. No SQL was executed. No production Supabase project, credential, payment, refund, or financial record was accessed or changed. This PR is documentation only.
