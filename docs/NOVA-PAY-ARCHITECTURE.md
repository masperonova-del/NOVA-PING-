# NOVA PING Billing — Subscription Architecture (V1)

**Status:** architecture baseline; the isolated Billing schema v1 is applied to the dedicated NOVA PING Supabase project. Provider onboarding and payment integration remain gated.
**Product:** NOVA PING Android
**Commercial model:** prepaid subscriptions, voluntary renewal
**Initial market:** Gabon (XAF); later international markets with explicit market/currency configuration.

## 1. Non-negotiable boundaries

- Billing is an in-app module for NOVA PING. It is not a separate consumer wallet and does not store customer funds.
- Do not reuse the Supabase project named `nova-pay`: it belongs to the separate AUREX/NOVA PAY history and is outside this repository's scope.
- The dedicated Supabase project `nova-ping` has been restored and audited. It is `ACTIVE_HEALTHY` on the Free organization; the pre-implementation database measured 11 MB. Keep all billing data isolated from AUREX.
- Do not modify Android VPN, routing, measurement, game-observation, or network-diagnostic behavior as part of payment work.
- Do not modify `main` directly. Work on this isolated branch and use a reviewed pull request.
- No real-money checkout or production provider credentials until a legally authorized merchant representative has completed provider onboarding and approved the contract.

## 2. Target architecture

Use the dedicated NOVA PING Supabase project as the single source of truth:

- **Supabase Auth:** identifies the signed-in NOVA PING user.
- **Postgres:** stores plans, orders, provider events, transactions, subscriptions, and refund records.
- **Supabase Edge Functions:** authenticated checkout creation, provider-specific webhook receivers, subscription status, and administrative reconciliation.
- **Android:** displays plans, opens the provider's hosted/approved payment flow, and reads the user's subscription state.

Do not add Cloudflare D1 as a second billing database. Two writable sources of truth would create avoidable reconciliation and entitlement risks. Cloudflare may be considered later for edge caching or unrelated application APIs, not as a duplicate ledger.

## 3. V1 commercial rules

- Plans are prepaid for 7, 30, or 365 days.
- Renewal is voluntary in V1; no automatic recurring debit.
- A plan is granted only after the backend verifies a provider-confirmed successful payment.
- The plan's price, currency, duration, and market are snapshotted into the order at creation. Later catalog changes must not alter an existing order.
- Use XAF for Gabon. International markets must have explicit supported currencies and provider coverage; never silently convert or guess a checkout amount.
- Prices remain unset until provider fees, operating costs, taxes, refund handling, and market willingness-to-pay are reviewed.
- Entitlements expire based on server timestamps in UTC. The Android device clock is not authoritative.
- An extension purchased before expiry starts at the later of current expiry or verified payment time, according to the product policy recorded on the order.

## 4. Provider abstraction

Implement a provider adapter boundary rather than coupling business logic to one gateway.

Required adapter capabilities:
- create a hosted checkout/payment request;
- return a provider reference and safe redirect/deep-link data;
- verify webhook authenticity using the provider's documented signature scheme;
- query payment status server-to-server when webhook delivery is delayed or ambiguous;
- normalize provider states to `pending`, `succeeded`, `failed`, `cancelled`, or `refunded`.

Initial provider candidate assessment is not a selection. E-Billing, direct operator integrations, and other gateways must be evaluated for Gabon merchant eligibility, supported channels, API documentation, webhook signing, settlement currency, fees, refunds, dispute handling, settlement delays, sandbox availability, and contractual requirements. No provider-specific implementation should be merged until these checks pass.

## 5. Data model (logical)

Use a non-exposed `billing` schema where practical. Enable RLS on all tables and deny direct client writes to financial state. Privileged mutations happen only in server-side functions after authentication or verified provider callbacks.

### `billing.plans`
- `id` UUID primary key
- `code` unique stable identifier (for example `weekly`, `monthly`, `annual`)
- `duration_days` positive integer
- `active` boolean
- `created_at`, `updated_at`

