# NOVA PAY — Core Billing Least-Privilege Design v1

**Status:** Design proposal only — no grants or production schema changed  
**Scope:** `billing.orders`, `billing.transactions`, `billing.subscriptions`, `billing.checkout_sessions`  
**Branch:** `docs/nova-pay-server-contract-v1`  
**Related review:** [NOVA_PAY_SECURITY_REVIEW_V1.md](../NOVA_PAY_SECURITY_REVIEW_V1.md)

## 1. Executive decision

The current database grants the Supabase `service_role` direct table privileges that are broader than the intended payment protocol. The role can directly insert and update rows in the four scoped tables. RLS does not constrain a role with `BYPASSRLS`, so RLS policies are not a compensating control for this privileged path.

This is a **trusted-backend least-privilege risk**, not evidence that `anon` or `authenticated` clients can currently write these records. The client roles have no table privileges in the reviewed migrations. The risk is that any backend component holding the service-role credential can bypass the narrower routines and perform writes that should be mediated by validated state transitions.

**Decision:** do not revoke the existing writes yet. First introduce and test the complete set of approved writer routines, migrate each real backend caller to those routines, then revoke direct `INSERT` and `UPDATE` on the four tables from `service_role`. Keep only the minimum read access needed by the backend. The finalizer remains the only routine that can turn a verified capture into a paid order and paid entitlement.

No migration, live database change, provider call, payment, or deployment is part of this document.

## 2. Current privilege baseline

The reviewed core migration grants `ALL` on every table in schema `billing` to `service_role`. The hardening migration revokes `DELETE` and `TRUNCATE` on several financial tables, but leaves direct `INSERT` and `UPDATE` in place. The checkout-session proposal grants `ALL` and then revokes only `DELETE` and `TRUNCATE`.

| Table | Current service-role write access | Main consequence |
|---|---|---|
| `orders` | `INSERT`, `UPDATE` | Backend can create orders or alter lifecycle status directly, including attempting to mark an order paid. |
| `transactions` | `INSERT`, `UPDATE` | Backend can create or alter capture records outside the approved verification/finalization path. |
| `subscriptions` | `INSERT`, `UPDATE` | Backend can create or alter entitlements without a successful atomic finalization. |
| `checkout_sessions` | `INSERT`, `UPDATE` | Backend can create or change checkout attempts outside the reservation/state-transition routines. |

The current triggers and constraints are valuable defense in depth: they protect selected immutable identities, reject some inconsistent initial states, and enforce selected cross-table invariants. They do **not** prove provider authenticity and do not establish that every write was performed by the correct business operation. In particular, a sufficiently privileged caller can still construct a set of mutually consistent rows through direct writes.

The existing approved entry points identified in the reviewed proposals are:
- `billing.reserve_checkout_session_attempt_v1(uuid,text,text,text)`: creates/reuses a durable checkout attempt; it does not contact a provider or mark an order paid.
- `billing.finalize_verified_capture_v1(uuid,uuid,uuid,uuid,uuid,uuid)`: atomically finalizes a verified capture, marks the order paid, inserts the entitlement and finalization ledger row, and completes the checkout session.

The reviewed Edge Functions are read-only billing endpoints. No implemented order-creation, provider-session binding, provider-ingress, capture-verifier, refund-writer, or subscription-lifecycle writer was found in the reviewed functions tree. That absence is why an immediate blanket revoke would be premature.

## 3. Target permission model

### 3.1 Direct table privileges

After all required routines and callers are implemented and verified:

| Table | `anon` / `authenticated` | `service_role` direct access | Approved write path |
|---|---|---|---|
| `orders` | No direct writes | No `INSERT`; no `UPDATE`; `SELECT` only if an audited backend read requires it | Order-creation routine; narrow non-payment lifecycle routine; verified-capture finalizer for `paid` |
| `transactions` | No direct writes | No `INSERT`; no `UPDATE`; `SELECT` only if required | Trusted provider-verification/capture-ingestion routine; finalizer consumes verified evidence |
| `subscriptions` | No direct writes | No `INSERT`; no direct period/owner/plan `UPDATE`; `SELECT` only if required | Finalizer creates paid entitlement; a separate constrained lifecycle routine may handle cancellation/revocation/expiry |
| `checkout_sessions` | No direct writes | No direct `INSERT` or `UPDATE`; `SELECT` only if required | Existing reservation routine creates attempts; dedicated binding/transition routines handle provider session reference and allowed state changes |

