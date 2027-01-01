-- PROPOSAL ONLY — NOVA PAY payment proof ledger v1.
-- Depends on Billing core + integrity + state transitions + hardening v2,
-- plus docs/billing/proposals/20261231_checkout_idempotency_sessions_v1.sql.
-- NEVER apply to a live Supabase project. Disposable PostgreSQL validation only.
-- This schema records claims made by a trusted verifier; it does NOT verify
-- provider signatures. Cryptographic verification remains server-side and
-- provider-specific, using the exact official provider specification.

begin;

-- 1) Propagate immutable provider account/environment identity to the ledgers.
alter table billing.provider_events
  add column provider_account_key text,
  add column provider_environment text;

alter table billing.transactions
  add column provider_account_key text,
  add column provider_environment text;

alter table billing.provider_events
  add constraint provider_events_account_environment_pair_v1
  check (
    (provider_account_key is null and provider_environment is null)
    or
    (provider_account_key is not null
      and char_length(provider_account_key) between 1 and 128
      and provider_environment in ('sandbox', 'production'))
  );

alter table billing.transactions
  add constraint transactions_account_environment_pair_v1
  check (
    (provider_account_key is null and provider_environment is null)
    or
    (provider_account_key is not null
      and char_length(provider_account_key) between 1 and 128
      and provider_environment in ('sandbox', 'production'))
  );

-- Legacy rows remain nullable. New evidence-bearing rows must have both fields.
-- Preserve the existing stricter order/session matching triggers and add
-- account/environment checks to the relevant event and transaction paths.

-- Refuse destructive uniqueness-scope changes while legacy provider identities
-- remain unclassified. No implicit backfill or identity guessing is permitted.
do $preflight$
begin
  if exists (
    select 1 from billing.orders
     where provider_code is not null and provider_reference is not null
       and (provider_account_key is null or provider_environment is null)
  ) then
    raise exception 'preflight failed: classify/backfill legacy order provider identities first';
  end if;
  if exists (
    select 1 from billing.transactions
     where provider_account_key is null or provider_environment is null
  ) then
    raise exception 'preflight failed: classify/backfill all legacy transaction provider identities first';
  end if;
  if exists (
    select 1 from billing.provider_events
     where provider_account_key is null or provider_environment is null
  ) then
    raise exception 'preflight failed: classify/backfill legacy provider event identities first';
  end if;
end;
$preflight$;

-- Every persisted provider event and transaction must now carry a trusted
-- account/environment binding. Orders may remain unbound only before checkout.
alter table billing.provider_events
  alter column provider_account_key set not null,
  alter column provider_environment set not null;

alter table billing.transactions
  alter column provider_account_key set not null,
  alter column provider_environment set not null;

-- Replace provider-only uniqueness with account/environment-scoped identities.
-- This migration intentionally fails if duplicate scoped identities exist;
-- classify them before applying rather than silently deleting or rewriting rows.
alter table billing.provider_events
  drop constraint provider_events_provider_code_provider_event_id_key;

create unique index provider_events_scoped_identity_v1
  on billing.provider_events (
    provider_code, provider_account_key, provider_environment, provider_event_id
  )
  where provider_account_key is not null and provider_environment is not null;

drop index billing.transactions_provider_transaction_unique;
create unique index transactions_scoped_provider_identity_v1
  on billing.transactions (
    provider_code, provider_account_key, provider_environment, provider_transaction_id
  )
  where provider_transaction_id is not null
    and provider_account_key is not null
    and provider_environment is not null;

drop index billing.orders_provider_reference_unique;
create unique index orders_scoped_provider_reference_v1
  on billing.orders (
    provider_code, provider_account_key, provider_environment, provider_reference
  )
  where provider_code is not null
    and provider_account_key is not null
    and provider_environment is not null
    and provider_reference is not null;