### `billing.plan_prices`
- `id` UUID primary key
- `plan_id` foreign key
- `market_code` (for example `GA`)
- `currency` ISO 4217 code (XAF for Gabon)
- `amount_minor` integer; store amounts in the currency's minor-unit convention, documented per currency
- `valid_from`, `valid_until`
- Unique active price selection per plan/market/currency/time window.

### `billing.orders`
- `id` UUID primary key; opaque public order reference
- `user_id` references authenticated user
- `plan_id`, `plan_code_snapshot`, `duration_days_snapshot`
- `market_code`, `currency`, `amount_minor`
- `status`: `created`, `pending`, `paid`, `failed`, `cancelled`, `expired`, `refunded`
- `provider_code`, nullable `provider_reference`
- `created_at`, `expires_at`, `paid_at`

### `billing.transactions`
- `id` UUID primary key
- `order_id` foreign key
- `provider_code`, `provider_transaction_id`
- `amount_minor`, `currency`
- normalized `status`
- `verified_at`, timestamps
- Unique provider + provider transaction ID.

### `billing.provider_events`
- `id` UUID primary key
- `provider_code`, `provider_event_id` unique per provider
- `order_id` nullable until resolved
- `payload_digest` and minimal redacted metadata; avoid storing full sensitive payloads
- `received_at`, `processed_at`, `processing_status`, `failure_code`
- Never log secrets, full phone numbers, card data, or authentication tokens.

### `billing.subscriptions`
- `id` UUID primary key
- `user_id`
- `plan_id`, `source_order_id` unique
- `status`: `active`, `expired`, `revoked`
- `starts_at`, `ends_at`, `created_at`, `updated_at`

### `billing.refunds`
- `id` UUID primary key
- `transaction_id`
- `provider_refund_id`
- `amount_minor`, `currency`
- `status`: `requested`, `pending`, `succeeded`, `failed`
- timestamps and an auditable reason code.

## 6. API contract

Authenticated user endpoints:
- `GET /functions/v1/billing-plans` — list currently purchasable plans/prices for the user's market.
- `POST /functions/v1/billing-checkout` — validate plan/market, create an order server-side, request provider checkout, return order reference and safe checkout URL/data.
- `GET /functions/v1/billing-order?id={order_id}` — return only the caller's order status.
- `GET /functions/v1/billing-subscription` — return the caller's current entitlement.
- `GET /functions/v1/billing-history` — return the caller's own orders/transactions with sensitive provider data omitted.

Provider webhook endpoints:
- `POST /functions/v1/billing-webhook-{provider}` — public transport endpoint; must verify the provider signature against the raw request body before processing. Disable platform JWT verification only for this webhook route and implement the provider's own authentication/signature verification inside the handler.

No client endpoint may mark an order paid, write a transaction, or grant a subscription.

## 7. Payment verification and idempotency

1. Authenticate the user and validate the requested plan against the server catalog.
2. Create an order with a unique idempotency key and a short expiry.
3. Create checkout with the provider using the server-stored amount and currency.
4. Treat redirects, app return intents, SMS, screenshots, and client claims as informational only.
5. On webhook receipt, verify signature, timestamp/replay protections, provider account, reference, amount, and currency.
6. Insert provider event under a unique provider/event ID. Duplicate delivery returns success without repeating financial effects.
7. If the event is ambiguous, query provider status server-to-server.
8. In one database transaction, move the order to paid, record the verified transaction, and create/extend the subscription exactly once.
9. Reject stale or out-of-order state regressions; a later duplicate event must not undo a verified payment.
10. Run reconciliation for pending/unknown payments and provider settlement reports.

The entitlement mutation must be atomic and idempotent. A unique constraint on `subscriptions.source_order_id` prevents duplicate grants.

## 8. Security and privacy