Do not grant table-level `ALL` to `service_role` and then rely on application discipline. Prefer explicit grants and revokes, reviewed per table and operation. Recheck effective privileges (including inherited grants and default privileges) after implementation.

### 3.2 Routine access

- Keep privileged routines in the non-exposed `billing` schema.
- Revoke function execution from `PUBLIC`, `anon`, and `authenticated` explicitly; grant only to the intended server role.
- Use `SECURITY DEFINER` only where required to perform the narrowly scoped write. Each such function must have a fixed safe `search_path`, schema-qualified object references, strict argument validation, and explicit authorization assumptions.
- Ensure the function owner is a controlled database role with only the privileges needed for that routine; do not make a general-purpose application role the function owner.
- Never accept client-supplied price, user ownership, provider account, environment, verification result, or entitlement duration as authoritative. Derive or validate these values from trusted database records and verifier-owned evidence.
- Keep read APIs separate from write APIs. A read function must not mutate state as a side effect.

## 4. Required writer contracts before revocation

These are contracts to implement and test, not claims that the routines already exist.

### W-01 — Create order

A dedicated routine must:
1. Derive the user identity from a verified server-side authentication context, or accept it only from a trusted server caller with an explicit ownership check.
2. Resolve the active plan and market price from database-controlled catalogue rows.
3. Snapshot plan, duration, currency, amount and market into the new order.
4. Enforce the existing idempotency key and request-fingerprint rules.
5. Create only an initial non-terminal order state; never create a paid order.
6. Return the existing order on an exact idempotent retry and reject reuse of the key with a different request fingerprint.

The caller must not be able to submit an arbitrary amount or mark the order paid.

### W-02 — Reserve checkout attempt

Continue to use `reserve_checkout_session_attempt_v1` for durable attempt reservation. Before relying on it as the sole writer, verify its effective grants, function owner, fixed search path, and all trigger interactions. Provider network I/O must remain outside the database transaction.

### W-03 — Bind provider checkout session

A dedicated routine must bind the provider's returned session reference to the exact reserved attempt and enforce:
- matching order, provider code, merchant account and environment;
- immutable provider session identity once set;
- permitted state transitions only;
- no ability to mark an order paid or create an entitlement;
- idempotent retry for the same binding and rejection of conflicting bindings.

### W-04 — Record provider event and verified capture evidence

Separate the untrusted provider-ingress boundary from the trusted verifier boundary:
- Ingress stores the event and immutable raw-body digest with a server-derived provider/account/environment binding.
- The verifier authenticates the provider message and writes a durable verification receipt.
- A narrow capture-evidence routine records normalized capture facts only after verifier success and binds them to the exact order, checkout attempt, event and transaction.
- No generic routine may let callers set `verified_at`, successful transaction status, or a successful capture outcome from untrusted request fields.

The existing finalizer must independently re-check the exact evidence IDs and their cross-record correlations.

### W-05 — Finalize verified capture

Keep `finalize_verified_capture_v1` as the sole approved route from verified capture to:
- `orders.status = 'paid'` and `paid_at`;
- insertion of the paid subscription entitlement;
- insertion of the immutable payment-finalization ledger row;
- completion of the matching checkout session.

Do not expose a generic update routine that can set `orders.status = 'paid'` or insert a subscription. Preserve its exact-retry and conflicting-evidence behavior.

### W-06 — Non-payment order lifecycle

If operational requirements need failure, cancellation or expiry transitions, implement a separate routine with a strict transition matrix. It must not accept `paid` as a target state, must not alter immutable order pricing/ownership fields, and must not overwrite a paid/refunded order. Expiry should be based on database time and the persisted expiry timestamp.

### W-07 — Subscription lifecycle

The finalizer is the only insertion path for a paid entitlement. If cancellation, revocation or expiry updates are required, provide a separate narrow routine that:
- identifies the subscription by its immutable identity;
- permits only explicitly documented status transitions;
- cannot change owner, plan, source order, start or end timestamps;
- cannot create, extend or replace an entitlement;
- records an audit event where the product contract requires one.

Do not treat client-side cancellation as proof of a provider refund.

### W-08 — Refund lifecycle