-- 2) Immutable receipt of successful provider-authentication verification.
-- One receipt per accepted event. Failed auth attempts belong in a separate
-- restricted security log with bounded retention, not in the financial ledger.
create table billing.provider_event_verifications (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  provider_event_row_id uuid not null unique
    references billing.provider_events(id) on delete restrict,
  provider_code text not null,
  provider_account_key text not null
    check (char_length(provider_account_key) between 1 and 128),
  provider_environment text not null
    check (provider_environment in ('sandbox', 'production')),
  verifier_name text not null
    check (verifier_name ~ '^[a-z][a-z0-9_]{1,63}$'),
  verifier_version text not null
    check (char_length(verifier_version) between 1 and 64),
  authentication_scheme text not null
    check (char_length(authentication_scheme) between 1 and 96),
  key_version_id text
    check (key_version_id is null or char_length(key_version_id) between 1 and 128),
  raw_body_sha256 text not null
    check (raw_body_sha256 ~ '^[0-9a-f]{64}$'),
  provider_timestamp timestamptz,
  verified_at timestamptz not null,
  created_at timestamptz not null default pg_catalog.now(),
  unique (id, provider_code, provider_account_key, provider_environment)
);

create or replace function billing.guard_provider_event_verification_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  event_row record;
begin
  if tg_op <> 'INSERT' then
    raise exception 'provider verification receipts are append-only'
      using errcode = '23514';
  end if;

  select e.provider_code, e.provider_account_key, e.provider_environment,
         e.payload_digest
    into event_row
    from billing.provider_events e
   where e.id = new.provider_event_row_id;

  if not found
     or event_row.provider_code is distinct from new.provider_code
     or event_row.provider_account_key is distinct from new.provider_account_key
     or event_row.provider_environment is distinct from new.provider_environment
     or event_row.payload_digest is distinct from new.raw_body_sha256 then
    raise exception 'verification receipt does not match the persisted provider event'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger provider_event_verifications_guard_v1
before insert or update or delete on billing.provider_event_verifications
for each row execute function billing.guard_provider_event_verification_v1();

-- 3) Append-only provider status observations. These are point-in-time evidence,
-- not mutable transaction state and not proof of signature verification.
create table billing.provider_status_observations (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  provider_code text not null,
  provider_account_key text not null
    check (char_length(provider_account_key) between 1 and 128),
  provider_environment text not null
    check (provider_environment in ('sandbox', 'production')),
  provider_transaction_id text not null
    check (char_length(provider_transaction_id) between 1 and 192),
  provider_session_reference text,
  lookup_correlation_id text
    check (lookup_correlation_id is null or char_length(lookup_correlation_id) <= 128),
  adapter_name text not null
    check (adapter_name ~ '^[a-z][a-z0-9_]{1,63}$'),
  adapter_version text not null
    check (char_length(adapter_version) between 1 and 64),
  response_authentication_context text not null
    check (char_length(response_authentication_context) between 1 and 96),
  response_key_version_id text
    check (response_key_version_id is null or char_length(response_key_version_id) between 1 and 128),
  normalized_status text not null
    check (normalized_status in ('pending', 'succeeded', 'failed', 'cancelled', 'unknown')),
  amount_minor bigint check (amount_minor is null or amount_minor > 0),
  currency char(3) check (currency is null or currency ~ '^[A-Z]{3}$'),
  response_digest text
    check (response_digest is null or response_digest ~ '^[0-9a-f]{64}$'),
  observed_at timestamptz not null,
  recorded_at timestamptz not null default pg_catalog.now(),
  outcome text not null
    check (outcome in ('matched', 'mismatch', 'pending', 'unavailable', 'manual_review')),
  check (outcome <> 'matched' or (amount_minor is not null and currency is not null))
);

create index provider_status_observations_identity_v1
  on billing.provider_status_observations (
    provider_code, provider_account_key, provider_environment,
    provider_transaction_id, observed_at desc
  );

create or replace function billing.prevent_proof_ledger_mutation_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  raise exception 'payment proof evidence is append-only'
    using errcode = '23514';
end;
$function$;

create trigger provider_status_observations_no_mutation_v1
before update or delete on billing.provider_status_observations
for each row execute function billing.prevent_proof_ledger_mutation_v1();

