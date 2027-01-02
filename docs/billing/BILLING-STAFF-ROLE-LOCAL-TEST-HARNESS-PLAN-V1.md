# Billing staff-role registry — local PostgreSQL test harness plan v1

**Status:** test-harness design only; blocked pending approved root of trust  
**Target:** disposable PostgreSQL 17 in CI and local development  
**Parent PR:** #161  
**Identity policy:** synthetic UUIDs only; never use real Auth users or production credentials

## 1. Objective

Prepare a reproducible test harness for a future staff-role registry. The harness must prove that authorization decisions use trusted server-derived identity, role assignments and audit events commit atomically, revocation is effective, and concurrent operations cannot bypass the two-person rule.

This plan deliberately does not add a registry migration or executable test file because the registry schema and trusted bootstrap authority have not been approved. Writing tests against an invented schema would create false confidence.

## 2. Reuse existing repository conventions

The current Billing SQL integrity workflow:
- starts a disposable PostgreSQL 17 service;
- creates minimal `anon`, `authenticated`, and `service_role` roles;
- provides a minimal `auth.uid()` backed by `request.jwt.claim.sub`;
- applies Billing migrations and runs explicit SQL and Python test commands.

The existing quarantine-review SQL tests use a transaction, a `DO` block, synthetic records, explicit failure assertions, a PASS notice, and a final rollback. The future registry tests should follow this convention for deterministic single-session invariants.

The current review ledger stores reviewer subject and role assertions and does not itself authenticate staff. The new harness must specifically test the trusted authorization boundary rather than treating those asserted fields as proof of identity.

## 3. Synthetic fixture set

Use fixed, clearly synthetic UUIDs, for example:
- `00000000-0000-4000-8000-000000000101` — synthetic reviewer A;
- `00000000-0000-4000-8000-000000000102` — synthetic approver B;
- `00000000-0000-4000-8000-000000000103` — synthetic operator C;
- `00000000-0000-4000-8000-000000000104` — synthetic revoked reviewer D;
- `00000000-0000-4000-8000-000000000105` — synthetic unassigned subject E.

Fixtures must be created only in the disposable database. No fixture should be copied from a real Supabase Auth project.

## 4. Single-session SQL regression suite

Use rollback-only SQL tests for these invariants:

| ID | Scenario | Required assertion |
|---|---|---|
| SR-001 | Registry starts empty | No default or seeded privileged role exists |
| SR-002 | Bootstrap without approved root authority | No grant operation can run |
| SR-003 | Authenticated reviewer A | Server resolves A's active reviewer assignment |
| SR-004 | Client submits approver role while A is reviewer | Client claim is ignored; A remains reviewer |
| SR-005 | Client submits another subject UUID | Authorization still uses validated caller subject |
| SR-006 | Unassigned subject E | Denied |
| SR-007 | Revoked reviewer D | Denied |
| SR-008 | Expired assignment | Denied |
| SR-009 | Reviewer attempts second-review stage | Denied |
| SR-010 | Approver attempts primary-review stage | Denied |
| SR-011 | Grantor equals target | Rejected |
| SR-012 | Grantor equals required independent approver | Rejected |
| SR-013 | Approver grant lacks second approval | Rejected |
| SR-014 | Duplicate active assignment | Rejected without duplicate audit event |
| SR-015 | Audit append fails during grant | Assignment write rolls back |
| SR-016 | Assignment write fails during grant | Audit event rolls back |
| SR-017 | Audit append fails during revoke | Revocation rolls back |
| SR-018 | Direct client table access | `anon` and `authenticated` receive no registry access |
| SR-019 | Unauthorized RPC execution | Execute privilege denied |
| SR-020 | Audit UPDATE/DELETE/TRUNCATE | All mutation attempts rejected |
| SR-021 | Service-role key exposure check | No credential or privileged secret appears in client artifacts |
| SR-022 | Registry unavailable | Authorization fails closed |

Tests should use SQLSTATE assertions and verify both the expected error and unchanged row counts/state after failure. Do not make assertions that depend only on error text.

## 5. Two-session concurrency suite

A separate Python test should coordinate two independent PostgreSQL sessions using barriers/events and bounded timeouts. Each scenario must assert final durable state, not merely which session returned first.

| ID | Session A | Session B | Required final state |
|---|---|---|---|
| SR-C01 | Grants reviewer A | Grants same reviewer A | Exactly one active assignment and one grant event |
| SR-C02 | Revokes reviewer A | Authorizes a new review as A | Serializable result; no authorization based on stale revoked state |
| SR-C03 | Grants approver B | Revokes approver B | One deterministic committed order; projection and ledger agree |
| SR-C04 | Attempts primary review | Attempts second review with same subject | No self-approval; at most one valid primary/second-review pair |
| SR-C05 | Replays same approved grant ticket | Replays same approved grant ticket | Idempotent outcome or explicit duplicate rejection; never duplicate active assignment |
| SR-C06 | Revokes role | Attempts privileged review | Review is denied if revocation serializes first |
| SR-C07 | Two independent approvers | Approve same case concurrently | Only one valid second-review event |

Concurrency tests must not sleep-and-hope. Use explicit synchronization, statement/lock timeouts, and deterministic cleanup in the disposable database.

## 6. Fault injection and atomicity

Use test-only triggers or narrowly scoped test hooks inside the disposable database to force failures:
- before assignment projection write;
- after projection write but before audit append;
- during audit append;
- during revocation;
- while the authorization read is blocked.

Verify that each failed transaction leaves the assignment projection and audit ledger mutually consistent. Test hooks must not exist in production migrations or be enabled outside the disposable test database.

## 7. CI integration when implementation is approved

Modify `.github/workflows/billing-integrity-sql-tests.yml` in the same implementation PR:
1. keep the existing PostgreSQL 17 disposable service and minimal auth bootstrap;
2. apply the staff registry migration after its prerequisites;
3. add an explicit command to run the rollback-only SQL regression file;
4. add an explicit command to run the Python two-session concurrency file;
5. preserve `ON_ERROR_STOP=1`, bounded timeouts, and cleanup;
6. confirm the workflow path filters include the migration, SQL tests, Python test, and workflow itself;
7. inspect every job and require a completed `success` conclusion before reporting validation.

Do not change the current workflow merely to force CI on this documentation-only PR. It would not validate executable registry behavior.

## 8. Acceptance criteria

The harness is acceptable only when:
- every SR-001–SR-022 case is implemented and passes;
- every SR-C01–SR-C07 case is implemented and passes;
- atomicity fault injection proves no partial commits;
- no test uses live credentials, external payment services, or production Supabase;
- CI executes the new tests and its run is independently verified;
- a reviewer confirms the tested schema matches the separately approved architecture.

## 9. Current status and blockers

- This file is a plan, not executable test code.
- No staff registry migration, RPC, Edge Function, or test fixture has been created.
- The root-of-trust/bootstrap authority and actual operator/approver process remain unapproved.
- No SQL was executed and no production project, credential, payment, refund, or financial record was accessed or changed.
