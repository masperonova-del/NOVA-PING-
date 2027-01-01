# NOVA PAY — SebPay Checkout v2 Provider Contract Review v1

**Status:** Documentation review; producer implementation blocked pending provider clarification  
**Date:** 2027-01-01  
**Branch:** `integration/novaping-sebpay-checkout-v1`  
**Scope:** Hosted Checkout v2 sandbox contract only. No live credentials, provider calls, migrations, or deployment.

## 1. Executive decision

The public SebPay documentation now confirms the hosted-checkout request/response shape and the sandbox environment, but the raw REST checkout page and the general sandbox/authentication pages do not publish one unambiguous REST origin for Checkout v2.

**Decision: do not implement or enable the Checkout v2 network producer until SebPay confirms the exact raw REST sandbox origin and response envelope for POST and GET.** Do not infer that a documented generic sandbox origin necessarily applies to the Checkout v2 raw REST route when the Checkout page prints a different host.

This is a provider-contract gate, not a code or CI failure.

## 2. Facts confirmed by the public documentation

### 2.1 Environment and credentials

The concepts page describes a separate sandbox server at:

- `https://api.sandbox.sebpay.africa/api/v1`

It describes sandbox keys as `pk_test_` / `sk_test_`, with no real funds and no shared accounts, keys, balances, or transactions with live.

The authentication page states that:
- `X-Public-Key` identifies the account.
- `X-Secret-Key` is confidential and must remain server-side.
- Checkout sessions require both keys and are server-only.
- Sending keys to the wrong environment returns `401 WRONG_ENVIRONMENT`, with `errors.api_url` indicating the correct URL.

### 2.2 Checkout v2 REST route shown by the Checkout page

The raw HTTP section of the Checkout page prints:

- `POST https://newapi.sebpay.bj/api/v1/checkout/sessions`
- `GET https://newapi.sebpay.bj/api/v1/checkout/sessions/{id_or_reference}`

This differs from the general sandbox origin above. The Checkout page also explains that the official SDK chooses the server from the key prefix, but its raw HTTP example does not demonstrate the sandbox host selection.

### 2.3 Documented create-session fields

The Checkout page documents these required request fields:
- `amount` (positive numeric value)
- `currency`
- `redirect_url`

Optional fields include:
- `external_reference`
- `callback_url`
- `cancel_url`
- `description`
- `customer_name`
- `customer_email`
- `customer_phone`
- `metadata`

The documented response includes:
- `id`
- `status` (`open`, `completed`, or `expired`)
- `checkout_url`
- `amount`
- `currency`
- `external_reference`
- `metadata`
- `description`
- `cancel_url`
- `expires_at`
- optional `idempotent_replay`

The page documents HTTP 201 for a created session and HTTP 200 for an idempotent replay.

### 2.4 Read/verification semantics

The Checkout page documents `GET /checkout/sessions/{id_or_reference}`, including:
- `transaction_id`
- `transaction_status` (`pending`, `approved`, or `rejected`)
- `external_reference`
- `amount` and `currency`
- `checkout_url` and `expires_at`
- aggregate `refund` state

Only `transaction_status = approved` is documented as payment confirmation. A return redirect is navigation only and must never grant entitlement.

The general concepts page documents idempotency through `external_reference`: same reference and same parameters replay the existing object; same reference with different parameters conflicts.

## 3. Existing NOVA PING implementation facts

The current branch contains:
- `supabase/functions/_shared/sebpay_sandbox_api.ts`, a read-only sandbox reconciliation helper.
- Its base URL is pinned to `https://api.sandbox.sebpay.africa/api/v1`.
- It currently expects a JSON envelope shaped as `{ success: true, data: ... }`.
- Its tests use synthetic responses in that envelope; they are not evidence of a real SebPay sandbox response.
- It has no Checkout v2 POST producer.
- The checkout-session SQL and create-order SQL remain proposal-only artifacts and have not been applied to the connected Supabase project.

The Checkout page describes its POST/GET response fields as a response body but does not, in the visible raw REST specification, settle whether the live wire format is a direct object or the `success/data` envelope assumed by the existing read-only helper. This must be checked rather than silently normalized by guesswork.

## 4. Cross-layer idempotency decision required

NOVA PING currently has two distinct persisted identifiers:
- `orders.provider_reference`: stable merchant/order reference, generated once.
- `checkout_sessions.provider_idempotency_key`: per-attempt key generated when reserving a session attempt.

SebPay's public Checkout documentation describes `external_reference` as the provider-side idempotency identity. Before implementation, confirm and map the identities explicitly:
- Is `external_reference` the stable NOVA order reference for every retry of the same provider session?
- Does a retry with the same `external_reference` and identical payload return the same session after an ambiguous timeout?
- What exact fields are included in SebPay's parameter-equivalence check?
- Is a new provider session ever permitted for the same `external_reference`, and under what terminal/expiry conditions?

Do not send the random local attempt key as `external_reference` without reviewing the order/session correlation and refund reconciliation invariants.

## 5. Provider clarification required before producer implementation

1. Confirm the exact raw REST sandbox origin for both Checkout v2 POST and GET:
   - `https://api.sandbox.sebpay.africa/api/v1`, or
   - another exact origin, including whether `newapi.sebpay.bj` is sandbox-routed for `pk_test_` / `sk_test_`.
2. Confirm the exact response JSON envelope for POST and GET (direct object versus `success/data` wrapper).
3. Confirm whether POST accepts XAF for a Gabon merchant in the sandbox and whether `amount` is expressed as an integer XAF amount (zero fractional digits) or another unit.
4. Confirm the idempotency behavior and the exact parameter comparison rules for `external_reference`.
5. Confirm which `status` and `transaction_status` combinations can occur after creation, after a timeout, and after expiry.
6. Confirm the exact callback/webhook event contract for checkout-session status changes, including event ID, session ID, transaction ID, external reference, amount, currency, and signature headers.

## 6. Implementation gates

Until the provider answers:
- No Checkout v2 POST/GET network producer is implemented.
- No provider endpoint is called from CI.
- No sandbox or live credentials are configured or committed.
- No Supabase migrations are applied.
- No Edge Function is deployed.
- No order is marked paid and no entitlement is granted from a redirect or session creation response.

Once clarified, implement the producer in a separate reviewed change with:
1. test-key-only sandbox configuration;
2. an exact origin allowlist and HTTPS enforcement;
3. request payload derived exclusively from persisted order/session snapshots;
4. stable provider idempotency mapping;
5. strict response validation and bounded timeouts;
6. ambiguous outcomes retained as `unknown`, never treated as failure or success;
7. no raw provider body or credentials in logs;
8. synthetic unit tests followed by an explicitly authorized sandbox-only integration gate.

## 7. References

- SebPay Checkout v2: https://app.sebpay.africa/en/docs/checkout
- SebPay Authentication: https://app.sebpay.africa/en/docs/auth
- SebPay Key Concepts: https://app.sebpay.africa/en/docs/concepts