-- 4) Bind the financial transaction to the exact account/environment and
-- require a matching order. This is relational consistency, not authenticity.
create or replace function billing.enforce_transaction_provider_scope_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_order record;
begin
  select o.provider_code, o.provider_account_key, o.provider_environment,
         o.amount_minor, o.currency
    into source_order
    from billing.orders o
   where o.id = new.order_id;

  if not found then
    raise exception 'transaction order not found' using errcode = '23503';
  end if;

  if new.status in ('succeeded', 'refunded')
     and (new.provider_account_key is null or new.provider_environment is null) then
    raise exception 'successful transaction requires provider account/environment evidence'
      using errcode = '23514';
  end if;

  if new.provider_account_key is not null
     and (new.provider_code is distinct from source_order.provider_code
       or new.provider_account_key is distinct from source_order.provider_account_key
       or new.provider_environment is distinct from source_order.provider_environment) then
    raise exception 'transaction provider account/environment does not match order'
      using errcode = '23514';
  end if;

  if new.amount_minor is distinct from source_order.amount_minor
     or new.currency is distinct from source_order.currency then
    raise exception 'transaction amount/currency does not match order'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger transactions_provider_scope_guard_v1
before insert or update of order_id, provider_code, provider_account_key,
  provider_environment, amount_minor, currency
on billing.transactions
for each row execute function billing.enforce_transaction_provider_scope_v1();

-- Event account/environment must match both the bound order and checkout attempt.
create or replace function billing.enforce_provider_event_scope_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_order record;
  source_session record;
begin
  if tg_op = 'UPDATE'
     and ((old.provider_account_key is not null
         and new.provider_account_key is distinct from old.provider_account_key)
       or (old.provider_environment is not null
         and new.provider_environment is distinct from old.provider_environment)) then
    raise exception 'provider event account/environment identity is immutable once assigned'
      using errcode = '23514';
  end if;

  -- Authenticated but not-yet-correlated events retain their scoped provider
  -- identity and can be quarantined; order/session matching is deferred.
  if new.order_id is null then
    return new;
  end if;

  select o.provider_code, o.provider_account_key, o.provider_environment
    into source_order
    from billing.orders o
   where o.id = new.order_id;

  if not found
     or new.provider_code is distinct from source_order.provider_code
     or new.provider_account_key is distinct from source_order.provider_account_key
     or new.provider_environment is distinct from source_order.provider_environment then
    raise exception 'provider event account/environment does not match order'
      using errcode = '23514';
  end if;

  if new.checkout_session_id is not null then
    select s.order_id, s.provider_code, s.provider_account_key, s.provider_environment
      into source_session
      from billing.checkout_sessions s
     where s.id = new.checkout_session_id;

    if not found
       or source_session.order_id is distinct from new.order_id
       or source_session.provider_code is distinct from new.provider_code
       or source_session.provider_account_key is distinct from new.provider_account_key
       or source_session.provider_environment is distinct from new.provider_environment then
      raise exception 'provider event does not match checkout attempt account/environment'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create trigger provider_events_provider_scope_guard_v1
before insert or update of order_id, checkout_session_id, provider_code,
  provider_account_key, provider_environment
on billing.provider_events
for each row execute function billing.enforce_provider_event_scope_v1();

-- 5) Durable one-time finalization ledger. The unique order and capture keys
-- prevent a second finalization record; subscription source_order_id already
-- provides a second uniqueness backstop.
create table billing.payment_finalizations (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  order_id uuid not null unique
    references billing.orders(id) on delete restrict,
  transaction_id uuid not null unique
    references billing.transactions(id) on delete restrict,
  verification_receipt_id uuid not null
    references billing.provider_event_verifications(id) on delete restrict,
  finalized_at timestamptz not null,
  finalizer_name text not null
    check (finalizer_name ~ '^[a-z][a-z0-9_]{1,63}$'),
  finalizer_version text not null
    check (char_length(finalizer_version) between 1 and 64),
  created_at timestamptz not null default pg_catalog.now()
);

create or replace function billing.guard_payment_finalization_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  tx record;
  receipt record;
  source_order record;
