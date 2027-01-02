# Billing quarantine review — cross-document readiness audit v1

**Status:** static documentation and repository audit; no implementation approval  
**Date:** 2027-01-02  
**Scope:** PRs #156, #157, #158, #160, #161, #162, and #163  
**Purpose:** reconcile the current design documents and state the exact remaining release blockers.

> This audit does not authorize implementation, production access, migrations, role provisioning, provider calls, payment/refund actions, or changes to financial records.

## 1. Executive result

**Readiness: NOT APPROVED FOR IMPLEMENTATION.**

The documents now describe a coherent intended security boundary: authenticated human identity, server-derived subject and role, a private staff-role registry, atomic authorization-plus-review insertion, append-only audit evidence, and deterministic serialization with revocation.

The design is materially specified, but the root of trust and governance decisions remain unresolved. The registry, provisioning path, review Edge Function, and executable test suite do not yet exist as part of this proposal chain. Documentation completeness must not be reported as implementation or runtime validation.

## 2. Reconciled document responsibilities

| PR | Artifact | Responsibility | Current limitation |
|---|---|---|---|
| #156 | Quarantine review ledger | Append-only review history and database workflow invariants | Stored reviewer fields are not proof of human identity |
| #157 | Trusted identity boundary | Identifies missing authentication/authorization boundary | No trusted staff-role registry yet |
| #158 | Registry ADR | Proposes private staff-role source of truth | Initial grant/revoke authority unresolved |
| #160 | Bootstrap/revocation runbook | Proposed two-person bootstrap, normal revocation, emergency response | No actual authority, project, or operator selected |
| #161 | Technical contract and harness plan | Registry transaction contract and synthetic test coverage | Tests specified, not implemented or executed |
| #162 | Review Edge Function contract | Authenticated request and one atomic review RPC | No Edge Function or RPC implemented |
| #163 | Owner decision gate | Enumerates owner governance decisions ODG-01–ODG-10 | All decisions remain unresolved |

## 3. Security invariants — consistent across the design

The following are treated as mandatory across the ADR, runbook, technical contract, harness plan, and Edge Function contract:

1. The caller's subject UUID is derived from validated Supabase Auth context, never request JSON.
2. The role is derived server-side from a private active assignment; client role claims and editable metadata are untrusted.
3. A reviewer may submit only the primary stage; an approver may submit only the second stage. A single subject cannot satisfy both stages, even if assigned both roles.
4. The review write must use one database transaction that locks the active assignment, then the provider event, verifies quarantine and stage rules, and inserts the review.
5. Grant/revoke operations and review insertion must use a consistent assignment-before-event lock order.
6. Assignment projection and append-only grant/revoke event must commit atomically.
7. Missing, invalid, expired, revoked, ambiguous, or unavailable authority fails closed.
8. The service-role credential is a server-side machine credential, not proof of human identity and never a client credential.
9. Human review is separate from provider webhook ingestion and cannot mutate payment, refund, order, transaction, or subscription state.
10. The legacy database allowance for the note stage is not authorization policy. V1 excludes it pending explicit owner policy.

## 4. Reconciliations and qualifications

### 4.1 Two-call versus one-call review flow

The ADR contains an initial two-step sketch (authorization lookup followed by review write), then recommends a single atomic operation. PR #162 resolves this ambiguity normatively: the Edge Function calls exactly one narrow RPC; the RPC re-derives the required role from the locked assignment and inserts the review in the same transaction. No separate Edge-side role preflight is permitted.

### 4.2 Periodic review cadence

The runbook describes monthly review as a recommendation, not an approved production policy. PR #161 and PR #163 correctly leave the review interval, dormancy threshold, expiry semantics, no-use-history handling, and attestation policy for explicit owner approval. A recommendation must not be converted into a production threshold by implementation.

### 4.3 BOOT-13 break-glass scope

The runbook's short acceptance row is expanded in PR #161 into BG-01–BG-10. The tested emergency capability is narrowly scoped to revocation only. It does not authorize emergency role grants, role elevation, review approval, or financial mutation. The break-glass actor and independent post-event reviewer must be distinct synthetic identities in disposable tests. No real break-glass authority has been nominated.

### 4.4 BOOT-14 periodic access review

PR #161 expands this into PA-01–PA-12. A periodic-review report is a candidate list, not authority to revoke. Every revocation must re-check current state and actor authority under lock and use the ordinary atomic revoke path. Missing usage history, stale reports, ambiguous policy, or registry outage must not cause automatic broad revocation.

### 4.5 Test coverage accounting

The harness plan distinguishes:
- 27 single-session registry cases, SR-001–SR-027;
- 7 two-session concurrency cases, SR-C01–SR-C07;
- 10 break-glass subcases, BG-01–BG-10;
- 12 periodic-review subcases, PA-01–PA-12;
- review-domain boundary requirements SRR-16 and SRR-17.

These are planned cases, not executed tests. The ADR's SRR identifiers are requirements cross-referenced to harness cases; they must not be counted as an additional independent registry suite. BOOT-05 also requires a positive two-person bootstrap assertion, not merely negative denial tests.

## 5. Owner decision gate

PR #163 lists ten unresolved owner decisions:

- ODG-01: confirm the actual Supabase project owner and environment.
- ODG-02: identify the individually attributable provisioning authority.
- ODG-03: identify a distinct independent approver.
- ODG-04: select an authenticated provisioning channel.
- ODG-05: establish the first authority without self-promotion or public self-enrollment.
- ODG-06: decide whether one human may hold both roles.
- ODG-07: define and authorize the narrow break-glass authority.
- ODG-08: approve periodic review, dormancy, expiry, and attestation policy.
- ODG-09: decide whether and how the legacy note stage is supported.
- ODG-10: approve evidence retention and incident handling.

