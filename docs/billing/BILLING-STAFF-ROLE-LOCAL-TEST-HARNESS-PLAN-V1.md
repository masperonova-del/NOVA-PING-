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


## 10. Cross-document coverage reconciliation (2027-01-02)

The earlier ADR matrix (SRR-01–SRR-18), bootstrap runbook (BOOT-01–BOOT-14), technical contract, and harness matrix describe overlapping controls with different identifiers. Treating the identifiers as interchangeable would make coverage appear stronger than it is. The following reconciliation is normative for this plan.

### 10.1 Gaps closed in the plan

Add these single-session cases to the implementation suite:

| ID | Scenario | Required assertion | Related source case |
|---|---|---|---|
| SR-023 | Bootstrap actor is forged or supplied by caller | Reject; actor must be derived from the trusted administrative authentication context | BOOT-02; contract §2 |
| SR-024 | Previously consumed grant ticket is replayed | Reject or return a documented idempotent result; never create a second grant event or duplicate active assignment | Contract §8 bootstrap/grant |
| SR-025 | Target subject differs from the independently verified ticket subject | Reject before any projection or audit write | BOOT-03 |
| SR-026 | Successful revocation | Assignment becomes inactive and exactly one matching immutable revoke event is committed atomically | Contract §§3, 5; BOOT-09 |
| SR-027 | Unauthorized actor attempts to revoke a role | Deny; projection and audit ledger remain unchanged | Contract §7; runbook §4 |

The acceptance count is therefore **27 single-session cases (SR-001–SR-027)**, not 22.

### 10.2 Existing concurrency coverage — clarify the assertions

Keep SR-C01–SR-C07, but apply these clarifications when implementing them:

- **SR-C02 and SR-C06:** these overlap. Keep both only if they test distinct code paths: C02 must exercise authorization racing with revocation; C06 must exercise the complete privileged review transaction racing with revocation. Both must assert that a revoke serialized first prevents the review from committing.
- **SR-C03:** assert that assignment projection and append-only event ledger agree after either serialized grant/revoke order; no orphan event or active projection may remain.
- **SR-C04:** assert that the same authenticated subject cannot satisfy both review stages, including when requests arrive concurrently.
- **SR-C07:** assert exactly one second-review event for the same case, even when two independently authorized approvers submit concurrently.

The seven concurrency cases remain seven; no extra case is counted merely for restating the same race.

### 10.3 Runbook BOOT crosswalk

| Runbook case | Harness coverage |
|---|---|
| BOOT-01 | SR-001, SR-002 |
| BOOT-02 | SR-011, SR-012, SR-023 |
| BOOT-03 | SR-025 |
| BOOT-04 | SR-004, SR-005 |
| BOOT-05 | SR-013 plus a positive two-actor bootstrap assertion |
| BOOT-06 | SR-015 |
| BOOT-07 | SR-016 |
| BOOT-08 | SR-014 |
| BOOT-09 | SR-007 and SR-026 |
| BOOT-10 | SR-017 |
| BOOT-11 | SR-019 |
| BOOT-12 | SR-018 |
| BOOT-13 | Not yet covered: add a disposable-environment break-glass test before implementation, verifying named-authority gating, durable event attribution, and mandatory independent post-event review. |
| BOOT-14 | Not yet covered: add a disposable-environment stale-assignment review test verifying that the periodic review identifies an expired/dormant assignment and that revocation follows the same atomic path. |

BOOT-05's positive bootstrap assertion must not be inferred from negative tests SR-002/SR-011–SR-013; it must explicitly prove a valid two-person bootstrap succeeds and writes matching projection and audit records.

### 10.4 ADR SRR crosswalk

The ADR's SRR-01–SRR-18 are requirements, not an additional independent test count. Map them to the harness as follows:

- SRR-01–SRR-04 → SR-003–SR-006 (authentication and client-claim forgery).
- SRR-05–SRR-08 → SR-009–SR-010 and SR-C04 (stage separation and distinct subjects).
- SRR-09 → SR-007.
- SRR-10 → SR-C02 and SR-C06.
- SRR-11 → SR-011 and SR-023.
- SRR-12 → SR-019.
- SRR-13 → SR-018.
- SRR-14 → SR-014 and SR-C01.
- SRR-15 → SR-020.
- SRR-16 → must be added to the implementation suite as a review-domain invariant: a review against a non-quarantined event is denied with no review row written. This is a separate review-ledger test, not a staff-registry test.
- SRR-17 → must be added as a boundary test proving a staff review operation cannot mutate payment/refund/transaction state. Use synthetic disposable records only.
- SRR-18 → SR-021.