- Keep provider API keys, webhook secrets, and Supabase secret/service-role keys in server-side function secrets only.
- Android contains only a publishable Supabase key and the user's short-lived access token.
- Never store PAN/card security codes. Prefer provider-hosted checkout/tokenization.
- Never trust user-editable metadata for authorization.
- RLS: users may read only their own subscription, orders, and safe history. Users cannot insert/update/delete plans, prices, orders, transactions, events, or subscriptions directly.
- Keep the `billing` schema out of exposed Data API schemas where possible.
- Apply rate limits to checkout creation and status polling.
- Verify webhook signatures, timestamps, amount, currency, merchant account, and order reference.
- Keep an audit trail for administrative changes and refunds.
- Minimize personal data. Retention and deletion rules must be documented before production.

## 9. Subscription state rules

- `pending`: checkout created; no paid access.
- `active`: server-verified payment has granted a subscription whose `ends_at` is in the future.
- `expired`: server time has reached `ends_at`.
- `revoked`: an authorized refund/reversal or administrative action has revoked access according to the published refund policy.
- Provider failure/cancellation never grants access.
- The app may cache entitlement for display, but the backend is authoritative.

## 10. Test matrix

Before production:
- successful payment and correct amount/currency;
- provider cancellation and explicit failure;
- delayed webhook and status reconciliation;
- duplicate webhook delivery;
- invalid signature and replayed webhook;
- mismatched amount, currency, merchant, or order reference;
- out-of-order events;
- checkout timeout and expired order;
- two simultaneous checkout attempts;
- purchase while an existing subscription is active;
- duplicate entitlement grant prevention;
- refund pending, succeeded, and failed;
- cross-user order/subscription access denied by RLS;
- no subscription activation from Android redirect or local clock manipulation.

Use provider sandbox/test mode and test users only. Never run live-money tests against real customers.

## 11. Delivery gates

### Gate A — repository and project audit
- Confirm branch ancestry and open PR stack.
- Inspect the dedicated NOVA PING Supabase project schema, Auth configuration, migrations, Edge Functions, RLS, and project billing status.
- The project is `ACTIVE_HEALTHY` on the Free organization; the database was 11 MB before Billing v1.
- Do not use the separate `nova-pay` project.

### Gate B — provider and merchant readiness
- Confirm legally authorized merchant identity and required onboarding.
- Obtain provider contract, sandbox credentials, API docs, fees, settlement details, refund/dispute terms, and webhook specification.
- Choose a provider only after a documented comparison.

### Gate C — backend implementation
- Apply reviewed migrations to the dedicated NOVA PING project.
- Implement Edge Functions and provider adapter.
- Add automated tests and security checks.
- Verify RLS and run Supabase security/performance advisors.

### Gate D — Android integration
- Add subscription UI without touching networking/VPN logic.
- Handle pending, success, cancellation, retry, expiry, and history.
- Validate on the TECNO CK6 and other supported Android devices.

### Gate E — production
- Complete legal, tax, privacy, support, refund, and merchant onboarding requirements.
- Configure production secrets and webhook URLs.
- Run sandbox acceptance tests and a limited controlled rollout.

## 12. Current audit findings

- GitHub repository: `masperonova-del/NOVA-PING-`.
- Default branch at audit time: `main`, commit `83517c6cab77ae68f3c8c151638be680de386905`.
- The default branch is an older Android-only baseline (its Gradle metadata reports app version 1.5.2); the recent 1.23 development work exists on separate feature branches and open draft PRs.
- The repository tree contains no existing Cloudflare Worker, Wrangler configuration, Supabase config, backend service, or payment module.
- The GitHub worktree contains numerous open draft PRs, including UI work. This payment branch is intentionally based on the recorded default-branch commit and does not depend on or merge those stacks.
- Supabase project `nova-ping` (`vhrmmtriijhaoxixaafp`, eu-west-1) is `ACTIVE_HEALTHY` on the Free organization.
- A separate project named `nova-pay` is `ACTIVE_HEALTHY`; it is excluded from this work because it belongs to the separate AUREX/NOVA PAY boundary.
- Billing v1 adds seven tables in the private `billing` schema, RLS on all seven tables, explicit client-deny policies for financial/catalog internals, two owner-read policies, three inactive plan records, and foreign-key indexes.\n- No prices, orders, transactions, subscriptions, refunds, provider events, secrets, Edge Functions, or payment-provider integrations have been created. No Android networking or VPN behavior has been changed.