Refund creation and provider refund outcomes need a separately designed, idempotent writer contract. It must bind to the original verified transaction, enforce amount/currency limits and provider/account/environment identity, and keep refund state transitions separate from capture finalization. Do not grant generic direct writes to `refunds`, `transactions` or `orders` merely to make a refund worker function.

## 5. Required negative and positive tests

Tests must run only against disposable PostgreSQL/Supabase test infrastructure. Do not use production credentials or live payment-provider accounts.

A dedicated acceptance script has been added at [test_core_billing_least_privilege_v1.py](./test_core_billing_least_privilege_v1.py). It checks the target direct-write privilege matrix, attempts real `service_role` INSERT/UPDATE statements under `SET LOCAL ROLE`, and verifies that checkout reservation and verified-capture finalization remain service-role-only. It is intentionally not wired into the current CI runner and must not be enabled until the future grants migration is present; on the current schema, its direct-write assertions are expected to fail.

### Direct-write denial tests

After the new grants are installed, prove that `service_role` cannot directly:
1. Insert an order with a caller-chosen amount or arbitrary user owner.
2. Update an order from `pending` to `paid`, or set `paid_at`.
3. Insert a `succeeded` transaction or directly set a pending transaction to succeeded.
4. Insert a subscription or extend/change an existing subscription period.
5. Insert a checkout session outside the reservation routine.
6. Change a checkout provider reference or status outside the approved binding/transition routines.
7. Delete or truncate any financial/audit table.

Also assert that `anon` and `authenticated` cannot write these tables directly.

### Approved-path positive tests

Prove that:
- W-01 creates a correctly priced order and handles exact idempotent retries.
- W-02 still reserves/reuses one checkout attempt under concurrency.
- W-03 binds only the matching provider session and rejects cross-account/environment binding.
- W-04 rejects invalid signatures, digest mismatch, wrong event/session/order linkage and forged success claims.
- W-05 passes the existing FIN-01–FIN-16 finalizer suite, including retry, race, rollback, evidence mismatch, refund blocker, orphan entitlement and ledger-write restrictions.
- W-06 and W-07 permit only documented lifecycle transitions.
- Worker lease fencing and event acknowledgement remain separate from the payment finalization transaction.

Test both SQL privileges and behavioral outcomes. A function-level success test alone is not sufficient if direct table writes remain possible.

## 6. Safe implementation sequence

1. **Inventory callers:** identify every backend process, Edge Function, worker and scheduled job that currently reads or writes each scoped table. Record exact operations and required columns.
2. **Define contracts:** approve W-01 through W-08, including state-transition matrices, identity derivation and audit requirements.
3. **Implement routines:** add narrowly scoped functions and migrate callers. Do not change Android routing or client networking code in this workstream.
4. **Add tests first/alongside:** direct-write denial tests and approved-path positive tests must cover every required operation.
5. **Verify function security:** inspect ownership, `SECURITY DEFINER`, fixed search path, grants, exposed-schema configuration and effective privileges.
6. **Revoke direct writes:** only after all callers have migrated and tests pass, revoke `INSERT`/`UPDATE` from `service_role` on the four tables; grant only the minimum required `SELECT`.
7. **Run the full disposable database suite and CI:** inspect exact tested commit SHA and job results. Documentation-only CI does not count as SQL permission verification.
8. **Separate deployment approval:** production migration, provider integration, secret configuration and rollout require their own explicit review and approval. Nothing in this proposal authorizes them.

## 7. Acceptance criteria

SEC-06 can be closed only when all of the following are true:
- no unapproved backend caller needs direct `INSERT` or `UPDATE` on the four tables;
- direct-write denial tests pass for `service_role`, `anon` and `authenticated`;
- every approved writer contract has positive, negative, concurrency and idempotency tests as applicable;
- the finalizer remains the only paid-order/entitlement path;
- effective privileges and function execution grants are verified from PostgreSQL catalogs;
- the full test suite passes on the exact commit under review.

**Current disposition:** SEC-06 remains open. This document is a design proposal, not a security fix. Existing broad service-role write privileges remain until the migration sequence above is completed and verified.

## 8. W-01 — Detailed create-order contract (design checkpoint)

This section narrows W-01 into an implementable contract. It is still design-only: no SQL function, grant change, migration, Edge Function or caller migration is introduced by this section.

