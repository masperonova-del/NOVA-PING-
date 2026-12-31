-- PROPOSAL ONLY — NOVA PAY financial reconciliation evidence v1.
-- Depends on Billing core + integrity + state transitions + hardening v2,
-- checkout idempotency/session proposal, payment-proof ledger proposal,
-- and event-processing/reconciliation proposal.
-- Disposable PostgreSQL 17 only. NEVER apply to live Supabase.
--
-- This migration enforces relational evidence consistency. It does NOT perform
-- provider signature verification, provider API lookup, or payment operations.
-- Trusted provider adapters must authenticate and normalize evidence first.

begin;

-- The earlier proof-ledger finalization table is a proposal with no production
-- rollout. Refuse to retrofit rows whose capture relationship is unknown.
do $preflight$
begin
  if exists (select 1 from billing.payment_finalizations) then
    raise exception 'preflight failed: existing finalizations require explicit capture-evidence backfill review';
  end if;
end;
$preflight$;

-- Transactions created before this proposal have no proven checkout-attempt
-- binding. Refuse to infer one from order ID or provider reference.
do $transaction_preflight$
begin
  if exists (select 1 from billing.transactions) then
    raise exception 'preflight failed: existing transactions require explicit checkout-session correlation review';
  end if;
end;
$transaction_preflight$;

alter table billing.transactions
  add column checkout_session_id uuid not null
    references billing.checkout_sessions(id) on delete restrict;

create or replace function billing.enforce_transaction_provider_scope_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_order record;
  source_session record;
begin
  select o.provider_code, o.provider_account_key, o.provider_environment,
         o.amount_minor, o.currency
    into source_order
    from billing.orders o
   where o.id = new.order_id;

  select s.order_id, s.provider_code, s.provider_account_key, s.provider_environment
    into source_session
    from billing.checkout_sessions s
   where s.id = new.checkout_session_id;

  if source_order.provider_code is null
     or source_session.order_id is distinct from new.order_id
     or source_session.provider_code is distinct from new.provider_code
     or source_session.provider_account_key is distinct from new.provider_account_key
     or source_session.provider_environment is distinct from new.provider_environment then
    raise exception 'transaction checkout attempt/provider scope does not match order'
      using errcode = '23514';
  end if;

  if new.provider_code is distinct from source_order.provider_code
     or new.provider_account_key is distinct from source_order.provider_account_key
     or new.provider_environment is distinct from source_order.provider_environment
     or new.amount_minor is distinct from source_order.amount_minor
     or new.currency is distinct from source_order.currency then
    raise exception 'transaction provider scope or financial values do not match order'
      using errcode = '23514';
  end if;

  if new.status in ('succeeded','refunded') and new.verified_at is null then
    raise exception 'successful/refunded transaction requires trusted verification timestamp'
      using errcode = '23514';
  end if;

  if tg_op = 'UPDATE'
     and new.checkout_session_id is distinct from old.checkout_session_id then
    raise exception 'transaction checkout-session identity is immutable'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger transactions_checkout_session_immutable_v1
before update of checkout_session_id on billing.transactions
for each row execute function billing.enforce_transaction_provider_scope_v1();

