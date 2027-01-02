# ADR — Trusted staff role registry for Billing quarantine review v1

**Status:** proposal only; requires explicit architecture/security approval before implementation  
**Date:** 2027-01-02  
**Parent audit:** PR #157 — trusted quarantine reviewer authorization  
**Base ref:** 4cf8f2211587fcb8b3d0446fcfba473ca9cb446e  
**Scope:** choose a source of truth for Billing reviewer and approver authorization.  
**Non-actions:** no schema, endpoint, role assignment, secret, deployment, production query, payment, refund, or financial-state change.

## 1. Decision proposed

Adopt a **private server-side staff-role registry** as the authoritative source for Billing review permissions, rather than trusting role claims supplied by the Android client or user-editable profile metadata.

This is a proposal, not an approved implementation. The repository currently has no staff-role source. The registry would be introduced only after the project owner defines who is permitted to provision and revoke staff access.

The registry is separate from customer subscription roles and from the quarantine review ledger.

## 2. Identity and authorization model

- Authentication: validate the caller's Supabase Auth access token at the Edge Function boundary using the supported user-authenticated pattern already used by Billing functions.
- Subject: derive the immutable Supabase Auth user UUID from the validated request context. Never accept a reviewer UUID from JSON.
- Authorization: use a server-only Supabase admin client to resolve the subject against the private staff-role registry.
- Role: derive the role from an active registry assignment. Ignore any role, email, is_admin, reviewer, or approver flag sent by the client.
- Database bridge: only a narrow server-only RPC may read the role assignment or insert a review record. No direct client privileges on the private registry or review table.
- Service-role key: keep exclusively in server-side secret storage. Never ship it in Android, web assets, logs, or API responses.

## 3. Proposed data model

### Current assignment projection

Private table billing.staff_role_assignments:

- id UUID primary key
- user_id UUID, references the authenticated identity
- role_code constrained to billing_reviewer or billing_approver
- active boolean, default true
- granted_at timestamp
- granted_by_subject UUID, required
- revoked_at nullable timestamp
- revoked_by_subject nullable UUID
- grant_reference opaque operational ticket/reference, no secrets or personal data

Constraints:
- Unique active assignment per (user_id, role_code), implemented with a partial unique index.
- Revocation is a state transition, not deletion.
- A role assignment must not be self-granted by the target user.
- The grantor/revoker identity must come from a trusted server-side provisioning process, never request JSON.
- No default staff membership; absence of an active row means deny.

### Append-only provisioning audit

Private table billing.staff_role_assignment_events:

- assignment ID, subject user ID, role code
- action granted or revoked
- actor subject and timestamp
- opaque change/ticket reference
- concise reason code

Append-only: UPDATE, DELETE and TRUNCATE denied. No access for anon or authenticated; only narrow server-side functions may write. Avoid storing email addresses, tokens, secrets, or unnecessary personal data.

The event ledger provides accountability; the current assignment table provides the authorization projection. Both must change atomically in a trusted transaction.

## 4. Provisioning authority — unresolved blocker

A role registry is only as trustworthy as its grant/revoke process. Before implementation, the owner must choose and document:

1. The named operational authority allowed to provision or revoke staff access.
2. How that authority authenticates to a controlled server-side process.
3. Whether a second person must approve approver-role grants.
4. How emergency revocation is performed and audited.
5. How the initial authority is established without a public self-service endpoint.

**No public role-management endpoint is proposed.** The registry must not become self-service. A service-role-only SQL function is a technical boundary, not a complete governance process; possession of service_role must not be treated as a human identity.

Until this governance decision exists, no staff assignments should be created and no review API should be exposed.

## 5. Review request flow

1. Client sends a request with its normal Supabase access token and a quarantine event reference. It sends no reviewer subject or role.
2. Edge Function validates the token and obtains the authenticated user UUID.
3. Edge Function uses a server-only admin client to call a narrow authorization RPC.
4. RPC confirms an active role appropriate to the requested stage.
5. Edge Function passes the derived subject and role to a narrow review-write RPC.
6. Database constraints re-check event quarantine status, stage order, unique stage and distinct reviewer subjects.
7. Edge Function returns only a minimal result and correlation reference.

