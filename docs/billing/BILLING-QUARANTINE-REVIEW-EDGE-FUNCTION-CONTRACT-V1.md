# Billing quarantine-review Edge Function contract v1

Status: design proposal only. This document does not create an Edge Function, database object, credential, role assignment, or deployment.

Reviewed against repository commit `94fc282ebb6d2bb66dcb7a76d5c1776c91a00038`.

## 1. Purpose and trust boundaries

Introduce one authenticated human-review endpoint for quarantined provider events. It must not become a payment/refund endpoint and must not resolve, retry, replay, or mutate financial records.

The current repository already uses `withSupabase({ auth: "user" }, ...)` for authenticated Billing endpoints. In particular, `billing-create-order/index.ts` demonstrates the concrete pattern: call `ctx.supabase.auth.getUser()` after the wrapper validates the JWT, validate the returned `user.id`, then invoke the privileged operation through `ctx.supabaseAdmin.rpc(...)`. The review endpoint should follow this repository-proven pattern rather than assuming an unverified context property or a separate client-side identity mechanism. Keep privileged database credentials exclusively server-side.

Trust boundaries:

1. Supabase Auth validates the bearer token before the handler runs.
2. The handler obtains the authenticated subject UUID from the trusted server-side auth context. It never accepts a subject, role, email, or privilege claim from request JSON.
3. A private server-side credential may invoke one narrow review RPC. It must never be sent to the client.
4. The RPC re-checks the active role assignment and performs authorization plus review insertion in one database transaction.
5. The provider webhook remains a separate machine-to-machine ingestion path and is not an identity provider for human reviewers.

Do not assume a verified JWT alone grants a review role. Authentication answers “who is signed in”; the private registry answers “what may this subject do now”.

## 2. Proposed endpoint

- Function directory: `supabase/functions/billing-quarantine-review/`
- Method: `POST` only
- Content type: `application/json`
- Authentication: required Supabase user JWT using the existing `withSupabase({ auth: "user" }, ...)` convention.
- Request size: bounded; reject oversized bodies before parsing.
- CORS: follow the repository's existing shared HTTP conventions; do not introduce wildcard credentialed CORS.
- No GET/list endpoint in v1. Review history access requires a separately approved read policy.

The exact function name and deployment configuration remain subject to repository owner approval.

## 3. Request contract

Accepted request fields:

```json
{
  "provider_event_id": "uuid",
  "case_reference": "CASE-2027-0001",
  "review_stage": "primary",
  "outcome_code": "insufficient_evidence",
  "rationale": "Evidence does not establish a reliable provider outcome.",
  "evidence_references": ["evidence-ref-001"]
}
```

Validation:

- `provider_event_id`: required UUID, must identify an existing quarantined event.
- `case_reference`: required bounded string, maximum 128 characters.
- `review_stage`: only `primary` or `second_review` in v1.
- `outcome_code`: exact allow-list already defined by the review ledger.
- `rationale`: required, bounded to 1–1000 characters.
- `evidence_references`: optional array, maximum 20 bounded opaque references. Never accept raw provider payloads, signatures, credentials, card/bank details, or secrets.
- Reject unknown fields, malformed JSON, wrong types, oversized input, and invalid enum values.

Explicitly forbidden request fields include `reviewer_subject`, `reviewer_role`, `actor_id`, `grantor_id`, `approver_id`, `is_admin`, and arbitrary user metadata. Reject them rather than silently trusting or persisting them.

The current ledger has a `note` stage that permits either role at the CHECK-constraint level. That is not an adequate authorization policy. V1 deliberately excludes `note` until the owner defines its permission, audit semantics, and whether it is a separate operation.

## 4. Role and stage authorization

The server derives the subject UUID from `ctx.supabase.auth.getUser()` and resolves no role in a separate Edge-side preflight. The private registry authorization is performed inside the single atomic database RPC described in §5.

| Requested stage | Required active role | Additional condition |
|---|---|---|
| `primary` | `billing_reviewer` | No primary review already exists |
| `second_review` | `billing_approver` | A primary review exists and belongs to a different subject |

A `billing_approver` is not implicitly a `billing_reviewer`; do not infer role inheritance. A single subject cannot satisfy both stages, even if that subject holds both roles.

The registry must be inaccessible to `anon` and `authenticated` clients. No public role lookup, self-enrollment, client-side role cache, or user-editable metadata may grant authority.

## 5. Atomic database operation

The Edge handler must call exactly one narrow RPC for a review write. Conceptual inputs:

