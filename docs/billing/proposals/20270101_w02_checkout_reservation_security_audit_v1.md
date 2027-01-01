# NOVA PAY — W-02 checkout reservation security audit v1

**Status:** Audit findings and contract proposal only — no schema, grants, production data, or provider configuration changed.  
**Branch:** `docs/nova-pay-server-contract-v1`  
**Scope:** `billing.reserve_checkout_session_attempt_v1(uuid,text,text,text)`, its trigger/index interactions, and the current disposable PostgreSQL acceptance coverage.

## 1. Executive result

The reservation primitive has a sound concurrency foundation: it locks the parent order before allocating an attempt, reuses an existing active attempt, and persists a provider idempotency key before any provider network request. The existing eight-scenario concurrency suite exercises important retry, recovery, replacement, and late-event behavior.

W-02 is **not yet security-complete**. The reviewed SQL has a concrete expiry gap: an order whose status is still `created` or `pending` can receive a new checkout attempt even after `orders.expires_at`. The routine also relies on database constraints rather than explicit argument validation for provider account/environment values. Its SECURITY DEFINER owner is not explicitly assigned or constrained. Finally, the current concurrency tests call the routine as the database test superuser; they do not prove its effective service-role-only execution boundary.

No provider call is made by this routine. No order is marked paid and no subscription is created by the routine.

## 2. Verified behavior

The proposal routine currently:

1. Selects the order by ID with `FOR UPDATE`, serializing reservations for one order.
2. Allows only `created` or `pending` order statuses.
3. Validates the provider code syntax.
4. Requires the order's request fingerprint pair.
5. Prevents changing an already assigned provider code/account/environment binding.
6. Assigns the first provider binding to the order.
7. Reuses a session in `creating`, `ready`, `pending`, or `unknown`.
8. Otherwise allocates the next attempt number and inserts a `creating` session with a persisted provider idempotency key.
9. Uses `SECURITY DEFINER` and `SET search_path = pg_catalog`, revokes execution from `PUBLIC`, `anon`, and `authenticated`, and grants execution to `service_role`.

The order row lock is the principal serialization mechanism for the `max(attempt_number) + 1` allocation. The partial unique index on one active session per order is an additional invariant.

## 3. Findings

### W02-01 — Expired order can receive a fresh checkout attempt

**Severity: High / must fix before W-02 acceptance.**

The function checks `status IN ('created','pending')` but does not compare `expires_at` with a single database decision timestamp. Therefore an order that remains in one of those statuses after its persisted expiry can receive a new session when no active session exists.

Required behavior:
- Capture one database timestamp for the decision.
- Preserve idempotent recovery of an already-existing active attempt, including an unresolved `unknown` attempt, so a timeout does not create a duplicate.
- Do not allocate a *new* attempt when the order is past `expires_at`.
- Return a stable domain error for this case; do not mutate the order to `expired` inside the reservation primitive. W-06 owns order lifecycle transitions.

Add tests for expired `created` and expired `pending` orders with no active session, plus a separate test proving an existing unresolved active attempt remains reusable according to the approved recovery policy.

### W02-02 — Provider account/environment validation is implicit

**Severity: Medium / required contract hardening.**

The function validates the provider code, but it does not explicitly validate `p_provider_account_key` or `p_provider_environment`. Table constraints eventually reject null/invalid values during the update or insert, but those failures are indirect and do not establish that the supplied account is an approved server configuration.

Required behavior:
- Reject null, empty, whitespace-only, overlong account keys and unsupported environments before attempting the order update.
- Accept only the documented environment values `sandbox` and `production`.
- The Edge Function/worker must resolve provider code, account key and environment from server-controlled configuration. They must not be copied from request JSON or user-editable metadata.
- Do not hardcode a provider account or claim that the database can authenticate a provider account merely from its string identifier.

Add negative tests for null, empty, whitespace-only and overlong account keys, null/unsupported environments, and provider-account/environment switching after the initial binding.

### W02-03 — SECURITY DEFINER owner is not explicitly constrained

**Severity: High / security design gate.**

