# SebPay checkout integration — implementation gate

**Status:** audit and implementation plan only. No checkout endpoint or payment producer is implemented by this document. Last official-doc review: 2027-01-01.
**Target branch:** `feature/sebpay-refund-webhook-sandbox-v1`
**Scope:** sandbox-only design for NOVA PING Billing in Gabon (GA/XAF).

## 1. Audit finding

At commit `c5f6c9af3ae064d8d10c41d22948be2d79dfa382`, the repository contains:
- authenticated, read-only `billing-plans`, `billing-history`, and `billing-subscription` Edge Functions;
- private Billing tables and read RPCs;
- SebPay refund webhook verification, sandbox reconciliation, and refund processing.

It does **not** contain:
- a `billing-checkout` Edge Function;
- a server-side order-creation RPC;
- a payment/checkout producer;
- code that calls SebPay to create a collection or hosted-checkout session.

The documented `POST /functions/v1/billing-checkout` in `docs/NOVA-PAY-ARCHITECTURE.md` is a target API contract, not an implemented endpoint. Therefore no existing payment path can safely be patched to populate the SebPay lookup identity fields.

## 2. Required checkout flow

Hosted-checkout v2 request/response fields have now been revalidated against the current official docs (2027-01-01), but implementation remains blocked by an official sandbox-host contradiction described in §4. Do not call either host until SebPay confirms the correct v2 sandbox origin.

1. Require a valid Supabase user session. Derive `user_id` exclusively from the verified JWT; never accept it from request JSON.
2. Accept only a plan code and an idempotency key. Do not accept client-supplied price, currency, duration, market, provider account, or payment status.
3. Resolve the active server-side plan and current GA/XAF price. Snapshot plan code, duration, market, currency, and amount into a new order.
4. Generate a stable opaque external reference server-side. Persist the order and a pending transaction intent before or atomically with provider initiation, with a recoverable state if the provider call times out.
5. Select only the configured SebPay **test** provider account. Keep public/secret keys and webhook secret server-side. Reject live-key prefixes and never add credentials to Android.
6. Create the provider payment using the exact documented sandbox contract. Normalize the response without trusting it as proof of payment.
7. Persist `provider_code='sebpay'`, `provider_reference`, and the exact lookup identity:
   - collection: `provider_payment_kind='collection'`, `provider_checkout_session_id=NULL`;
   - hosted checkout: `provider_payment_kind='checkout'`, `provider_checkout_session_id=<provider-issued session id>`.
8. Return only the local order ID, normalized pending state, and provider-approved safe checkout navigation data. Never return secret keys or provider credentials.
9. Grant no entitlement from the checkout response, redirect, client callback, screenshot, SMS, or app return. Only the independently verified payment webhook/reconciliation path may mark the order paid and grant the subscription.

## 3. Idempotency and failure handling

- Enforce uniqueness on `(user_id, idempotency_key)`; retries return the same local order and must not create duplicate provider charges.
- Bind provider references and checkout session IDs to the trusted provider account.
- A timeout after provider acceptance is an **unknown** outcome, not permission to create another charge. Reconcile using the stable external reference before retrying provider creation.
- Never overwrite an already assigned provider payment kind or checkout session identity.
- Reject amount, currency, market, order-reference, account, and provider-state mismatches.
- Do not allow client-side writes to billing orders, transactions, refunds, or subscriptions.
- Add tests for duplicate requests, concurrent idempotency, provider timeout/unknown outcome, provider rejection, malformed provider response, collection identity, checkout identity, and cross-account isolation.

## 4. Provider contract revalidation and blockers (2027-01-01)

The current official v2 hosted-checkout page documents:
- `POST /checkout/sessions` with required `amount` (positive), `currency`, and `redirect_url`; optional `external_reference`, `callback_url`, `cancel_url`, `description`, customer fields, and `metadata`.
- Required server headers `X-Public-Key` and `X-Secret-Key`; checkout sessions are server-only.
- Response `id` is the provider-issued `checkout_session_id`; `checkout_url` is the hosted navigation URL; the session expires after 30 minutes.
- `external_reference` with identical parameters is idempotent; changed parameters produce `409 EXTERNAL_REFERENCE_CONFLICT`.
- `GET /checkout/sessions/{id_or_reference}` returns `transaction_id`, `transaction_status`, amount, currency and external reference; only `transaction_status='approved'` is paid. A client return URL is not proof of payment.
- Gabon is listed as active with currency XAF.

