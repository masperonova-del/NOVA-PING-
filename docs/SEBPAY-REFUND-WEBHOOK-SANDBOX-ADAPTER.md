# SebPay refund webhook adapter — sandbox stage

**Status:** draft implementation on `feature/sebpay-refund-webhook-sandbox-v1`. Not deployed. No provider credentials or account have been configured. Do not enable webhook delivery.

## Implemented

- Reads the HTTP request body once as raw bytes and verifies `X-SebPay-Webhook-Signature` using HMAC-SHA256 over `timestamp + "." + raw_body`.
- Enforces the documented ±300-second timestamp window and supports current/previous signing-secret rotation.
- Accepts only `refund.approved` and `refund.rejected`; retains the individual refund amount/currency and distinguishes the refund's own `transaction_id` from `refund.original_transaction_id`.
- Pins read-only API reconciliation to `https://api.sandbox.sebpay.africa/api/v1`; rejects non-test key prefixes and performs GET only.
- Uses persisted local order identity to choose collection vs hosted-checkout lookup. Checkout session IDs are stored on the order and are never inferred from webhook JSON.
- Resolves the local refund, parent transaction, order, and active SebPay test account through a narrow service-role-only PostgREST bridge in `public`. The private `billing` schema does not need to be exposed to the Data API.
- Compares the provider snapshot with the signed event and local ledger, including individual refund amount/currency, original payment transaction ID, external reference, payment amount/currency, and aggregate refund status.
- Calls the SebPay-specific Billing v2 state-machine wrapper only after all reconciliation gates pass. Unmatched or conflicting outcomes are not acknowledged as successful.
- All keys are read from server environment variables. No credentials or real customer data are committed.

## Remaining blockers

1. **Payment creation integration:** the order/payment creation path must populate `provider_payment_kind` and, for checkout, `provider_checkout_session_id`. No current payment producer has been changed to do this. Legacy orders remain NULL and fail closed.
2. **Provider event semantics:** official docs clarify that `refund.rejected` means the transfer failed and the amount returned to the merchant balance; it is not a customer refund. The docs do not specify the exact `refund.payment_refund` aggregate shape for a first rejected attempt with no successful refund. The parser and RPC therefore remain fail-closed until an official example or controlled sandbox fixture confirms the representation. Do not invent a zero-valued aggregate.
3. **End-to-end validation:** the new service-role bridge SQL test and latest Deno orchestration tests must both pass on the same final commit. Any failures must be fixed before considering the adapter validated.
4. **Operational configuration:** an authorized operator must later provision a sandbox provider account and test-only environment variables. No live secrets or live account configuration is in scope.

## Trusted payment lookup identity

Migration `20270101003000_billing_sebpay_payment_lookup_identity_v1.sql` adds:

- `billing.orders.provider_payment_kind`: `collection` or `checkout`;
- `billing.orders.provider_checkout_session_id`: required for checkout and NULL for collection.

The fields are constrained, checkout session IDs are unique per provider account, and the lookup identity is immutable once assigned. Legacy rows remain NULL and cannot be reconciled by this adapter.

## Service-role bridge

Migration `20270101004000_billing_sebpay_service_role_bridge_v1.sql` adds two narrow public RPCs:

- `public.get_sebpay_refund_context_v1`: reads only the account-scoped refund → transaction → order context required for reconciliation.
- `public.process_verified_sebpay_refund_event_v3`: delegates to the private SebPay Billing v2 state machine.

Both are SECURITY DEFINER functions with a fixed `pg_catalog` search path. EXECUTE is revoked from PUBLIC, anon, and authenticated and granted only to service_role. The private Billing schema remains unexposed. Rollback-only tests cover grants, exact parent correlation, unmatched refunds, and inactive-account rejection.

## Runtime configuration reserved for sandbox

- `SEBPAY_TEST_WEBHOOK_SECRET`
- `SEBPAY_TEST_WEBHOOK_SECRET_PREVIOUS` (optional during rotation)
- `SEBPAY_TEST_PROVIDER_ACCOUNT_ID` (trusted UUID for an active SebPay `test` account)
- `SEBPAY_TEST_PUBLIC_KEY` (`pk_test_` only)
- `SEBPAY_TEST_SECRET_KEY` (`sk_test_` only)
- `SUPABASE_URL`
- `SUPABASE_SERVICE_ROLE_KEY`

Missing or invalid configuration causes HTTP 503. A processed, duplicate, or safely ignored event may receive HTTP 200 only after the database RPC confirms durable handling. Unmatched/conflicting events and any reconciliation error remain unacknowledged.

## Deployment boundary

- No Supabase deployment or hosted migration application was performed.
- No sandbox or live provider account, credential, checkout, payment, or refund was created or used.
- No webhook delivery was enabled.
- PR #138 and `main` remain unchanged.
- Keep PR #140 in draft until payment creation integration, exact rejected-event semantics, independent review, and final CI are complete.
