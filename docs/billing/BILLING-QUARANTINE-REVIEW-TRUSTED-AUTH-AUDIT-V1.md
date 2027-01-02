# Billing quarantine review — trusted identity boundary audit v1

**Status:** source audit and design gate only  
**Date:** 2027-01-02  
**Reviewed ref:** `856cb1970b1bdee9783bcf205d2b5e45d3f21a2a` (PR #156 head)  
**Scope:** authenticate and authorize staff before writing quarantine review records.  
**Non-actions:** no endpoint, migration, role assignment, secret, deployment, database write, financial correction, provider request, payment, or refund was created or executed.

## 1. Executive conclusion

The append-only review ledger in PR #156 enforces review ordering, distinct primary/second reviewers, immutability, and service-role-only table access. The latest reviewed commit also adds QRL-06b, a regression test that rejects TRUNCATE against the review ledger; its PostgreSQL 17 CI run succeeded. It does **not** authenticate the person represented by `reviewer_subject` or prove that the asserted `reviewer_role` was granted by a trusted authority.

The current repository snapshot contains authenticated-user Edge Functions and narrow service-role billing bridges, but no identified staff directory, staff-role assignment table, billing-review authorization policy, or quarantine-review API. Therefore, there is not yet a grounded authorization source from which to implement a trusted reviewer service.

**Decision: do not implement the review endpoint until the authoritative staff identity and role source is selected and verified.** A self-asserted role, user-editable metadata, request-body identity, or Android-side check is insufficient.

## 2. Confirmed repository facts

### User authentication

- `billing-history`, `billing-subscription`, and `billing-create-order` use `withSupabase({ auth: "user" })`.
- The order-creation function resolves the authenticated user through the server context and uses a server-only admin client for the privileged billing RPC.
- The read RPCs derive the user identity from `auth.uid()` and grant execution to `authenticated`; they are user-scoped, read-only operations.

### Privileged Billing boundary

- Billing data is held behind restricted schema/table privileges and narrow RPCs.
- The SebPay bridge revokes execution from `public`, `anon`, and `authenticated`, then grants execution to `service_role`.
- The quarantine review table similarly grants only SELECT/INSERT to `service_role`; it does not grant direct client writes.
- The review insert guard validates stage/role combinations, requires a primary review before a second review, and rejects the same subject acting in both stages.

### Missing staff authorization evidence

Within the reviewed branch tree, no staff-role table, staff directory, reviewer enrollment flow, billing-review policy, or quarantine-review Edge Function was identified. Existing user authentication proves the caller's Supabase user identity; it does not, by itself, establish a billing staff role.

## 3. Security gap

The current database boundary receives asserted `reviewer_subject` and `reviewer_role`. If a future backend forwards caller-supplied values without independently deriving them from a trusted identity and authorization source, an authenticated ordinary user could potentially be misrepresented as a reviewer by a defective or overly permissive endpoint.

The SQL's distinct-reviewer guard is a useful defense-in-depth control, but it cannot authenticate the subject or validate the role grant. Service-role possession must remain confined to trusted server execution.

## 4. Required architecture before implementation

1. **Choose the authoritative staff identity source.** Document whether staff are represented by Supabase Auth identities with administrator-managed trusted claims, or by a separate server-side staff/role registry. This repository audit did not establish either as already configured.
2. **Define role lifecycle.** Specify who can grant, revoke, and audit `billing_reviewer` and `billing_approver`; prohibit self-assignment and user-editable profile metadata as an authority source.
3. **Authenticate at the server boundary.** Validate the Supabase access token using the supported server authentication mechanism. Never trust a subject, email, role, or approval flag supplied in JSON or client-editable user metadata.
4. **Authorize every request.** Resolve the verified subject against the chosen trusted role source; require `billing_reviewer` for primary review and `billing_approver` for second review. Fail closed on missing, stale, ambiguous, or revoked authorization.
5. **Derive audit identity server-side.** Populate reviewer subject and role from the verified identity/authorization result, not from request fields. Bind the review to the quarantined event and a server-generated timestamp.
6. **Keep the database bridge narrow.** The service-role key stays in Edge Function/server secrets. The Android app and browser receive no service-role key, direct Billing schema access, or broad administrative RPC.
7. **Preserve two-person review.** Keep the database distinct-subject guard; additionally test concurrent review attempts and authorization revocation between requests.
8. **Add operational controls.** Apply request-size limits, rate limits, structured security logging without secrets or raw webhook bodies, access monitoring, and a documented break-glass process. Do not log bearer tokens.
9. **Keep review separate from correction.** A review record must not itself change refund, transaction, order, subscription, or webhook acknowledgement state. Any financial correction requires a separate design, approval, and test suite.

## 5. Minimum offline test matrix

| ID | Scenario | Expected result |
|---|---|---|
| RAI-01 | Missing, malformed, expired, or invalid user token | Denied; no review row |
| RAI-02 | Valid ordinary user without staff role | Denied; no review row |
| RAI-03 | Role supplied only in request JSON | Ignored; authorization denied |
| RAI-04 | Role present only in user-editable metadata | Denied |
| RAI-05 | Trusted reviewer role, primary review | Allowed for a quarantined event |
| RAI-06 | Reviewer attempts second-review role | Denied |
| RAI-07 | Trusted approver role, second review after primary | Allowed only for a different subject |
| RAI-08 | Same subject attempts both stages | Denied by server and database guard |
| RAI-09 | Revoked role or stale authorization | Denied |
| RAI-10 | Client attempts direct table/RPC access | Denied |
| RAI-11 | Service-role secret appears in client bundle/log | Build/security test fails |
| RAI-12 | Concurrent duplicate review submissions | One valid record per stage; no bypass |
| RAI-13 | Event is no longer quarantined | Denied; no review row |
| RAI-14 | Review request attempts financial state change | No financial state change |
| RAI-15 | Audit logs | Actor, decision, event reference and correlation ID recorded; no token/secrets/raw body |

Tests must run against disposable local infrastructure and synthetic identities. No production Supabase access or live provider activity is part of this phase.

## 6. Blocking decisions

Before code:
- Identify the authoritative staff identity/role source.
- Identify the trusted administrators allowed to grant/revoke reviewer roles.
- Confirm whether staff accounts require MFA or another step-up control.
- Define role revocation freshness and emergency access procedures.
- Confirm the supported Supabase Edge Function authentication pattern and test it locally.

Until these decisions are documented, the safe outcome is to keep PR #156 as a database-only draft proposal and not expose a review API.

## 7. Explicit non-actions

This audit did not create staff identities or roles, expose a review endpoint, add a service-role bridge for reviews, apply a migration, deploy an Edge Function, read or modify production billing data, resolve a quarantine, or authorize any refund.