begin
  if tg_op <> 'INSERT' then
    raise exception 'payment finalization ledger is immutable'
      using errcode = '23514';
  end if;

  select t.order_id, t.provider_code, t.provider_account_key,
         t.provider_environment, t.amount_minor, t.currency, t.status, t.verified_at
    into tx
    from billing.transactions t
   where t.id = new.transaction_id;

  select v.provider_code, v.provider_account_key, v.provider_environment,
         e.order_id
    into receipt
    from billing.provider_event_verifications v
    join billing.provider_events e on e.id = v.provider_event_row_id
   where v.id = new.verification_receipt_id;

  select o.provider_code, o.provider_account_key, o.provider_environment,
         o.amount_minor, o.currency, o.status
    into source_order
    from billing.orders o
   where o.id = new.order_id
   for update;

  if not found
     or tx.order_id is distinct from new.order_id
     or tx.status not in ('succeeded', 'refunded')
     or tx.verified_at is null
     or tx.provider_code is distinct from source_order.provider_code
     or tx.provider_account_key is distinct from source_order.provider_account_key
     or tx.provider_environment is distinct from source_order.provider_environment
     or tx.amount_minor is distinct from source_order.amount_minor
     or tx.currency is distinct from source_order.currency
     or receipt.order_id is distinct from new.order_id
     or receipt.provider_code is distinct from source_order.provider_code
     or receipt.provider_account_key is distinct from source_order.provider_account_key
     or receipt.provider_environment is distinct from source_order.provider_environment then
    raise exception 'finalization does not have a matching verified capture and evidence receipt'
      using errcode = '23514';
  end if;

  if source_order.status not in ('paid', 'refunded') then
    raise exception 'finalization requires order paid/refunded in the same transaction'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger payment_finalizations_guard_v1
before insert or update or delete on billing.payment_finalizations
for each row execute function billing.guard_payment_finalization_v1();

-- The finalization record is accepted only if the entitlement exists by commit.
-- Deferred evaluation permits order/capture/subscription/finalization to be
-- written atomically in one transaction, but rejects partial finalization.
create or replace function billing.validate_finalization_entitlement_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if not exists (
    select 1
      from billing.subscriptions s
     where s.source_order_id = new.order_id
  ) then
    raise exception 'payment finalization requires its source-order entitlement'
      using errcode = '23514';
  end if;
  return null;
end;
$function$;

create constraint trigger payment_finalization_entitlement_v1
after insert on billing.payment_finalizations
deferrable initially deferred
for each row execute function billing.validate_finalization_entitlement_v1();


-- 6) Access: private server-only evidence. RLS is defense in depth; no client
-- role receives table privileges. Service-role access is still a privileged
-- server boundary and must be limited to trusted backend code.
alter table billing.provider_event_verifications enable row level security;
alter table billing.provider_status_observations enable row level security;
alter table billing.payment_finalizations enable row level security;

revoke all on table billing.provider_event_verifications
  from public, anon, authenticated;
revoke all on table billing.provider_status_observations
  from public, anon, authenticated;
revoke all on table billing.payment_finalizations
  from public, anon, authenticated;

grant select, insert on table billing.provider_event_verifications to service_role;
grant select, insert on table billing.provider_status_observations to service_role;
grant select on table billing.payment_finalizations to service_role;
-- Finalization writes are reserved to the SECURITY DEFINER finalizer. The
-- function owner performs the INSERT; service_role must not bypass its
-- six-identifier atomic evidence and entitlement protocol.
revoke insert, update, delete, truncate on table billing.payment_finalizations
  from service_role;

revoke update, delete, truncate on table billing.provider_event_verifications from service_role;
revoke update, delete, truncate on table billing.provider_status_observations from service_role;
revoke update, delete, truncate on table billing.payment_finalizations from service_role;

revoke all on function billing.guard_provider_event_verification_v1()
  from public, anon, authenticated;
revoke all on function billing.prevent_proof_ledger_mutation_v1()
  from public, anon, authenticated;
revoke all on function billing.enforce_transaction_provider_scope_v1()
  from public, anon, authenticated;
revoke all on function billing.enforce_provider_event_scope_v1()
  from public, anon, authenticated;
revoke all on function billing.validate_finalization_entitlement_v1()
  from public, anon, authenticated;
revoke all on function billing.guard_payment_finalization_v1()
  from public, anon, authenticated;

commit;

-- IMPLEMENTATION WARNING:
-- The verifier must authenticate the exact raw request bytes before inserting
-- provider_events/provider_event_verifications. The verifier must derive
-- provider account/environment from trusted server configuration, never from
-- untrusted payload fields. A privileged service_role can still forge rows;
-- isolate that credential and expose no client-callable write RPC.
