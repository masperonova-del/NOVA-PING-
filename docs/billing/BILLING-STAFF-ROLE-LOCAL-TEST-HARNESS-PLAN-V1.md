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
2. Implement BOOT-13 and BOOT-14 as specified in §12 below.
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


## 12. BOOT-13 and BOOT-14 — detailed test specifications

These specifications close the two coverage gaps identified in §10.3. They remain design-only until the owner approves the bootstrap authority, assignment schema, periodic-review policy, and executable implementation. They do not nominate a real break-glass person or set a production dormancy threshold.

### 12.1 BOOT-13 — break-glass authority and independent post-event review

**Purpose:** prove that emergency access is unavailable by default, can be exercised only through a pre-authorized and attributable synthetic authority in the disposable test environment, and cannot be self-certified after use.

**Synthetic fixture requirements:**
- Start with no break-glass authority configured; default state is disabled.
- For positive-path tests, seed only a test-only authority record using synthetic UUIDs and an explicit test fixture. The fixture must not be part of production migrations or default application seeds.
- Use distinct synthetic identities for the break-glass actor and the independent post-event reviewer.
- Model the authority's allowed scope and validity window as explicit fixture data. Do not infer scope from a generic administrator flag.

**Cases and assertions:**

| Subcase | Scenario | Required assertion |
|---|---|---|
| BG-01 | Break-glass authority is absent or disabled | Emergency operation is denied; no assignment or event row is written |
| BG-02 | Caller claims break-glass authority in JSON or user metadata | Claim is ignored/rejected; no privileged operation occurs |
| BG-03 | Actor is not the configured synthetic authority | Denied; projection and audit ledger remain unchanged |
| BG-04 | Configured authority acts outside its fixture scope or validity window | Denied; no partial write |
| BG-05 | Authorized synthetic authority invokes emergency revocation within scope | Revocation and immutable break-glass event commit atomically; event records actor, target, scope/reason code, UTC timestamp, correlation reference, and required review deadline/reference |
| BG-06 | Event append fails during emergency revocation | Entire revocation transaction rolls back |
| BG-07 | Break-glass actor attempts to perform the independent post-event review | Rejected; event remains pending independent review |
| BG-08 | Distinct authorized synthetic reviewer completes post-event review | Exactly one immutable review/attestation is appended and linked to the emergency event |
| BG-09 | Post-event review is overdue or absent | State remains flagged as requiring review; no automatic deletion or rewriting of the original event |
| BG-10 | Same emergency event is replayed | Idempotent response or explicit duplicate rejection; never duplicate revocation/event records |

**Required invariants:**
1. No break-glass authority is seeded or enabled by default.
2. The authority is represented by an explicit server-controlled configuration/registry entry; client claims never create authority.
3. Emergency action is narrowly scoped. This test suite authorizes emergency revocation only; it does not imply emergency grant, role elevation, review approval, or financial mutation.
4. Attribution and revocation state commit in one database transaction.
5. Post-event review is performed by a distinct identity and is a separate append-only event.
6. Missing authority, configuration ambiguity, registry outage, or audit failure fails closed.
7. The test must assert final assignment and ledger state after both success and injected failure.

**Concurrency extension:** race a break-glass revocation against a normal review authorization using the same assignment-lock order defined by the review Edge contract. If revocation serializes first, the review is denied. If the review serializes first, it may complete before revocation; the emergency event must not retroactively alter the earlier review.

### 12.2 BOOT-14 — periodic review of stale assignments

**Purpose:** prove that a periodic access review identifies assignments that are expired, dormant, duplicated, or no longer justified, and that any resulting revocation uses the normal atomic grant/revoke mechanism.

**Policy inputs:** the owner must approve the review interval, dormancy threshold, expiry semantics, and required independent attestation before production use. Tests must use explicit injected policy values and a fixed as_of timestamp; do not hard-code an unapproved production threshold or depend on wall-clock sleeps.

**Synthetic fixture set:**
- active assignment within policy;
- expired assignment;
- assignment whose last attributable use is older than the injected dormancy threshold;
- assignment with no recorded use, handled according to an explicit policy fixture;
- already revoked assignment;
- duplicate or inconsistent projection/ledger fixture, if the approved schema permits constructing one safely in disposable tests.

**Cases and assertions:**

| Subcase | Scenario | Required assertion |
|---|---|---|
| PA-01 | Run periodic review with no stale assignments | No revocation is created; report records zero actionable findings |
| PA-02 | Assignment expiry is before fixed as_of | Assignment is identified as expired; candidate is not silently treated as active |
| PA-03 | Last attributable use exceeds injected dormancy threshold | Assignment is identified as dormant according to the test policy |
| PA-04 | Assignment has no use history | Apply the explicitly injected no-history policy; never guess a threshold or silently classify it as safe |
| PA-05 | Assignment already revoked | No duplicate revoke event is appended |
| PA-06 | Independent reviewer attests to the periodic review | Attestation is attributable, immutable, and linked to the review batch/reference |
| PA-07 | Periodic review proposes revocation but actor lacks revocation authority | No assignment or ledger change |
| PA-08 | Authorized revocation succeeds | Assignment becomes inactive and exactly one matching immutable revoke event commits atomically |
| PA-09 | Audit append fails during periodic-review revocation | Assignment remains unchanged; transaction rolls back |
| PA-10 | Assignment is refreshed/confirmed as justified before revocation | Re-check current state under lock; stale candidate is not revoked from an outdated report |
| PA-11 | Periodic review races with a concurrent grant/revoke | Deterministic serialized outcome; projection and ledger remain consistent, with no duplicate event |
| PA-12 | Periodic review process or registry is unavailable | Fail closed, emit a bounded operational failure result, and do not revoke based on incomplete data |

