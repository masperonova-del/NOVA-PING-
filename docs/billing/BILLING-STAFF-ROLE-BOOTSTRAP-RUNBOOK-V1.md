# Billing staff-role registry — initial bootstrap and revocation runbook v1

**Status:** proposed operational procedure; not executable  
**Date:** 2027-01-02  
**Parent proposal:** PR #158  
**Base ref:** 174e970126f965c5dacfd7fd49c6e64168984d06  
**Purpose:** define how the first trusted Billing reviewer/approver authority could be established without self-service enrollment or a public admin endpoint.

> This runbook is a design artifact only. It does not authorize any person, create a role, access a production project, or instruct an operator to run SQL against production.

## 1. Preconditions — all must be satisfied

- The project owner has identified the actual Supabase project and verified ownership through the provider's normal account controls.
- The owner has explicitly approved the staff-role registry design and the named people who may hold each role.
- Two distinct humans are available for the initial bootstrap: an authorized project owner/operator and an independent witness/approver. They must use individually attributable accounts; shared credentials are prohibited.
- MFA is enabled on the relevant administrative accounts wherever supported.
- A change ticket exists with purpose, scope, requested role, subject UUID, approver identities, expiry/review date, and rollback/revocation plan. Do not place tokens, keys, passwords, or personal data in the ticket text.
- The code and migration have passed local disposable-environment tests and have been reviewed. No production execution occurs merely because these preconditions are written down.

If any precondition is missing, **stop**. Keep the registry unprovisioned and the review API unavailable.

## 2. Establishing the initial authority

There must be no hard-coded default administrator, seeded human UUID, public signup route, client-side role claim, or automatic promotion of the first signed-in user.

Proposed ceremony:

1. The project owner initiates a change ticket naming the exact Supabase Auth subject UUID to receive the initial role. A display name or email alone is not a stable identity key.
2. A second, distinct authorized human independently verifies the subject UUID against the intended account using an approved out-of-band channel and approves the exact role and scope.
3. The operator authenticates to the controlled administrative environment with their own account and MFA. No credentials are shared or pasted into source control, chat, ticket text, or logs.
4. A narrowly scoped, reviewed provisioning mechanism performs the initial grant. The mechanism must record the grantor, independent approver, subject, role, timestamp, and ticket reference atomically in the assignment projection and append-only event history.
5. A separate read-only verification confirms the exact active assignment and corresponding audit event. The two humans compare the result with the approved ticket.
6. The owner records completion and schedules a periodic access review.

The first authority must not be established by an unauthenticated SQL statement, a public Edge Function, a user-editable JWT claim, or an untracked manual database edit. If the selected Supabase platform cannot represent the independent approver and trusted actor provenance in the proposed flow, redesign the bootstrap before any production use.

## 3. Normal role grant

For each subsequent grant:

- Require a ticket and least-privilege role selection.
- Verify the subject UUID independently; do not rely on a caller-provided email.
- Require approval from an authorized grantor who is not the target.
- Require a second distinct approval for billing_approver grants.
- Apply an expiry or mandatory review date; avoid indefinite access by default.
- Record grant and audit event in one transaction.
- Verify the result through a read-only path.
- Notify the affected person through an approved channel without disclosing secrets.

No staff member may grant or elevate their own role. A reviewer cannot grant the approver role merely by virtue of being a reviewer.

## 4. Revocation and emergency response

Revoke access promptly when a person leaves the project, changes duties, loses account control, or no longer needs Billing review access.

1. Open an incident/change record with a non-sensitive reason code.
2. An authorized operator disables the assignment through the controlled server-side mechanism.
3. Append the revocation event atomically with the active-assignment change.
4. Verify that a subsequent authorization check is denied.
5. Review recent review actions by the subject for potential follow-up; do not automatically alter financial records.
6. Preserve audit history. Never delete the staff assignment history to hide or simplify a revocation.
7. For suspected account compromise, revoke relevant access first under the emergency procedure, then complete independent review and documentation.

Emergency revocation may use a designated break-glass authority, but the authority must be explicitly named, MFA-protected, narrowly scoped, logged, and reviewed after use. This proposal does not designate a break-glass person.

## 5. Periodic access review

At a defined interval (recommended monthly for privileged Billing roles):

- Compare active assignments with current operational need.
- Confirm the human still controls the identity account.
- Confirm role scope remains appropriate.
- Revoke dormant, expired, duplicate, or unjustified assignments.
- Have an independent person attest to the review.
- Retain the attestation reference and outcome in the audit record.

## 6. Minimum evidence retained

Retain only:
- immutable Auth subject UUID;
- role code and grant/revoke action;
- grantor and independent approver subject UUIDs;
- UTC timestamps;
- opaque ticket/change reference;
- concise reason code;
- outcome and correlation ID.

Do not retain passwords, access tokens, service-role keys, raw webhook bodies, payment instrument data, or unnecessary personal details.

## 7. Operational stop conditions

Stop provisioning and keep review access disabled if:

- project ownership or the target identity cannot be verified;
- the operator and approver are the same person;
- MFA or account security requirements are not met;
- the provisioning path accepts subject/role values from an untrusted client;
- the audit event cannot be committed atomically with the role change;
- a role grant is not independently verifiable;
- the database schema or deployed code differs from the reviewed commit;
- an unexpected production state or privilege is observed.

Do not improvise a manual database edit to bypass a failed control.

## 8. Acceptance tests before production consideration

Run only with synthetic identities in disposable local infrastructure:

| ID | Test | Expected |
|---|---|---|
| BOOT-01 | No bootstrap authority configured | No role can be granted |
| BOOT-02 | One person submits and approves own grant | Rejected |
| BOOT-03 | Target subject differs from verified ticket subject | Rejected |
| BOOT-04 | Role supplied by client instead of approved ticket | Ignored/rejected |
| BOOT-05 | Initial grant succeeds with two distinct authorized actors | Assignment and audit event committed atomically |
| BOOT-06 | Audit event insert fails | Assignment transaction rolls back |
| BOOT-07 | Assignment write fails | Audit event transaction rolls back |
| BOOT-08 | Duplicate active role assignment | Rejected |
| BOOT-09 | Revocation succeeds | Subsequent authorization denied |
| BOOT-10 | Revocation audit write fails | Revocation transaction rolls back or fails closed |
| BOOT-11 | Unauthorized user invokes provisioning function | Denied |
| BOOT-12 | Client attempts direct registry access | Denied |
| BOOT-13 | Break-glass use | Logged and requires independent post-event review |
| BOOT-14 | Periodic review identifies stale assignment | Revocation path exercised and verified |

## 9. Unresolved owner decisions

This runbook intentionally does not invent:
- the names or UUIDs of staff members;
- who is the project owner/operator or independent approver;
- the Supabase project reference or environment;
- the administrative authentication mechanism;
- the break-glass authority;
- the retention period or review cadence beyond the proposed monthly review.

These must be explicitly decided and documented before implementation or production access.

## 10. Non-actions

No staff identity or role was created, no migration or Edge Function was added, no SQL was executed, no production Supabase project was accessed, no credentials were handled, no billing record was changed, and no payment/refund was performed.