-- 1) Immutable evidence tying one exact capture to one exact checkout attempt,
-- authenticated event and transaction. provider_capture_id is the provider's
-- capture identity; adapters may use the transaction ID only where official
-- provider semantics establish they are identical.
create table billing.payment_capture_evidence (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  order_id uuid not null references billing.orders(id) on delete restrict,
  checkout_session_id uuid not null references billing.checkout_sessions(id) on delete restrict,
  provider_event_row_id uuid not null references billing.provider_events(id) on delete restrict,
  verification_receipt_id uuid not null references billing.provider_event_verifications(id) on delete restrict,
  transaction_id uuid not null unique references billing.transactions(id) on delete restrict,
  provider_code text not null,
  provider_account_key text not null
    check (char_length(provider_account_key) between 1 and 128),
  provider_environment text not null
    check (provider_environment in ('sandbox','production')),
  provider_transaction_id text not null
    check (char_length(provider_transaction_id) between 1 and 192),
  provider_capture_id text not null
    check (char_length(provider_capture_id) between 1 and 192),
  captured_amount_minor bigint not null check (captured_amount_minor > 0),
  currency char(3) not null check (currency ~ '^[A-Z]{3}$'),
  normalized_capture_status text not null
    check (normalized_capture_status = 'succeeded'),
  adapter_name text not null
    check (adapter_name ~ '^[a-z][a-z0-9_]{1,63}$'),
  adapter_version text not null
    check (char_length(adapter_version) between 1 and 64),
  normalization_rule_version text not null
    check (char_length(normalization_rule_version) between 1 and 64),
  provider_occurred_at timestamptz,
  recorded_at timestamptz not null default pg_catalog.now(),
  unique (id, order_id, transaction_id),
  unique (provider_code, provider_account_key, provider_environment, provider_capture_id)
);

create index payment_capture_evidence_order_idx_v1
  on billing.payment_capture_evidence(order_id, recorded_at desc);

create or replace function billing.guard_payment_capture_evidence_v1()
returns trigger
language plpgsql
set search_path = pg_catalog, billing
as $function$
declare
  o record;
  s record;
  e record;
  v record;
  t record;
  observation record;
begin
  if tg_op <> 'INSERT' then
    raise exception 'payment capture evidence is append-only'
      using errcode = '23514';
  end if;

  select x.id as order_row_id, x.provider_code, x.provider_account_key, x.provider_environment,
         x.amount_minor, x.currency, x.status
    into o
    from billing.orders x
   where x.id = new.order_id
   for update;

  select x.order_id, x.provider_code, x.provider_account_key,
         x.provider_environment, x.provider_session_reference, x.status
    into s
    from billing.checkout_sessions x
   where x.id = new.checkout_session_id
   for update;

  select x.order_id, x.checkout_session_id, x.provider_code,
         x.provider_account_key, x.provider_environment, x.payload_digest
    into e
    from billing.provider_events x
   where x.id = new.provider_event_row_id
   for update;

  select x.provider_event_row_id, x.provider_code, x.provider_account_key,
         x.provider_environment, x.raw_body_sha256
    into v
    from billing.provider_event_verifications x
   where x.id = new.verification_receipt_id;

  select x.order_id, x.provider_code, x.provider_account_key,
         x.provider_environment, x.provider_transaction_id, x.checkout_session_id,
         x.amount_minor, x.currency, x.status, x.verified_at
    into t
    from billing.transactions x
   where x.id = new.transaction_id
   for update;

  if o.order_row_id is null
     or s.order_id is distinct from new.order_id
     or e.order_id is distinct from new.order_id
     or e.checkout_session_id is distinct from new.checkout_session_id
     or v.provider_event_row_id is distinct from new.provider_event_row_id
     or e.payload_digest is distinct from v.raw_body_sha256 then
    raise exception 'capture evidence order/session/event/receipt correlation mismatch'
      using errcode = '23514';
  end if;

  if new.provider_code is distinct from o.provider_code
     or new.provider_account_key is distinct from o.provider_account_key
     or new.provider_environment is distinct from o.provider_environment
     or new.provider_code is distinct from s.provider_code
     or new.provider_account_key is distinct from s.provider_account_key
     or new.provider_environment is distinct from s.provider_environment
     or new.provider_code is distinct from e.provider_code
     or new.provider_account_key is distinct from e.provider_account_key
     or new.provider_environment is distinct from e.provider_environment
     or new.provider_code is distinct from v.provider_code
     or new.provider_account_key is distinct from v.provider_account_key
     or new.provider_environment is distinct from v.provider_environment
     or new.provider_code is distinct from t.provider_code
     or new.provider_account_key is distinct from t.provider_account_key
     or new.provider_environment is distinct from t.provider_environment then
    raise exception 'capture evidence provider/account/environment mismatch'
      using errcode = '23514';
  end if;

  if new.provider_transaction_id is distinct from t.provider_transaction_id
     or new.captured_amount_minor is distinct from o.amount_minor
     or new.captured_amount_minor is distinct from t.amount_minor
     or new.currency is distinct from o.currency
     or new.currency is distinct from t.currency
     or t.status is distinct from 'succeeded'
     or t.verified_at is null then
    raise exception 'capture evidence transaction status or financial values mismatch'
      using errcode = '23514';
  end if;

  if s.status not in ('ready','pending','unknown','completed')
     or s.provider_session_reference is null then
    raise exception 'capture evidence checkout attempt is not eligible for finalization'
      using errcode = '23514';
  end if;

  if e.provider_code is distinct from v.provider_code then
    raise exception 'capture evidence authentication receipt mismatch'
      using errcode = '23514';
  end if;

  if new.provider_capture_id is null or char_length(new.provider_capture_id) < 1 then
    raise exception 'provider capture identity is required'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger payment_capture_evidence_guard_v1