**Required invariants:**
1. The review report is a candidate list, not authority to revoke by itself.
2. Every revocation must re-check current assignment state and actor authorization at commit time.
3. Revocation and immutable event append occur atomically through the same approved path used by ordinary revocation.
4. Periodic attestation is distinct from the revocation event and must identify an independent reviewer where policy requires one.
5. Missing last-use data, unavailable registry, ambiguous policy, or stale report must never cause automatic broad revocation.
6. The test uses deterministic timestamps and explicit policy fixtures; no real scheduled job, production account, or live credential is involved.

### 12.3 CI and coverage accounting update

- BOOT-13 is covered by BG-01–BG-10.
- BOOT-14 is covered by PA-01–PA-12.
- The harness must implement these subcases in disposable PostgreSQL/Edge test infrastructure after the schema and authority model are approved.
- Add explicit test commands and path filters to the relevant workflow in the same implementation PR; do not alter CI merely to manufacture a run for this documentation-only update.
- Acceptance requires every subcase to pass, including fault injection and concurrency checks, plus an independently verified completed CI run.
- Until then, report these cases as **specified, not implemented or executed**.



## 13. Direct-DML bypass closure — least-privilege regression tests (2027-01-02)

The Edge Function contract PR #162 §12 identifies an alternate write path in the existing review-ledger grants: `service_role` currently has direct SELECT and INSERT privileges on `billing.provider_event_quarantine_reviews`. The future atomic review RPC must be the only approved review-write path. These tests are design specifications only; they do not alter the existing migration or authorize a privilege change.

### 13.1 Required single-session privilege tests

| ID | Scenario | Required assertion |
|---|---|---|
| SR-028 | Direct review-ledger INSERT as `service_role` | Denied by PostgreSQL privilege enforcement; review-row count and ledger state remain unchanged. |
| SR-029 | Direct review-ledger SELECT as `service_role` | Denied unless a separately approved, narrowly scoped server read path is documented and tested. No implicit read privilege is retained merely because the role can invoke the write RPC. |
| SR-030 | Intended atomic review RPC invocation as `service_role` | EXECUTE on the exact approved RPC succeeds for a valid synthetic actor and case; the caller has no direct INSERT/SELECT privilege on the ledger and cannot supply a role assertion. |
| SR-031 | Alternate privileged writer inventory | Static migration/function audit identifies every grant, function owner, SECURITY DEFINER routine, trigger path, and server function capable of writing the review ledger; no undocumented direct or alternate writer remains. |

### 13.2 Function-owner and privilege assertions

The disposable PostgreSQL suite must additionally assert:

1. The RPC owner is a dedicated least-privilege non-login role, not `service_role`, `postgres`, or a broad application owner.
2. The function owner has only the table/schema privileges required by the RPC; it receives no unrelated schema-wide write privileges.
3. `service_role` receives EXECUTE only on the exact approved RPC if the Edge Function continues to invoke it through `ctx.supabaseAdmin.rpc(...)`.
4. `public`, `anon`, and `authenticated` cannot execute the RPC or access the private registry/review ledger directly.
5. The RPC uses a fixed `search_path`, schema-qualified object references, strict input validation, server-derived actor attribution, active-assignment revalidation, event-state locking, stage checks, and append-only insertion in one transaction.
6. Failed authorization, failed validation, or injected insert failure leaves no review row and no partial audit/authorization state.
7. No grant inherited through PUBLIC, role membership, default privileges, or another SECURITY DEFINER routine reintroduces direct access.

Tests must inspect effective privileges (including inherited role membership and function EXECUTE grants), not only the text of the intended GRANT/REVOKE statements. Use disposable PostgreSQL 17 roles and synthetic records only.

### 13.3 Acceptance and status accounting

- The single-session suite increases from 27 to **31 specified cases (SR-001–SR-031)**.
- SR-028–SR-030 are executable database privilege/RPC tests once the approved schema and RPC exist; SR-031 is a static repository-wide writer audit with a documented inventory.
- The test implementation must be included in the same owner-approved implementation PR as the privilege migration and RPC. CI must run the tests against disposable PostgreSQL 17 and report a completed successful run.
- Do not alter the existing PR #156 migration or grant/revoke privileges in this documentation-only change.
- Until implemented and run, SR-028–SR-031 are **specified, not implemented or executed**. The current direct INSERT grant to `service_role` remains an observed repository risk; this plan does not claim it has been closed.