- authenticated actor UUID derived by the handler from validated auth context;
- event UUID;
- case reference;
- stage;
- outcome code;
- rationale;
- evidence-reference array.

The actor UUID is an internal server-derived argument, never copied from request JSON. The RPC must not accept a role argument. It must derive the required role from the requested stage and query the private registry itself.

Within one transaction, the RPC must:

1. Lock the matching active role-assignment row using the same lock discipline as grant/revoke operations.
2. Verify the assignment is active and valid at the transaction's authorization point.
3. Lock the provider-event row and require `processing_status = 'quarantined'`.
4. Enforce stage prerequisites and distinct reviewer/approver subjects.
5. Insert the append-only review record using the authenticated actor UUID and role derived from the locked assignment.
6. Commit the authorization decision and review insert atomically.

Use one documented lock order across review, grant, and revoke paths. The proposed order is assignment row first, provider-event row second, review-ledger insert last. All competing operations must use that order to avoid deadlocks.

Revocation race semantics must be deterministic:

- If revocation acquires and commits the assignment lock first, the review must fail.
- If review acquires the lock first, the review may commit before revocation; the revoke then takes effect for subsequent operations.
- Never authorize from a role lookup performed only in the Edge handler and then insert later without a database re-check.

RPC hardening requirements: fixed `search_path`, schema-qualified object names, least-privilege owner, no dynamic SQL unless strictly necessary, execute permission only for the intended server role, and explicit denial to `public`, `anon`, and `authenticated`. Do not return registry contents or internal authorization details.

## 6. Edge handler flow

1. Enforce method and content type.
2. Require the authenticated user context supplied by the existing Supabase wrapper.
3. Derive the actor UUID from that trusted context; fail closed if absent or malformed.
4. Parse and validate the request allow-list. Reject caller-supplied identity/role fields.
5. Call the single narrow RPC through `ctx.supabaseAdmin.rpc(...)`, following the existing `billing-create-order` privilege-boundary pattern. Pass the UUID returned by `ctx.supabase.auth.getUser()` as the actor input; never forward untrusted actor or role fields. Do not perform a separate role-check RPC.
6. Map known safe outcomes to stable HTTP responses. Do not expose SQL text, table names, registry state, JWT claims, or service-role errors.
7. Emit only privacy-minimized operational logs: request correlation ID, function outcome category, and timing. Do not log bearer tokens, rationale text, evidence references, or full request bodies.

The handler must not call SebPay, other providers, refund RPCs, transaction/order mutation RPCs, or any network destination outside the configured Supabase project.

## 7. HTTP response contract

| Condition | HTTP | Public error |
|---|---:|---|
| Missing/invalid JWT | 401 | `unauthorized` |
| Wrong method | 405 | `method_not_allowed` |
| Invalid body/unknown field | 400 | `invalid_request` |
| Authenticated but no required active role | 403 | `forbidden` |
| Event absent/not quarantined | 404 or 409, owner to choose consistently | `review_not_available` |
| Stage already recorded / stage prerequisite absent | 409 | `review_conflict` |
| Authorization registry or RPC unavailable | 503 | `review_unavailable` |
| Successful insert | 201 | `review_recorded` |

Do not distinguish “subject exists but role revoked” from “subject never had the role” in the public response. Internal metrics may classify the failure without disclosing subject or registry details.

## 8. Required tests before implementation approval

### Edge integration tests

- Missing token and malformed/expired token do not reach the privileged RPC.
- Valid user A and user B produce their respective server-derived subject IDs.
- JSON attempts to substitute subject, role, email, admin flag, or user metadata are rejected.
- Reviewer cannot submit `second_review`; approver cannot submit `primary` unless separately granted that exact role.
- A revoked, expired, or not-yet-valid assignment is denied.
- A registry outage fails closed and returns generic 503.
- The response and logs never disclose the service-role credential or authorization-store details.
- Unsupported `note` stage is rejected.
- Provider webhook path cannot invoke this human-review endpoint as an authenticated reviewer.

### Database and concurrency tests

- Direct `anon` and `authenticated` access to the private registry and review ledger is denied.
- RPC cannot be executed by `public`, `anon`, or `authenticated`.
- The RPC derives role from the locked assignment; there is no role parameter.
- A forged actor UUID supplied at HTTP level has no effect.
- Revocation-first and review-first races satisfy the semantics in §5.
- Two concurrent primary reviews result in at most one insert.
- Two concurrent second reviews result in at most one insert.
- Same subject cannot occupy both stages.
- A failed authorization leaves no review row.
- A failed insert leaves no partial authorization/audit side effect.
- The event must remain quarantined at the database authorization/insert point.
- No order, transaction, refund, subscription, or payment row changes in any review test.