### 8.1 Proposed routine boundary

Proposed routine name: `billing.create_order_v1`.

The routine is a privileged database entry point, callable only by the trusted server role. It is not a public client API. The corresponding Edge Function must authenticate the caller's access token with Supabase Auth (server-side `getUser(token)` or an equivalent verified-JWT path) before invoking the routine. The function receives the resulting verified user UUID; it must never accept a user UUID supplied directly by an untrusted client.

Important trust boundary: when the database call is authenticated as `service_role`, PostgreSQL cannot independently infer which end user was authenticated by the preceding Edge Function. Therefore `p_user_id` is trusted only because the server function has verified the caller and is the sole application caller. The service-role secret must remain server-only. This assumption must be recorded in the caller inventory and tested at the Edge Function boundary before direct table writes are revoked.

Proposed inputs:
- `p_user_id uuid`: verified identity from the server-side Auth check.
- `p_plan_code text`: public catalogue identifier, not a price or duration.
- `p_market_code char(2)`: normalized market selected/derived by the server's documented market policy.
- `p_idempotency_key text`: opaque client request key, validated against the existing 16–128 character constraint.
- `p_request_fingerprint_version smallint` and `p_request_fingerprint text`: canonical request identity generated by a versioned server implementation. The exact canonicalization contract must be frozen before coding.

The routine must not accept amount, currency, duration, provider identity, payment status, paid timestamp, subscription period, or a caller-supplied plan UUID as authoritative inputs.

### 8.2 Transaction algorithm

1. Reject null/invalid arguments; validate the idempotency key, market format, fingerprint version and 64-character lowercase SHA-256 digest format.
2. Resolve `billing.plans` by `p_plan_code`; require `active = true`.
3. Resolve exactly one `billing.plan_prices` row for that plan and market where `active = true`, `valid_from <= clock_timestamp()`, and `valid_until is null or valid_until > clock_timestamp()`. Require one unambiguous eligible price. Never fall back to a client amount or a stale price.
4. Snapshot plan UUID, plan code, duration, market, currency and amount from those database rows.
5. Attempt to insert a `created` order with the verified user UUID, immutable snapshot, idempotency key, durable fingerprint pair and a database-generated expiry. Do not allow the caller to choose `created_at`, `expires_at`, status or `paid_at`.
6. Resolve the unique-key race on `(user_id, idempotency_key)` by reading the winning row after the insert conflict. Return it only if fingerprint version and digest match and its immutable request identity (plan code and market) matches the retry. Otherwise raise an idempotency conflict; do not create a second order.
7. If a matching retry refers to an already expired or terminal order, return its persisted state as an idempotent replay (or return a stable domain error, to be selected explicitly); never silently create a replacement under the same key.
8. Return only the order identifier and the minimum checkout-start metadata required by the authenticated server caller. Do not return provider secrets or create a provider session here.

The routine must use a fixed `search_path`, schema-qualified references, explicit `EXECUTE` revokes from `PUBLIC`, `anon` and `authenticated`, and a grant only to the trusted server role. It must not expose a generic insert/update surface.

### 8.3 Fingerprint canonicalization gate

The fingerprint must be computed from a versioned canonical representation of the semantic request, not from raw JSON bytes. At minimum, version 1 must bind:
- plan code;
- normalized market code;
- any product/offer selector that can change the commercial meaning of the order.

It must exclude volatile transport metadata such as request timestamps, trace IDs and retry counters. The idempotency key remains a separate uniqueness key and is not a substitute for the fingerprint.

Before implementation, choose and document whether the server computes the digest and sends it to SQL, or SQL computes it from normalized scalar inputs. Do not accept a caller-provided digest as proof that the caller is authenticated. The digest only detects semantic key reuse; it is not an authorization credential.

### 8.4 W-01 required tests

Disposable PostgreSQL and Edge Function tests must cover:
- active plan + eligible market price creates one `created` order with exact database-derived snapshots;
- inactive plan, missing price, inactive price, not-yet-valid price and expired price all fail closed;
- arbitrary client amount/currency/duration/provider/status fields cannot influence the order because they are not accepted inputs;
- exact same-key/same-fingerprint retry returns the original order ID without a duplicate;
- same user + same key + different fingerprint is rejected;
- same user + same key + different plan or market is rejected;
- different users may use the same opaque key without colliding;
- concurrent same-key requests create exactly one order and return the same ID;
- malformed fingerprint version/digest and invalid idempotency key are rejected;
- unauthenticated Edge Function calls fail before the database routine is invoked;
- an authenticated user cannot create an order for another user's UUID through the public API;
- only `service_role` can execute the routine; `anon` and `authenticated` cannot;
- the created order is never paid and no subscription, transaction, provider event or checkout session is created as a side effect.