before insert or update or delete on billing.payment_capture_evidence
for each row execute function billing.guard_payment_capture_evidence_v1();

-- Optional provider lookup observation: when present, it must independently
-- match the same account, environment, transaction, checkout reference,
-- amount, currency and normalized successful state. Provider-specific lookup
-- is not mandatory for every adapter; adapter documentation decides that gate.
create or replace function billing.validate_capture_status_observation_v1()
returns trigger
language plpgsql
set search_path = pg_catalog, billing
as $function$
declare
  s record;
  t record;
  o record;
begin
  if tg_op <> 'INSERT' then
    raise exception 'capture status observation linkage is immutable'
      using errcode = '23514';
  end if;

  if new.status_observation_id is null then
    return new;
  end if;

  select x.provider_code, x.provider_account_key, x.provider_environment,
         x.provider_session_reference, x.provider_transaction_id
    into s
    from billing.checkout_sessions x
   where x.id = new.checkout_session_id;

  select x.amount_minor, x.currency
    into t
    from billing.transactions x
   where x.id = new.transaction_id;

  select x.provider_code, x.provider_account_key, x.provider_environment,
         x.provider_transaction_id, x.provider_session_reference,
         x.normalized_status, x.amount_minor, x.currency, x.outcome
    into o
    from billing.provider_status_observations x
   where x.id = new.status_observation_id;

  if not found
     or o.provider_code is distinct from new.provider_code
     or o.provider_account_key is distinct from new.provider_account_key
     or o.provider_environment is distinct from new.provider_environment
     or o.provider_transaction_id is distinct from new.provider_transaction_id
     or o.provider_session_reference is distinct from s.provider_session_reference
     or o.normalized_status is distinct from 'succeeded'
     or o.amount_minor is distinct from t.amount_minor
     or o.currency is distinct from t.currency
     or o.outcome is distinct from 'matched' then
    raise exception 'provider status observation does not confirm this exact capture'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

-- Add optional status observation link after evidence table creation.
alter table billing.payment_capture_evidence
  add column status_observation_id uuid
    references billing.provider_status_observations(id) on delete restrict;

create trigger payment_capture_observation_guard_v1
before insert or update of status_observation_id on billing.payment_capture_evidence
for each row execute function billing.validate_capture_status_observation_v1();

-- Ensure existing finalization records cannot be created without exact capture
-- evidence. This proposal intentionally blocks if a pre-existing finalization
-- would need an undocumented evidence backfill.
alter table billing.payment_finalizations
  add column capture_evidence_id uuid;

alter table billing.payment_finalizations
  add constraint payment_finalizations_capture_evidence_fk_v1
  foreign key (capture_evidence_id) references billing.payment_capture_evidence(id)
  on delete restrict;

alter table billing.payment_finalizations
  alter column capture_evidence_id set not null;

create or replace function billing.guard_payment_finalization_v1()
returns trigger
language plpgsql
set search_path = pg_catalog, billing
as $function$
declare
  tx record;
  receipt record;
  capture record;
  source_order record;
