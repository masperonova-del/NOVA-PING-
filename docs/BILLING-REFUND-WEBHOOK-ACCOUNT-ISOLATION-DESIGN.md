# NOVA PAY — Provider account and environment isolation

**Status:** design baseline implemented as a draft migration in PR #138; not applied to the deployed database.

## 1. Current verified baseline

The live project `nova-ping` currently has the four Billing baseline migrations only. The seven Billing tables exist with RLS enabled. No Edge Function is deployed. The live schema currently identifies providers with `provider_code`, and its event/refund uniqueness constraints are not scoped by merchant account or environment.

The integrity and hardening migrations in PRs #126 and #131 are still draft dependencies. This proposal is based on their current source, not on a claim that they are live.

## 2. Required identity model

Introduce a non-secret registry table, provisionally `billing.provider_accounts`, with:

- `id uuid primary key`
- `provider_code text not null`
- `environment text not null check (environment in ('test','live'))`
- `account_key text not null` — stable, opaque merchant/account identifier; never a secret
- `active boolean not null default false`
- timestamps

Unique identity: `(provider_code, environment, account_key)`.

Do not store webhook signing secrets, API tokens, private keys, or raw authorization headers in this table or in SQL migrations. Secret material belongs in the Edge Function secret store and must be selected through a trusted server-side account configuration.

## 3. Foreign-key identity propagation

Add nullable `provider_account_id` references to:

- `billing.orders`
- `billing.transactions`
- `billing.provider_events`
- `billing.refunds`

The nullable stage preserves legacy rows. Account-bound rows must match their parent order/transaction and the provider registry; once assigned, the account identity is immutable. Legacy unbound rows retain provider-global uniqueness. The future webhook RPC must reject any event/refund/order/transaction that lacks a resolved account binding; it must never infer an account from amount, currency, or provider ID alone.

For a given order, transaction, refund, and provider event, enforce agreement on both `provider_code` and `provider_account_id`. A refund must inherit the same account identity as its transaction. A provider event must resolve only within its account.

Replace provider-global uniqueness with account-scoped uniqueness, after checking and documenting existing data:
- order provider reference: `(provider_account_id, provider_reference)`
- provider transaction ID: `(provider_account_id, provider_transaction_id)`
- provider event ID: `(provider_account_id, provider_event_id)`
- provider refund ID: `(provider_account_id, provider_refund_id)`

The migration replaces provider-global unique indexes with paired indexes: one retains global uniqueness for legacy rows whose account ID is NULL, and the other scopes bound rows by provider account. Existing live tables were empty for orders, transactions, events, and refunds at the last read-only audit; no live migration has been applied.

## 4. Environment isolation

A test event must never resolve a live refund, and a live event must never resolve a test refund. Environment is obtained from the trusted `provider_accounts` row, not from an untrusted JSON payload field.

The Edge Function must:
1. Identify the configured account from the endpoint/configuration, not from a caller-controlled account ID.
2. Load that account's secret from the server-side secret store.
3. Verify the signature against the exact raw request bytes.
4. Compute SHA-256 over those exact bytes.
5. Pass the resolved `provider_account_id` and digest to the private RPC.
6. Reject inactive or unknown accounts without attempting a financial mutation.

The RPC must independently verify that the account exists and is active. It must not accept an environment value as authority from the webhook body.

## 5. Migration and rollout gates

1. Land and validate the prerequisite Billing baseline/integrity/hardening dependency chain first.
2. Produce an executable migration with explicit preflight checks, constraints, indexes, and rollback notes.
3. Test it on disposable PostgreSQL 17 using two different accounts and both environments.
4. Confirm RLS and grants remain restrictive; internal registry reads/writes are service-only.
5. Review Supabase Security and Performance issues.
6. Only after independent review may a separate deployment plan be proposed.

## 6. Explicit non-goals

This design does not select a payment provider, create merchant credentials, activate a merchant account (the registry defaults to inactive), implement checkout, accept a real webhook, execute refunds, or authorize a live deployment. No changes are made to AUREX or its Supabase project.