### 8.5 Explicit blockers before SQL implementation

The repository evidence reviewed so far establishes the base order and plan-price columns and the optional fingerprint columns in the checkout proposal. It does not yet establish:
- the canonical fingerprint version-1 encoding and exact semantic fields;
- the approved market-selection source/policy (client choice, account profile, or server geolocation must not be guessed);
- the intended retry response policy for an existing expired/terminal order;
- the complete future Edge Function caller contract and how it passes the verified Auth identity to the service-role routine;
- whether the plan-price validity model has additional triggers/constraints in the prerequisite integrity proposal that affect selection.

Until those points and the relevant prerequisite migrations are inspected and settled, implementing executable SQL would require guessing security- or billing-critical semantics. The next safe action is to close these contract gaps, then add the proposal SQL and disposable tests. No production migration or grant revocation is authorized by this design checkpoint.

## 9. W-01 — Source-schema inspection checkpoint (2027-01-01)

The following observations were verified against the checked-in core and checkout-session proposal SQL. They are schema facts, not production-state claims.

### 9.1 Verified schema facts

- `billing.plans` contains `code`, `duration_days` and `active`; seeded weekly/monthly/annual plans are inactive by default.
- `billing.plan_prices` contains `plan_id`, `market_code`, `currency`, `amount_minor`, `active`, `valid_from` and `valid_until`.
- The partial unique index is `(plan_id, market_code, currency) WHERE active`. It does **not** guarantee one currency per plan/market, and it does not itself guarantee that an active row is currently within its validity window.
- `billing.orders` already has a unique constraint on `(user_id, idempotency_key)`, a 16–128 character key check, immutable price/plan/owner snapshots under hardening v2, initial status default `created`, and a default expiry of 30 minutes after creation.
- The checkout-session proposal adds nullable `request_fingerprint_version` and `request_fingerprint` fields with a paired-nullability and lowercase 64-hex digest check. Its comment requires new checkout orders to populate both.
- The core schema has no billing-market or preferred-currency field on `auth.users` or the listed Billing tables. No source inspected so far establishes a trusted market/currency resolver.
- The current catalogue schema has no offer/product selector beyond the plan code. If such a selector is introduced later, it must become part of the fingerprint before the feature is enabled.

### 9.2 W-01 decisions now grounded by the schema

**Fingerprint v1:** bind the canonical semantic request to normalized `plan_code` and `market_code`. No offer selector is currently represented in the inspected schema. The trusted server computes the SHA-256 digest from a documented versioned canonical encoding; SQL validates the version/digest shape and compares the persisted pair on retry. The digest is not an authentication mechanism.

**Expired/terminal exact retry:** return the original order identity and persisted status as an idempotent replay, without creating a replacement and without allowing checkout reservation to proceed for a terminal order. A new purchase attempt after expiry must use a new idempotency key. This preserves the unique-key contract and avoids silently changing the meaning of a prior request.

**Price resolution:** plan + market alone is insufficient to select a unique price because multiple currencies may be active for the same plan/market. W-01 must resolve a trusted currency together with the market, then require exactly one active price row whose validity interval contains the database decision timestamp. The implementation must fail closed on zero or multiple eligible rows. Do not choose the cheapest, newest or first row.

**Catalogue validity:** use one captured database timestamp for the plan-price validity predicate and order expiry calculation. The function must verify the plan is active and the price is active, `valid_from <= decision_time`, and `valid_until is null or valid_until > decision_time`. Because the current partial index is not a temporal exclusion constraint, the function must explicitly reject ambiguity.

### 9.3 One unresolved product decision

The source schema does not define how the server should select the purchase market and currency. Do not infer this from IP geolocation, device locale, phone country code or a user-editable client field without an approved product rule. The implementation is blocked until the market/currency source is specified and validated server-side (for example, an account billing profile, an explicit user-selected billing country with server-side currency mapping, or a fixed initial Gabon-only market policy).