The authorization check and review insert must not permit caller-controlled identity substitution. Prefer one atomic RPC that verifies the active role and inserts the review under a single database transaction, so a concurrent revocation cannot race between separate authorization and insert operations.

## 6. Role matrix

| Operation | billing_reviewer | billing_approver |
|---|---:|---:|
| Read minimal quarantine case projection | Yes, if separately authorized | Yes, if separately authorized |
| Submit primary review | Yes | No |
| Submit second review | No | Yes |
| Act as both reviewers on one case | No | No |
| Grant/revoke staff roles | No | No |
| Modify refund/order/transaction/subscription | No | No |
| Resolve quarantine or acknowledge webhook | No | No |

Read access is not implied by write permission; it must be separately scoped and minimized.

## 7. Security requirements

- Fail closed for missing, invalid, expired, revoked, or ambiguous identity/role.
- Use a fixed search path for SECURITY DEFINER functions and revoke EXECUTE from public/client roles.
- Expose only narrowly scoped functions to service_role; do not grant broad schema/table access.
- Enforce least privilege and distinct reviewer subjects in both service and database layers.
- Re-check active role inside the same transaction as review insertion.
- Bound request size and rate; return non-enumerating authorization errors.
- Log actor subject, event reference, decision, and correlation ID; never log bearer tokens, service-role keys, webhook payloads, or secrets.
- Add monitoring for repeated denied access and unusual provisioning changes.
- Keep review writes separate from financial corrections and webhook acknowledgement decisions.

## 8. Required offline test matrix

| ID | Scenario | Expected result |
|---|---|---|
| SRR-01 | No authenticated token | Deny |
| SRR-02 | Valid customer token, no assignment | Deny |
| SRR-03 | Client supplies billing_approver in JSON | Ignore; deny unless registry grants role |
| SRR-04 | User-editable metadata claims approver | Ignore; deny unless registry grants role |
| SRR-05 | Active reviewer submits primary review | Allow |
| SRR-06 | Active reviewer submits second review | Deny |
| SRR-07 | Active approver submits second review after primary | Allow only if different subject |
| SRR-08 | Same subject submits both stages | Deny |
| SRR-09 | Assignment revoked before request | Deny |
| SRR-10 | Revocation races with review insert | Transaction yields a consistent deny/allow outcome; no stale authorization |
| SRR-11 | Target user attempts self-grant | Deny |
| SRR-12 | Ordinary authenticated user calls provisioning RPC | Deny |
| SRR-13 | Anon/authenticated accesses registry tables directly | Deny |
| SRR-14 | Duplicate active assignment | Constraint rejects |
| SRR-15 | Assignment history update/delete/truncate | Deny |
| SRR-16 | Review insert for non-quarantined event | Deny |
| SRR-17 | Review attempts financial mutation | No financial state change |
| SRR-18 | Service-role key in client bundle or logs | Security test fails |

All tests must use synthetic identities and disposable local PostgreSQL/Supabase-compatible infrastructure. No production role grants or Supabase deployment are part of this proposal.

## 9. Acceptance gates before implementation

- Owner explicitly approves the private registry approach.
- Provisioning authority and initial bootstrap are documented.
- Staff identity lifecycle and revocation procedure are documented.
- Atomic authorization-plus-review RPC is designed and threat-modelled.
- Offline SQL and Edge Function tests cover the matrix above.
- PR review confirms no client role can access staff assignments, review writes, or privileged RPCs.
- Separate approval is obtained before any production migration or deployment.

## 10. Explicit non-actions

This ADR does not create the registry, assign roles, choose a real staff member, provision an administrator, add an Edge Function, grant database privileges, alter review records, change financial state, acknowledge provider events, deploy Supabase, or perform any payment/refund.