The function definition does not include an explicit `ALTER FUNCTION ... OWNER TO ...` or an owner-role creation/privilege contract. PostgreSQL assigns ownership to the role that creates the function. The disposable CI migration runs as `postgres`, so its owner is expected to be that migration role unless changed. This is not proof of the owner on any linked production project.

A fixed `search_path` and narrow function body reduce risk, but they do not replace a least-privileged SECURITY DEFINER owner.

Before W-02 can be accepted:
- Define a dedicated non-login owner/execution role with only the privileges required for the reservation operation.
- Decide how that role interacts with RLS (do not silently grant broad `BYPASSRLS`).
- Grant only the table/column privileges needed to lock/read orders, assign the initial provider binding, read active sessions, and insert checkout sessions.
- Transfer function ownership explicitly and verify it from `pg_proc`/role catalogs.
- Verify that the owner is not `postgres`, `service_role`, `anon`, or `authenticated`, and has no superuser or broad bypass privileges.
- Preserve function execution for `service_role` only.

Do not guess at a role/RLS design in a patch. It must be designed and tested as a separate security change.

### W02-04 — Current tests do not verify effective routine security

**Severity: High / acceptance coverage gap.**

The existing eight multi-connection scenarios connect using the PostgreSQL test superuser and invoke the function directly. They validate concurrency and business behavior, but they do not prove:
- effective function owner and role attributes;
- fixed `proconfig` search path at runtime;
- `service_role` can execute while `anon` and `authenticated` cannot;
- the routine cannot be called by `PUBLIC`;
- actual behavior when invoked under `SET ROLE service_role`.

Add catalog assertions and role-switched positive/negative invocation tests after the dedicated owner model is settled. A function source-code inspection alone is insufficient.

### W02-05 — The session trigger is a guard, not an authorized writer boundary

**Severity: Medium / boundary reserved for W-03.**

The session trigger enforces immutable session identity and a state-transition matrix. However, `service_role` currently has direct table write privileges on `checkout_sessions` (except DELETE/TRUNCATE). This means backend code holding that credential can still attempt direct status/reference/URL-field updates, subject to trigger constraints. The trigger does not establish that a particular update came from the provider-binding or state-transition operation intended for it.

W-02 should remain limited to reservation. W-03 must define dedicated provider-session binding and transition routines, migrate real callers, test the routines, and only then include the relevant direct-write revocations in the broader SEC-06 sequence.

## 4. Trigger and index interaction review

| Component | Observed interaction | Assessment |
|---|---|---|
| `orders_identity_immutable_v2` | Allows initial provider identity assignment while old provider identity is null; blocks later provider-code/reference rewrites. | Compatible with first reservation binding, subject to explicit owner review. |
| `guard_order_checkout_identity_v1` | Makes provider account/environment immutable after assignment. | Compatible with first binding; conflicting retry is rejected. |
| `checkout_sessions_guard_v1` | Requires inserted session to start as `creating` and match the order's provider/account/environment binding. | Good cross-row consistency guard. |
| `checkout_sessions_one_active_per_order_v1` | Allows at most one session in `creating/ready/pending/unknown`. | Defense in depth. |
| Order `FOR UPDATE` lock | Serializes same-order reservations and attempt-number allocation. | Sound concurrency basis; preserve it. |
| `checkout_session_completed_consistency_v1` | Requires paid/refunded order and successful/refunded transaction before `completed` can commit. | Useful deferred consistency check; not an authorization boundary. |

## 5. W-02 acceptance checklist

W-02 remains open until all are true:

- [ ] Expired orders cannot receive a new checkout attempt.
- [ ] Existing active-attempt retry/recovery behavior is preserved and explicitly tested.
- [ ] Provider account/environment inputs are validated and originate from server-controlled configuration.
- [ ] A dedicated least-privileged SECURITY DEFINER owner is designed and assigned.
- [ ] Effective owner attributes, fixed search path, function ACLs and RLS behavior are verified from PostgreSQL catalogs.
- [ ] `service_role` invocation succeeds; `anon`, `authenticated` and `PUBLIC` invocation fail.
- [ ] Multi-connection tests still prove one attempt under concurrency and stable provider idempotency-key reuse.
- [ ] No test depends on a live Supabase project, provider account, or real payment.