No SQL routine or migration has been created. SEC-06 remains open.


## 10. W-01 — Executable proposal and acceptance checkpoint (2027-01-01)

This section supersedes the unresolved implementation gates in sections 8.5 and 9.3 for the **proposal branch only**. It does not authorize commercial activation, production migration, payment processing, or privilege revocation.

### 10.1 Provisional launch-market rule

For the first technical proposal, W-01 is fixed to:
- market: `GA`;
- currency: `XAF`;
- plan selector: the existing `billing.plans.code`;
- no client-supplied market, currency, amount, duration, provider, or plan UUID.

This is a provisional Gabon-only product assumption, not evidence of approved commercial pricing or an enabled launch. It is deliberately encoded as a fixed database rule rather than trusting an editable client field. Adding another market/currency requires a separately reviewed API and fingerprint version.

### 10.2 Canonical fingerprint v1

The trusted server computes SHA-256 over these exact UTF-8 bytes, including the final line feed:

```text
nova-pay-order:v1
plan_code=<lowercase plan code>
market_code=GA
currency=XAF
```

The actual byte sequence uses LF (`\n`) between lines and after the final line. No JSON serialization, whitespace normalization, transport timestamp, trace ID, or retry counter is included. The idempotency key is a separate uniqueness key and is not included in the digest.

The digest detects semantic key reuse; it is not proof of identity or authorization. The Edge Function must authenticate the bearer token with Supabase Auth and derive the user UUID from the verified Auth result. It must ignore any user UUID, price, currency, amount, or duration supplied in the request body.

### 10.3 SQL routine proposal

Added:
- [20270101_create_order_v1.sql](./20270101_create_order_v1.sql), including the service-role-only public RPC bridge.

Routine:
`billing.create_order_v1(uuid,text,text,smallint,text)`

Inputs:
- verified server-derived user UUID;
- plan code;
- opaque idempotency key;
- fingerprint version (currently 1);
- canonical SHA-256 digest.

The routine:
1. validates all inputs and accepts only fingerprint version 1;
2. serializes same-user/same-key requests with a transaction-scoped advisory lock;
3. checks an existing order before consulting the current catalogue, so exact retries replay the persisted snapshot even if a plan or price was later deactivated;
4. rejects reuse of the same key with a different fingerprint, plan, market, or currency;
5. captures one database decision timestamp;
6. requires an active plan and exactly one eligible active GA/XAF price valid at that timestamp, locking the selected catalogue rows against mutation until commit;
7. inserts only a `created` order with database-derived plan, duration, price, currency, creation time and 30-minute expiry;
8. returns the order ID, persisted status, price snapshot, expiry and a replay indicator;
9. creates no checkout session, transaction, provider event, payment, subscription or entitlement.

Stable SQLSTATEs in this proposal:
- `22023`: invalid input;
- `P1002`: active plan or eligible GA/XAF price absent;
- `P1003`: ambiguous eligible GA/XAF price;
- `P1004`: idempotency key reused for a different semantic request.

The function is `SECURITY DEFINER`, pins `search_path`, schema-qualifies its table references, revokes execution from `PUBLIC`, `anon` and `authenticated`, and grants execution only to `service_role`. It does not revoke direct `service_role` table writes: SEC-06 remains open until all W-01–W-08 writers and callers have been migrated and verified.

### 10.4 Edge Function trust boundary — still required

An authenticated candidate Edge Function has now been added at `supabase/functions/billing-create-order/index.ts`. It uses the repository's pinned `@supabase/server@1.10.0` wrapper with `auth: "user"`, re-resolves the caller through `ctx.supabase.auth.getUser()`, accepts only `plan_code` plus an `Idempotency-Key` header, computes the canonical fingerprint server-side, and calls the restricted public RPC bridge through `ctx.supabaseAdmin`. It is source code only: it has not been deployed or called against a live project, and its TypeScript/runtime integration still requires validation.