Sensitive names, Auth UUIDs, emails, project identifiers, and credentials must remain in the owner's restricted record, not in a public repository.

## 6. Implementation release gates

Do not begin schema, RPC, Edge Function, or executable-test implementation until:

1. ODG decisions affecting v1 are explicitly approved by the actual project owner.
2. The root-of-trust ceremony and provisioning channel provide attributable human authentication and independent approval.
3. The registry schema and append-only event model are approved.
4. The one-RPC review transaction, lock order, revocation race behavior, and note-stage exclusion are reviewed against the actual repository base.
5. The BOOT-13 and BOOT-14 policy fixtures and review-domain boundary tests are approved.
6. Synthetic disposable tests are implemented for the full planned suite, including positive paths, fault injection, and concurrency.
7. GitHub Actions explicitly invokes the new test commands and a completed successful run is verified.
8. A separate, explicit production change approval is obtained before any production migration or deployment.

If any gate is missing, keep the registry unprovisioned and the review endpoint unavailable.

## 7. Current verification and non-actions

At the time of this audit, PRs #156, #157, #158, #160, #161, #162, and #163 were each observed as open, draft, and unmerged. Their PR metadata reported a clean/mergeable state at the time checked. That is repository mergeability only; it is not functional approval.

The reviewed files are documentation artifacts. No registry migration, provisioning RPC, review Edge Function, or executable staff-role test suite was created or run by this audit. No production Supabase project or credential was accessed. No real staff identity or role was inspected or assigned. No provider request, payment, refund, or financial record was touched.

## 8. Final disposition

**Documentation design: substantially reconciled.**  
**Governance/root of trust: unresolved.**  
**Implementation: blocked.**  
**Runtime/production validation: not performed.**

The next valid transition is an owner-approved decision record for the unresolved ODG items, followed by a separately reviewed implementation plan. Do not bypass this gate by seeding an administrator or using a service-role key as a human identity.


## 9. Stacked-branch synchronization finding

A commit comparison performed after the initial audit found that PR #162 was created from an earlier base commit than the current head of PR #161:

| Reference | Commit |
|---|---|
| Common ancestor | `94fc282ebb6d2bb66dcb7a76d5c1776c91a00038` |
| Current PR #161 head | `e6d870c5046eb5a569a8ab4c736d7381a9d79a0d` |
| Current PR #162 head | `b84acf8ac2d16c2c7f0f8921d951a4eb220f1260` |

The comparison reports **diverged**: the PR #162 head has three commits beyond the common ancestor, while the current PR #161 base has one. PR #162 still reports `mergeable: true` and `mergeable_state: clean`; this is not evidence of a merge conflict or a failed build.

**Required sequencing:** after PR #161 is accepted into its intended base, refresh/synchronize PR #162 against the updated base and re-check its diff, mergeability, and checks before treating the stacked chain as consolidated. Do not force-push or rewrite either branch as part of this documentation audit.

The same dependency applies to PR #164, which is stacked on PR #162. Its base should be refreshed only after PR #162's intended base has been reconciled. PR #163 is a parallel branch from PR #158 and is not part of the #161 → #162 stack.

This is a repository-history finding only. No branch was rewritten, rebased, merged, or force-updated during this audit.


## 10. Full stacked-branch dependency audit

A follow-up comparison checked each child PR's recorded base against the preceding parent PR head. The results identify additional stale bases beyond the #161 → #162 finding in §9:

| Dependency | Parent head | Child recorded base | Comparison result | Interpretation |
|---|---|---|---|---|
| #156 → #157 | `856cb1970b1bdee9783bcf205d2b5e45d3f21a2a` | `3f026b67086b62bb7a3f748d324b051796d67885` | `behind`, by 1 commit | #157 base is one commit behind #156 head |
| #157 → #158 | `150c501e5c126049708b36a82bc344c87112d3b0` | `4cf8f2211587fcb8b3d0446fcfba473ca9cb446e` | `behind`, by 1 commit | #158 base is one commit behind #157 head |
| #158 → #160 | `174e970126f965c5dacfd7fd49c6e64168984d06` | `174e970126f965c5dacfd7fd49c6e64168984d06` | `identical` | Base is aligned |
| #160 → #161 | `c326bba93f15ab8188bf2df5503c2a7c9bce605d` | `c326bba93f15ab8188bf2df5503c2a7c9bce605d` | `identical` | Base is aligned |
| #161 → #162 | `e6d870c5046eb5a569a8ab4c736d7381a9d79a0d` | `94fc282ebb6d2bb66dcb7a76d5c1776c91a00038` | `behind`, by 1 commit | #162 base is one commit behind #161 head |
| #162 → #164 | `b84acf8ac2d16c2c7f0f8921d951a4eb220f1260` | `b84acf8ac2d16c2c7f0f8921d951a4eb220f1260` | `identical` | Base is aligned |
| #158 → #163 | `174e970126f965c5dacfd7fd49c6e64168984d06` | `174e970126f965c5dacfd7fd49c6e64168984d06` | `identical` | Parallel decision-gate base is aligned |

**Required sequencing:** do not synchronize child branches in isolation or merge around the dependency chain. After each parent PR is accepted into its intended base, refresh the next child against the resulting parent branch and re-check the full PR diff, mergeability, and checks. The currently stale links are #156 → #157, #157 → #158, and #161 → #162. #164 is aligned to #162's current head, and #163 is aligned to #158's current head; re-check each after its parent changes.

GitHub's `behind` comparison status describes commit ancestry only. It does not itself establish a content conflict, failed test, or functional defect. No branch was rebased, force-pushed, merged, or otherwise modified by this audit.