begin
  if tg_op <> 'INSERT' then
    raise exception 'payment finalization ledger is immutable'
      using errcode = '23514';
  end if;

  select t.order_id, t.provider_code, t.provider_account_key,
         t.provider_environment, t.provider_transaction_id, t.checkout_session_id, t.amount_minor, t.currency, t.status, t.verified_at
    into tx
    from billing.transactions t
   where t.id = new.transaction_id
   for update;

  select v.provider_code, v.provider_account_key, v.provider_environment,
         v.provider_event_row_id
    into receipt
    from billing.provider_event_verifications v
   where v.id = new.verification_receipt_id;

  select c.order_id, c.checkout_session_id, c.provider_event_row_id,
         c.verification_receipt_id, c.transaction_id, c.provider_code,
         c.provider_account_key, c.provider_environment,
         c.provider_transaction_id, c.captured_amount_minor, c.currency,
         c.normalized_capture_status
    into capture
    from billing.payment_capture_evidence c
   where c.id = new.capture_evidence_id
   for update;

  select o.provider_code, o.provider_account_key, o.provider_environment,
         o.amount_minor, o.currency, o.status
    into source_order
    from billing.orders o
   where o.id = new.order_id
   for update;

  if source_order.provider_code is null
     or capture.order_id is distinct from new.order_id
     or capture.transaction_id is distinct from new.transaction_id
     or tx.checkout_session_id is distinct from capture.checkout_session_id
     or capture.checkout_session_id is null
     or capture.verification_receipt_id is distinct from new.verification_receipt_id
     or receipt.provider_event_row_id is distinct from capture.provider_event_row_id
     or tx.order_id is distinct from new.order_id
     or tx.status is distinct from 'succeeded'
     or tx.verified_at is null
     or tx.provider_code is distinct from source_order.provider_code
     or tx.provider_account_key is distinct from source_order.provider_account_key
     or tx.provider_environment is distinct from source_order.provider_environment
     or tx.amount_minor is distinct from source_order.amount_minor
     or tx.currency is distinct from source_order.currency
     or capture.provider_code is distinct from source_order.provider_code
     or capture.provider_account_key is distinct from source_order.provider_account_key
     or capture.provider_environment is distinct from source_order.provider_environment
     or tx.provider_transaction_id is distinct from capture.provider_transaction_id
     or capture.checkout_session_id is null
     or capture.provider_transaction_id is distinct from tx.provider_transaction_id
     or capture.captured_amount_minor is distinct from source_order.amount_minor
     or capture.currency is distinct from source_order.currency
     or capture.normalized_capture_status is distinct from 'succeeded'
     or receipt.provider_code is distinct from source_order.provider_code
     or receipt.provider_account_key is distinct from source_order.provider_account_key
     or receipt.provider_environment is distinct from source_order.provider_environment then
    raise exception 'finalization lacks exact authenticated successful capture evidence'
      using errcode = '23514';
  end if;

  if source_order.status is distinct from 'paid' then
    raise exception 'finalization requires an exactly paid order'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

-- The existing trigger still calls the replaced guard function. Explicitly
-- revoke client execution on the trigger functions and deny client table access.
alter table billing.payment_capture_evidence enable row level security;

revoke all on table billing.payment_capture_evidence
  from public, anon, authenticated;
grant select, insert on table billing.payment_capture_evidence to service_role;
revoke update, delete, truncate on table billing.payment_capture_evidence from service_role;

revoke all on function billing.guard_payment_capture_evidence_v1()
  from public, anon, authenticated;
revoke all on function billing.validate_capture_status_observation_v1()
  from public, anon, authenticated;
revoke all on function billing.guard_payment_finalization_v1()
  from public, anon, authenticated;

commit;

-- Important: a finalizer must still lock and re-read the order, session,
-- transaction, event, receipt and evidence in a fixed order in one DB
-- transaction, then create the subscription and finalization atomically.
-- This proposal supplies relational gates; it does not implement a finalizer.