## 13. Pre-write data-integrity gate

The current Billing v1 exposes read-only endpoints. Do not add checkout, webhook, refund, or entitlement mutation endpoints until the following invariants are enforced by database constraints and transactional server-side logic:

- A subscription's `user_id` and `plan_id` must match the referenced source order. A unique `source_order_id` alone prevents duplicate grants but does not prove ownership/plan consistency.
- A transaction must be reconciled against its order's expected amount, currency, provider account, and provider reference before it can be treated as successful. If partial payments are ever supported, define that model explicitly before adding amount-equality constraints.
- A refund must not exceed the refundable settled amount after accounting for earlier successful refunds. Enforce this under transaction-level locking to prevent concurrent over-refunds.
- A successful provider event, order transition, transaction record, and subscription grant must commit atomically. Unique event and source-order constraints remain necessary but are not sufficient on their own.
- State transitions must be monotonic and idempotent: duplicate or delayed events must not downgrade a paid order or duplicate/extend an entitlement twice.

Required pre-write tests include mismatched subscription owner/plan, mismatched amount/currency/provider reference, duplicate and concurrent webhook delivery, concurrent refund requests, out-of-order events, and rollback after any intermediate failure.

These are explicit implementation gates, not claims that the current read-only schema already enforces every invariant. Add and review the necessary migration before implementing any financial write path. Do not apply such a migration to the live project until it has been separately reviewed and tested.


## 14. Billing integrity v1 migration draft

Branch `feature/billing-integrity-v1` contains a proposed migration and rollback-only SQL regression script:

- `supabase/migrations/20261231092000_billing_integrity_v1.sql`
- `supabase/tests/billing_integrity_v1.sql`

The migration draft adds:
- a composite foreign key tying each order's plan ID, code, and duration snapshot to one exact plan record;
- a composite foreign key tying each subscription's source order, owner, and plan together;
- a transaction trigger requiring the transaction provider, amount, and currency to match the source order;
- a provider-event trigger requiring its provider code to match the associated order;
- a subscription trigger requiring a paid source order and exact duration from the order snapshot;
- a transaction-row version increment while reserving requested/pending/succeeded refunds, so competing writers serialize on the transaction row and stricter isolation can reject stale writers for retry;
- an immutable order financial snapshot after payment activity starts, plus at most one successful/refunded capture per order and required provider-side transaction identity for a successful capture;
- a required per-transaction refund idempotency key, unique within that transaction.

**Payment model decision:** partial captures are not supported by this draft. A transaction must equal the full order amount and currency. Do not loosen this equality without a separately designed and tested partial-payment model.

**Explicit remaining gate:** this draft does not yet implement the complete monotonic state-transition graph or atomic provider-event-to-entitlement orchestration. Those remain mandatory before any checkout, webhook, refund, or entitlement write endpoint exists. It also does not validate a real provider merchant-account identity; no provider has been selected or integrated.

The SQL regression script creates synthetic test identities and financial rows inside one transaction and rolls everything back. A GitHub Actions workflow applies the complete Billing migration sequence to disposable PostgreSQL 17 and runs this script. The test verifies sequential reservation accounting and version increments; it is not a two-session concurrency stress test and has not been run against the connected NOVA PING project. The proposed migration has not been applied to any Supabase project.

No live payment flow, provider credentials, Edge Function deployment, or Android integration is part of this work.
