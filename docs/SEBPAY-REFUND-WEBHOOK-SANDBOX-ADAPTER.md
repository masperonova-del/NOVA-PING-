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

1. Confirm the exact sandbox API origin with SebPay. Its public documentation says test keys use a separate server but the public pages reviewed do not state the sandbox origin.
2. Implement API reconciliation for the original payment:
   - collection: read `GET /collections/{id_or_reference}`;
   - hosted checkout: read `GET /checkout/sessions/{id_or_reference}`.
   The adapter must select the correct read path using trusted persisted payment type/session identity, not an untrusted guess.
3. Compare the API result with the signed event's original transaction/session identity, external reference, approved payment state, and aggregate refund state/currency.
4. Confirm with SebPay whether the aggregate `payment_refund` data is sufficient to reconcile an individual refund ID, or whether a refund-specific read endpoint exists. Do not apply a refund row based only on aggregate values.
5. Resolve the active `billing.provider_accounts` row from server configuration. Do not accept account ID/environment from the webhook body.
6. Only then invoke `billing.process_verified_refund_provider_event_v1` with the resolved account ID, event ID, SHA-256 digest of the exact raw bytes, refund's own `transaction_id`, and normalized outcome.
7. Add an integration test with synthetic sandbox fixtures and run the existing RPE suite on disposable PostgreSQL.

## Runtime configuration reserved for sandbox

- `SEBPAY_TEST_WEBHOOK_SECRET`
- `SEBPAY_TEST_WEBHOOK_SECRET_PREVIOUS` (optional during rotation)

No live secret names are supported by this stage. Do not enable refund webhooks in the SebPay dashboard: the current endpoint intentionally responds 503.

## Safety and deployment boundary

- No production or sandbox Supabase deployment was performed.
- No Supabase migration was applied.
- No real payment, refund, checkout, provider account, or KYC action was performed.
- PR #138 and `main` were not modified.
- This adapter is not ready to receive provider traffic until all blockers above are resolved and independently tested.
