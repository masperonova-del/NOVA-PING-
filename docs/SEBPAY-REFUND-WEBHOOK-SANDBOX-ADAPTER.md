# SebPay refund webhook adapter — sandbox stage

**Status:** draft implementation on `feature/sebpay-refund-webhook-sandbox-v1`. Not deployed. The endpoint intentionally returns HTTP 503 after signature and payload validation; it does not call the Billing RPC and cannot mutate financial records.

## Implemented in this stage

- Reads the HTTP request body once as raw bytes.
- Verifies `X-SebPay-Webhook-Signature` using HMAC-SHA256 over `timestamp + "." + raw_body`.
- Enforces the documented ±300-second timestamp window.
- Supports current and previous signing secrets during the documented rotation period.
- Compares signatures without early exit on the signature bytes.
- Accepts only `refund.approved` and `refund.rejected`.
- Maps SebPay's refund `transaction_id` to the provider refund ID; `refund.original_transaction_id` remains the original payment ID.
- Never trusts webhook amount, currency, order, customer, or metadata as mutation authority.
- Keeps all credentials in environment variables; no credentials or real customer data are committed.

## Mandatory blockers before processing can be enabled

1. The official documentation now confirms the sandbox API origin: `https://api.sandbox.sebpay.africa/api/v1`. The read-only helper pins this host and rejects keys that do not begin with `pk_test_` / `sk_test_`.
2. The read-only helper supports API reconciliation for the original payment:
   - collection: read `GET /collections/{id_or_reference}`;
   - hosted checkout: read `GET /checkout/sessions/{id_or_reference}`.
   Migration `20270101003000_billing_sebpay_payment_lookup_identity_v1.sql` adds `billing.orders.provider_payment_kind` (`collection` or `checkout`) and `provider_checkout_session_id`. The kind and session identity are constrained, account-scoped, and immutable once assigned. Legacy rows remain NULL and must fail closed. The order/payment creation path must persist these values before webhook orchestration can process the corresponding payment.
3. The helper compares the API result with the signed event's original transaction ID, external reference, approved payment state, and aggregate refund state/currency.
4. The provider API read exposes aggregate refund information, not an individual refund lookup. The webhook's refund `transaction_id` must therefore still be matched against the exact local `billing.refunds.provider_refund_id` row, scoped to the trusted provider account; the row's transaction must also match the event's `refund.original_transaction_id`. No amount-only or reference-only matching is permitted.
5. Resolve the active `billing.provider_accounts` row from server configuration. Do not accept account ID/environment from the webhook body. The trusted account ID and test keys must come only from server environment configuration; the account row must independently confirm `provider_code='sebpay'`, `environment='test'`, and `active=true`.
6. Only then invoke `billing.process_verified_refund_provider_event_v1` with the resolved account ID, event ID, SHA-256 digest of the exact raw bytes, refund's own `transaction_id`, and normalized outcome.
7. The draft migration `20270101002000_billing_sebpay_refund_correlation_v2.sql` adds a SebPay-only service-role RPC wrapper. It reuses the v1 state machine and, before commit, checks the local provider refund ID, original provider transaction ID, immutable external reference, XAF payment amount/currency, and SebPay aggregate refund amount/status. A mismatch raises inside the same transaction and rolls back all v1 writes.
8. Synthetic rollback-only tests are in `supabase/tests/billing_sebpay_refund_correlation_v2.sql`; the disposable PostgreSQL 17 workflow now runs them after the v1 RPE suite.
9. The Edge Function still does not call this RPC. It must first resolve the local refund by account-scoped provider refund ID, follow its transaction to the order, resolve the active account from trusted server configuration, select collection vs checkout using `provider_payment_kind`, read the original payment through the pinned sandbox API, compare all signed-event and local ledger identities, then call this wrapper with trusted values. The order-creation path must populate the new lookup identity columns. Until that orchestration and its mocked integration tests are implemented and the complete CI passes, HTTP 503 remains mandatory.

## Confirmed sandbox API contract

- Base URL: `https://api.sandbox.sebpay.africa/api/v1`.
- Collection lookup: `GET /collections/{transaction_id_or_external_reference}`; response data includes `transaction_id`, `status`, `external_reference`, `amount`, `currency`, and aggregate `refund`.
- Hosted checkout lookup: `GET /checkout/sessions/{session_id_or_external_reference}`; response data includes the paid attempt's `transaction_id`, `transaction_status`, `external_reference`, `amount`, `currency`, and aggregate `refund`.
- Both use `X-Public-Key` and `X-Secret-Key` server-side. The helper accepts only `pk_test_` and `sk_test_` keys and has no live host configuration.
- The provider API reports aggregate refund state; it does not expose an individual refund-ID lookup in the reviewed endpoints.

## Runtime configuration reserved for sandbox

- `SEBPAY_TEST_WEBHOOK_SECRET`
- `SEBPAY_TEST_WEBHOOK_SECRET_PREVIOUS` (optional during rotation)
- `SEBPAY_TEST_PROVIDER_ACCOUNT_ID` (trusted UUID for an active SebPay `test` account)
- `SEBPAY_TEST_PUBLIC_KEY` (`pk_test_` only)
- `SEBPAY_TEST_SECRET_KEY` (`sk_test_` only)

No live secret names are supported by this stage. Do not enable refund webhooks in the SebPay dashboard: the current endpoint intentionally responds 503.

## Safety and deployment boundary

- No production or sandbox Supabase deployment was performed.
- No Supabase migration was applied.
- No real payment, refund, checkout, provider account, or KYC action was performed.
- PR #138 and `main` were not modified.
- This adapter is not ready to receive provider traffic until all blockers above are resolved and independently tested.