All tests must use synthetic identities and disposable local/CI data. They must be added explicitly to the relevant GitHub Actions workflow and verified by a completed successful run before implementation is considered validated.

## 9. Open owner decisions

Implementation must not begin until the repository owner resolves:

1. Exact private registry schema and authoritative root-of-trust bootstrap mechanism.
2. Who is authorized to grant/revoke roles and who independently approves those changes.
3. Whether a subject may hold both roles (even though it cannot review both stages of one event).
4. Whether `note` is needed and, if so, its allowed role and audit semantics.
5. Public status code choice for absent versus non-quarantined event.
6. Retention and periodic review requirements for role assignments and review evidence.
7. Exact secret-management approach for the server-only RPC credential, if the chosen invocation model requires it.

## 10. Cross-document reconciliation and implementation alignment

This contract is the detailed endpoint design and is intended to refine earlier proposal documents without silently changing their status:

- ADR #158 §5 sketches an authorization RPC followed by a review-write RPC, then recommends a single atomic RPC in its next paragraph. For implementation, the two-call sketch is superseded: use exactly one RPC that derives the role from the locked private assignment and inserts the review in the same transaction. The Edge Function must not pass a caller-asserted or separately preflight-derived role.
- The technical contract and harness in PR #161 remain prerequisites for the registry/root-of-trust and local test design. The unresolved bootstrap authority remains a hard implementation blocker; this endpoint contract does not approve it.
- The harness plan in PR #161 now specifies BOOT-13 break-glass authority and independent post-event review (BG-01–BG-10) and BOOT-14 periodic stale-assignment review (PA-01–PA-12). These cases are specified but not implemented or executed; they remain blocked on the approved authority model, registry schema, and periodic-review policy.
- The existing review-ledger SQL has columns `provider_event_id`, `case_reference`, `review_stage`, `outcome_code`, `rationale`, `evidence_references`, `reviewer_subject`, and `reviewer_role`. The request fields in §3 align with the first six; the last two must be derived server-side and are never accepted from the client. The ledger's current CHECK constraint still permits `note`; the v1 API excludes it, and a future schema/API decision must reconcile that legacy database allowance rather than assuming the CHECK itself enforces the new policy.
- The existing insert trigger locks the provider-event row and requires its status to be `quarantined`. The future review RPC must lock the role-assignment row first and then the event row, matching the lock order in §5, so grant/revoke and review paths do not invert locks.

These are normative implementation clarifications for this proposed endpoint; they do not modify the earlier PRs or authorize code deployment.

## 11. Scope and non-claims

This is a static design contract only. No function, SQL migration, RPC, registry, credential, test, or deployment was created. No Supabase project or production environment was accessed. No payment, refund, provider request, or financial record was touched.

The contract is not proof that Supabase Auth, the registry, or the proposed RPC is deployed or operational.


## 12. Direct-DML bypass closure — mandatory least-privilege correction

The existing review-ledger migration grants `service_role` both SELECT and INSERT on `billing.provider_event_quarantine_reviews`. This means a server process holding the service-role credential can insert a syntactically valid review row without invoking the future atomic authorization RPC. The proposed Edge Function flow alone does not remove that alternate database write path.

Before enabling the review endpoint, the implementation migration must close this bypass:

1. Revoke direct INSERT on the review ledger from `service_role` (and keep direct access denied to `public`, `anon`, and `authenticated`). Revoke direct SELECT too unless a separately approved server read path requires it.
2. Give the narrow review RPC only the table privileges it needs through a dedicated least-privilege, non-login function owner; do not make `service_role` the function owner.
3. Grant `service_role` EXECUTE on that one RPC only if the approved Edge invocation model continues to use `ctx.supabaseAdmin.rpc(...)`. Do not grant broad schema/table privileges to make the RPC work.
4. Keep the RPC's fixed `search_path`, schema-qualified references, strict input validation, server-derived actor attribution, active-role re-check, event-state lock, stage checks, and append-only insert in one transaction.
5. Add disposable PostgreSQL tests proving direct INSERT by `service_role` is denied, direct client access remains denied, the intended RPC path succeeds, and failed authorization creates no row.
6. Audit every other function and migration that can write to the ledger; no alternate privileged write path may remain undocumented.

This is a required implementation correction to the existing contract, not an authorization to change the current migration, create the RPC, or deploy anything. The existing PR #156 migration remains unchanged until the owner-approved implementation PR.