Before enabling any client call, implement and test a server endpoint with this contract:
- accept POST only;
- require a bearer access token;
- verify that token with Supabase Auth server-side (for example, `auth.getUser(token)` using the server's supported SDK/API);
- derive `user_id` only from the verified Auth response;
- validate plan code and idempotency key;
- compute the exact canonical fingerprint above on the server;
- invoke `billing.create_order_v1` with a server-only service credential;
- return the persisted order metadata, never a client-controlled price;
- only proceed to checkout reservation when the returned order state and expiry permit it; terminal/expired retries must not reserve a new checkout attempt;
- never expose the service-role credential to Android or any other public client.

PostgreSQL cannot independently prove that a supplied `p_user_id` belongs to the end-user whose token was checked in a separate Edge Function. This remains a trusted-server boundary and must be covered by integration tests. A service-role credential compromise can bypass this application-level identity mapping; this function is not a substitute for protecting that credential.

### 10.5 Acceptance suite

Added:
- [test_create_order_v1.py](./test_create_order_v1.py)

The disposable-PostgreSQL suite covers:
- database-owned GA/XAF price and plan snapshots;
- exact retry after catalogue deactivation;
- same-key/different-fingerprint and same-key/different-plan conflicts;
- inactive plan and missing eligible price fail-closed behavior;
- future-dated price rejection;
- expired exact retry returns the original order without replacement;
- same idempotency key across distinct users;
- concurrent same-key requests produce one order;
- malformed fingerprint rejection;
- service-role-only function execution.

The suite is wired into `.github/workflows/nova-pay-checkout-proposal-validation.yml`: CI applies this proposal after the checkout-session proposal and runs the Python acceptance suite against disposable PostgreSQL 17. **Run #83 completed successfully** on commit `40ea67fd223f8b161e6df73fd80cefb9d37f49ea`; the W-01 step reported all 14 acceptance tests passing, including the public RPC bridge privilege and call-path test. The full job also completed the existing checkout, payment-proof, event-processing, financial-reconciliation, finalizer, concurrency/recovery and negative-evidence steps successfully. This is disposable-PostgreSQL validation only, not a live Supabase or production-readiness check. The Edge Function source was included in that commit but is not compiled or runtime-tested by this PostgreSQL workflow.

### 10.6 Remaining release gates

W-01 is now specified at the SQL-contract level, but is **not production-ready** until:
- prerequisite schema proposals are consolidated into reviewed migrations;
- the disposable PostgreSQL suite is executed and passes on the exact reviewed commit;
- Edge Function authentication, ownership mapping, server-side fingerprint generation and response behavior are implemented and integration-tested;
- the caller inventory confirms the new routine is the only approved order-creation path;
- the function owner, effective privileges, default privileges and SECURITY DEFINER boundary are inspected in PostgreSQL;
- the product owner confirms that Gabon-only GA/XAF is commercially correct;
- the future privilege-revocation plan is completed without breaking any remaining writer.

**Disposition:** W-01 SQL and its disposable acceptance suite are now present as proposal artifacts on this branch. They have not been applied to Supabase, tested against PostgreSQL, wired into an Edge Function, deployed, or activated. SEC-06 remains open.


### 10.7 Edge Function source candidate

Added [supabase/functions/billing-create-order/index.ts](../../../supabase/functions/billing-create-order/index.ts).

The endpoint:
- is wrapped with `withSupabase({ auth: "user" })`; platform JWT verification remains enabled by default;
- verifies the user again with `ctx.supabase.auth.getUser()` and uses only the returned user ID;
- accepts only a JSON object containing `plan_code` and an `Idempotency-Key` header;
- rejects unknown request fields, malformed identifiers, unsupported content types and oversized bodies;
- computes the exact version-1 fingerprint server-side;
- invokes `public.billing_create_order_v1` only through `ctx.supabaseAdmin`;
- maps stable SQLSTATEs to non-sensitive HTTP errors;
- never creates a checkout session or reports a payment as successful.

The public RPC bridge exists because the Billing schema is intentionally non-public. The bridge is in the exposed `public` schema but executable only by `service_role`; it is SECURITY INVOKER and delegates to the inner SECURITY DEFINER routine. This preserves the private Billing schema boundary without granting API-client roles access.

The candidate Edge Function is source-only and has not been deployed or integration-tested against a live project. Its TypeScript check passed in GitHub Actions run #87 using Deno 2.9.10; the full disposable PostgreSQL validation job, including all 14 W-01 tests and the existing checkout/finalizer suites, also completed successfully. The HTTP body-size and Content-Length validation is therefore type-checked, but request/response behavior has not been exercised against a running Supabase Edge Runtime. No live project or secret was accessed.