### 10.5 Revised implementation acceptance gate

Before this design can be considered test-complete:

1. Implement SR-001–SR-027 and SR-C01–SR-C07 against the separately approved schema.
2. Add explicit BOOT-13 and BOOT-14 tests.
3. Add the ADR's review-domain boundary tests SRR-16 and SRR-17 in the appropriate review-ledger/Edge Function test layer.
4. Demonstrate positive two-person bootstrap, successful revoke, and matching projection/event state—not only denial paths.
5. Add each executable test command to the CI workflow explicitly and verify a completed successful PostgreSQL 17 run.
6. Keep all tests synthetic and disposable; no live staff identities, production credentials, Supabase deployment, payments, or refunds.

This reconciliation is documentation only. It creates no schema, executable tests, privileges, role assignments, or production changes.


## 11. Existing implementation boundary audit (reviewed commit 856cb197)

The following observations are from static inspection of the current quarantine migrations, review-ledger migration, and Supabase function tree at commit `856cb1970b1bdee9783bcf205d2b5e45d3f21a2a`. They describe repository code only, not deployed production state.

### 11.1 Confirmed current behavior

- `billing.provider_event_quarantine_reviews` stores `reviewer_subject` and `reviewer_role` as caller-supplied text columns. Its checks validate allowed strings and stage/role consistency; they do not authenticate the human or prove that the subject owns the role.
- The insert trigger locks the parent provider-event row, requires the event to be quarantined, enforces a primary review before second review, and rejects the same reviewer subject at both stages. These are useful ledger invariants, not an authorization boundary.
- The review table has RLS enabled, no client grants, and SELECT/INSERT granted to `service_role` only. UPDATE, DELETE and TRUNCATE are guarded by append-only triggers.
- The current repository's Supabase function tree has no dedicated quarantine-review Edge Function or trusted staff-role lookup/provisioning RPC.
- The existing Billing Edge integration test covers plans, subscription and history endpoints. It does not exercise quarantine-review authentication or staff-role authorization.
- The SebPay refund webhook uses a server-side service-role credential to process verified provider events. That webhook is a provider-ingestion path, not an interactive staff-review identity path; it must not be reused as the reviewer authentication mechanism.

### 11.2 Security interpretation

At this commit, a database session operating with `service_role` can insert review rows with values that satisfy the table constraints and trigger rules. The database cannot distinguish a truthful reviewer identity from a fabricated `reviewer_subject` or `reviewer_role` supplied by that privileged caller.

This is not evidence that an untrusted mobile client can directly insert rows: the current table grants do not give `authenticated` or `anon` direct access. It is evidence that the missing server-side review boundary must authenticate the human and derive the subject and role before using privileged database access.

Do not expose the service-role credential to clients. Do not treat possession of that machine credential as proof of which human initiated a review.

### 11.3 Required implementation consequences

1. Add a dedicated review Edge Function only after the staff registry and trusted bootstrap design are approved.
2. Validate the user's access token using the established Supabase Auth path; derive the subject UUID from the validated user context, never request JSON.
3. Resolve the active role from the private registry on the server. Ignore client-supplied subject, role, email, admin flags, and metadata.
4. Replace or wrap direct privileged review insertion with one narrow database operation that re-checks the active assignment and inserts the review in the same transaction. The database must enforce event quarantine state, stage order, distinct subjects, and unique stages.
5. Decide explicitly whether `note` is an authorized action, which staff role may create it, and whether it is a distinct workflow permission. The current stage/role CHECK allows either recognized role for `note`; do not silently carry this permissive behavior into the new API.
6. Keep the provider webhook service-role path isolated from human review. It must never accept reviewer identity or role claims.
7. Add Edge Function tests for missing/invalid JWT, subject substitution, client role forgery, metadata forgery, reviewer/approver stage separation, revoked/expired role, authorization-store outage, and service-role credential non-disclosure.
8. Add database tests proving the atomic authorization-plus-insert path cannot race with revocation, and that direct client roles still cannot read or write the registry/review ledger.

### 11.4 Static-audit limitations

No Supabase project was queried. No deployed schema, deployed function, runtime JWT behavior, live role assignment, credential, payment, refund, or financial record was inspected or changed. This is a source audit of the named Git commit only.