## 6. Scope boundary

This audit does not implement W-03 provider-session binding, W-04 provider event verification, W-05 capture finalization, W-06 order lifecycle transitions, or SEC-06 direct-write revocation. It does not authorize a production migration, provider integration, deployment, real payment, or merge.

**Disposition:** W-02 is partially implemented as a proposal primitive, but remains blocked by W02-01 through W02-04. The next implementation step is to design the dedicated function-owner/RLS model and the expiry-safe reservation algorithm together, then add disposable PostgreSQL tests before changing the proposal SQL.


## 7. Implementation checkpoint — 2027-01-01

A proposal-only patch has now been added to the checkout SQL and its independent-connection acceptance script.

### Implemented in the proposal copy

- Captures one database decision timestamp after locking the order.
- Reuses an already-existing active attempt (`creating/ready/pending/unknown`) before evaluating expiry, preserving idempotent recovery for unresolved provider outcomes.
- Rejects allocation of a new attempt when `orders.expires_at <= decision_time`, using stable SQLSTATE `P1005`.
- Does not mutate the order lifecycle status; that remains W-06 responsibility.
- Explicitly rejects null, blank/whitespace-only, or overlong provider account keys, and environments other than `sandbox` or `production`.
- Adds CKS-09 through CKS-11 for expired `created/pending` orders, reuse of an existing unresolved attempt after expiry, and invalid provider configuration values.

### Validation status

The first three CI attempts exposed editing defects in the proposal SQL (a malformed provider-code validation line and then a missing function terminator). Those runs failed while applying the proposal migration, before the checkout acceptance tests ran. Both defects have been corrected in commit `52aed1d5b9eeaf8ed09590dafbdd1810e28641c7`.

**The corrected commit has not yet produced a completed CI run.** Do not treat the expiry/configuration changes as validated until the disposable PostgreSQL workflow completes successfully on the corrected commit.

### Additional authorization contract gate

The reservation routine currently accepts an order ID and provider binding, but not a verified user ID or expected request-fingerprint pair. A future checkout caller must not treat possession of an order UUID as proof of ownership. Before W-02 acceptance, define a server caller contract that:
- verifies the caller's Supabase Auth identity;
- checks that the order belongs to that verified user;
- checks the persisted request-fingerprint version/digest against the authenticated request context;
- resolves provider code/account/environment exclusively from server-side configuration;
- invokes the reservation routine only after these checks.

Prefer passing the verified user ID and expected fingerprint pair into a narrow database routine and comparing them to the locked order row, while retaining the server-only service-role boundary. No checkout Edge Function currently implements this caller contract.

W-02 remains open. The dedicated SECURITY DEFINER owner/RLS model and role-switched privilege tests are still outstanding.


## 8. Corrected validation result — 2027-01-01

The corrected proposal and test suite passed on disposable PostgreSQL 17.

- Workflow run: [#98](https://github.com/masperonova-del/NOVA-PING-/actions/runs/53061976544)
- Exact validated commit: `7998cfb8915d4328fd37b99a309f5d98b6d3069d`
- Conclusion: **success**
- Checkout proposal migration applied successfully.
- Existing checkout SQL regression suite passed.
- Expanded independent-connection suite passed all eleven scenarios, including CKS-09, CKS-10 and CKS-11.
- W-01, payment-proof, event-processing, reconciliation and atomic-finalizer suites also passed.
- Deno type-check and all cleanup steps passed.

CKS-10's recovery fixture was corrected to create a session in the required initial `creating` state and then transition it to `unknown`; the test does not bypass the session state guard.

This establishes proposal behavior on disposable PostgreSQL only. It does not validate a live Supabase project, provider account, Edge Function caller, or production privileges.

### Updated disposition

The expiry and provider-configuration changes are now CI-validated. W-02 remains **partially complete**, not accepted, because the dedicated least-privileged SECURITY DEFINER owner/RLS model, role-switched ACL tests, and verified-user/order-fingerprint caller contract remain open. SEC-06 remains open. No production migration, deployment, payment operation, or merge occurred.