**Current official documentation references:** [Hosted Checkout](https://app.sebpay.africa/fr/docs/checkout), [Authentication](https://app.sebpay.africa/fr/docs/auth), and [Concepts](https://app.sebpay.africa/fr/docs/concepts).

**Remaining REST-host ambiguity:** the v2 checkout page says the official SDK automatically chooses sandbox for `pk_test_` keys and live for `pk_live_` keys, but those SDK packages are not yet published. Its raw REST examples hardcode `https://newapi.sebpay.bj/api/v1/checkout/sessions`. Separately, the concepts page identifies `https://api.sandbox.sebpay.africa/api/v1` as the sandbox base and `https://api.sebpay.africa/api/v1` as live. The docs do not explicitly map the raw v2 checkout endpoints onto the concepts-page sandbox host, nor explicitly state whether `newapi.sebpay.bj` routes by key prefix. The existing refund adapter pins the older sandbox host. We must not guess whether v2 checkout endpoints are deployed at that host or whether the two hosts expose equivalent API versions.

**Clarified refund-rejection semantics:** the current official [Webhooks documentation](https://app.sebpay.africa/fr/docs/webhooks) says `refund.rejected` means the refund transfer failed and the amount returned to the merchant balance. It is not evidence that the customer received a refund. The docs also describe `refund.payment_refund` as the aggregate amount the customer recovered (`partial` or `full`), but do not fully specify the exact serialized shape of that aggregate when a first refund attempt is rejected and no successful refund exists. Keep the current fail-closed parser/RPC behavior until an official payload example or controlled sandbox fixture establishes whether the aggregate is `null`, zero-valued, or represented another way. Do not synthesize a successful or zero-refund snapshot.


Before writing a network-enabled payment producer, obtain an explicit provider confirmation of the v2 REST sandbox base URL and the expected `pk_test_` / `sk_test_` behavior for both POST and GET checkout-session endpoints. Until then, no HTTP call or host change is safe. The official docs list `support@sebpay.africa` for technical questions; any merchant-account, eligibility, or live-payment arrangements must be handled by an authorized adult, not by a minor.

**Clarified refund-rejection semantics:** the current official [Webhooks documentation](https://app.sebpay.africa/fr/docs/webhooks) says `refund.rejected` means the refund transfer failed and the amount returned to the merchant balance. It is not evidence that the customer received a refund. The docs also describe `refund.payment_refund` as the aggregate amount the customer recovered (`partial` or `full`), but do not fully specify the exact serialized shape of that aggregate when a first refund attempt is rejected and no successful refund exists. Keep the current fail-closed parser/RPC behavior until an official payload example or controlled sandbox fixture establishes whether the aggregate is `null`, zero-valued, or represented another way. Do not synthesize a successful or zero-refund snapshot.\n\nOther implementation dependencies:
- Decide and test the database transaction/recovery design for provider timeouts.
- Persist the provider session `id` separately from the eventual payment `transaction_id`; the docs define them as distinct fields.
- Keep `refund.rejected` aggregate semantics as a separate unresolved webhook gate; do not relax its fail-closed checks to make checkout work.

## 5. Explicit non-goals

- No production/live API host or live credentials.
- No merchant onboarding, KYC, account opening, real payment, refund, or webhook enablement.
- No Supabase deployment or hosted migration.
- No entitlement activation from unverified client events.
- No Android VPN, routing, measurement, or game-observation changes.
- No direct changes to `main`; keep PR #140 draft until implementation, independent review, and all CI are complete.

## 6. Acceptance criteria

The checkout integration is not complete until the sandbox-only flow is covered end-to-end with mocked provider responses and disposable PostgreSQL, including the exact persisted lookup identity consumed by the existing refund orchestrator. Existing refund and Billing concurrency suites must remain green.
