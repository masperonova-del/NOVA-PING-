# Billing staff-role registry — owner decision gate v1

**Status:** decision record template; no governance decision has been made  
**Parent:** staff-role registry ADR proposal (PR #158)  
**Purpose:** identify the minimum owner decisions required before implementation can safely begin.

> This document does not identify or authorize any person, assign a role, select a production project, or authorize SQL, migrations, credentials, or deployment. Do not fill personal identifiers into a public repository. Record sensitive identity details only in the owner's approved access-control system.

## 1. Current gate

**Implementation status: BLOCKED.**

The repository has design proposals for the private registry, bootstrap/revocation runbook, local test harness, and review Edge Function. These documents are not evidence that a trusted human authority or production process exists.

No default administrator, first-user promotion, client self-enrollment, user metadata, shared account, or bare service-role credential can serve as the human root of trust.

## 2. Decisions the project owner must make

Each decision must have an accountable owner, an independently reviewable approval, a dated record, and a reference to evidence held outside source control where it contains personal or security-sensitive information.

| ID | Required decision | Minimum acceptable evidence | Current status |
|---|---|---|---|
| ODG-01 | Confirm the legal/operational owner of the Supabase project and exact environment | Owner confirmation through the provider's normal account controls; project reference stored in restricted operations record | UNRESOLVED |
| ODG-02 | Name the human authority permitted to initiate initial staff-role provisioning | One individually attributable account; documented scope; MFA; no shared credentials | UNRESOLVED |
| ODG-03 | Name a distinct independent approver for initial bootstrap and privileged grants | Separate person and account; explicit approval of exact subject UUID, role, scope, and expiry/review date | UNRESOLVED |
| ODG-04 | Select the authenticated provisioning channel | Documented platform-supported process that authenticates the operator and records attributable approval; no public self-service endpoint | UNRESOLVED |
| ODG-05 | Decide how the first authority itself is established | Two-person bootstrap with independently verified subject and durable evidence; no self-promotion or implicit first-user rule | UNRESOLVED |
| ODG-06 | Decide whether one human may hold both reviewer and approver roles | Explicit least-privilege policy; regardless of role holdings, the same subject can never review both stages of one event | UNRESOLVED |
| ODG-07 | Name the break-glass authority and define its narrow scope | Individually attributable identity, MFA, expiry, emergency-only scope, independent post-event reviewer, and immutable event requirements | UNRESOLVED |
| ODG-08 | Approve periodic access-review policy | Review interval, dormancy threshold, expiry handling, no-use-history handling, independent attestation, and evidence retention | UNRESOLVED |
| ODG-09 | Approve the action policy for the note stage | Whether the note stage exists in v1, which role may create it, allowed fields, and whether it changes any workflow state | UNRESOLVED |
| ODG-10 | Approve operational evidence retention and incident handling | Retention period, audit access, incident owner, revocation SLA, and deletion/legal-hold rules | UNRESOLVED |

## 3. Provisioning-channel evaluation criteria

The owner must choose a concrete channel and document why it satisfies all criteria below. The options are evaluation categories, not an instruction to use a particular mechanism.

### Required properties

1. **Human authentication:** the operator is authenticated as an individual, not merely represented by a machine secret.
2. **Independent approval:** the approver is a different person and explicitly approves the exact target subject, role, and scope.
3. **Subject verification:** the target Supabase Auth UUID is independently verified against the intended account.
4. **Server-side enforcement:** no Android client, browser-supplied role claim, editable profile field, or public endpoint can grant/revoke a role.
5. **Atomic evidence:** assignment projection and append-only grant/revoke event commit in one transaction.
6. **Replay resistance:** an approved ticket or grant authorization cannot be replayed to create a second assignment/event.
7. **Revocation:** the same controlled path can revoke access, with deterministic serialization against concurrent reviews.
8. **Secret isolation:** service-role credentials, if required by the selected platform flow, remain server-side and are not treated as proof of human identity.
9. **Auditability:** a read-only verification can compare the resulting assignment and immutable event to the independent approval.
10. **Recovery:** failure, compromise, unavailable approver, and emergency revocation have explicit fail-closed behavior.

### Options that are not sufficient on their own

- A service_role key by itself: machine privilege does not identify the human requester or prove independent approval.
- A caller-provided UUID, email, role, is_admin, or user metadata: these are untrusted inputs.
- A public Edge Function or first-user signup: this creates a self-service escalation path.
- A manually inserted database row without a verified approval trail: it does not establish accountable provenance.
- A GitHub PR approval alone: repository review does not prove control of the Supabase project or authenticate a staff member for runtime Billing review.

If the selected platform channel cannot preserve individual attribution and two-person approval, the owner must select or design another controlled provisioning process before implementation.

## 4. Required decision record format

For every ODG item, record:

- Decision ID.
- Outcome: approved / rejected / deferred.
- Accountable owner role (not a personal name in this repository).
- Independent approver role.
- Date and opaque evidence/ticket reference.
- Rationale and scope.
- Expiry or next review date.
- Security review status.

Sensitive person names, Auth UUIDs, emails, project secrets, tokens, and account details must remain in the restricted owner-controlled record, not in this document or a public issue.

## 5. Implementation release gate

Implementation may be proposed only after all of the following are true:

- ODG-01 through ODG-10 have explicit outcomes; any deferred item is proven not to affect v1 scope.
- The owner and independent approver are distinct and individually attributable.
- The initial root-of-trust ceremony is testable in a disposable environment.
- The chosen provisioning channel is documented and threat-modelled.
- The private registry schema and immutable event model are approved.
- The review Edge contract uses one atomic authorization-plus-insert RPC and does not trust caller-supplied identity or role.
- BOOT-13 and BOOT-14 cases are implemented in the approved disposable test harness, not merely specified.
- SRR-16 and SRR-17 review-domain boundary tests are implemented.
- All relevant SQL, Edge, negative, fault-injection, and concurrency tests pass in CI.
- A separate explicit approval exists before any production migration or deployment.

If any condition is missing, keep the registry unprovisioned and review endpoint unavailable.

## 6. Current status and non-actions

At the time this document is authored, all ODG decisions remain unresolved. This file is a decision gate only.

No person was selected, no role granted, no project owner identity inferred, no secret handled, no database schema or executable test added, no Supabase project queried, no migration or function deployed, and no payment/refund/financial record touched.
