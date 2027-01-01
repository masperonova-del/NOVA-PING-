-- PROPOSAL ONLY — refund provider identity scope v1.
-- Depends on:
--   1) Billing core + PR #126 + PR #131;
--   2) docs/billing/proposals/20261231_checkout_idempotency_sessions_v1.sql;
--   3) docs/billing/proposals/20261231_payment_proof_ledger_v1.sql.
-- Run only on disposable PostgreSQL 17 after reviewing provider identity semantics.
-- DO NOT place under supabase/migrations or apply to a live project.
--
-- Important: provider documentation has not been selected/verified. The existing
-- global refunds_provider_refund_unique index is deliberately retained as a
-- stricter compatibility backstop. Do not drop it until official provider docs
-- prove refund IDs are account/environment scoped rather than globally unique.

begin;

-- 1) Propagate the trusted parent transaction's immutable provider scope.
alter table billing.refunds
  add column provider_code text,
  add column provider_account_key text,
  add column provider_environment text;

-- Backfill only from the authoritative parent transaction. Never infer account
-- or environment from the webhook body or from a guessed provider default.
update billing.refunds r
   set provider_code = t.provider_code,
       provider_account_key = t.provider_account_key,
       provider_environment = t.provider_environment
  from billing.transactions t
 where t.id = r.transaction_id
   and r.provider_code is null
   and r.provider_account_key is null
   and r.provider_environment is null;

do $preflight$
begin
  if exists (
    select 1
      from billing.refunds r
      left join billing.transactions t on t.id = r.transaction_id
     where t.id is null
        or r.provider_code is null
        or r.provider_account_key is null
        or r.provider_environment is null
        or r.provider_code is distinct from t.provider_code
        or r.provider_account_key is distinct from t.provider_account_key
        or r.provider_environment is distinct from t.provider_environment
  ) then
    raise exception 'refund identity preflight failed: parent transaction scope is missing or inconsistent';
  end if;
end;
$preflight$;

alter table billing.refunds
  alter column provider_code set not null,
  alter column provider_account_key set not null,
  alter column provider_environment set not null;

alter table billing.refunds
  add constraint refunds_provider_code_format_v1
    check (provider_code ~ '^[a-z][a-z0-9_]{1,47}$'),
  add constraint refunds_provider_account_environment_pair_v1
    check (
      char_length(provider_account_key) between 1 and 128
      and provider_environment in ('sandbox', 'production')
    );

-- Keep the original global unique index until provider-specific identity scope
-- is proven. This scoped index is an additional guard/documented lookup key.
create unique index refunds_scoped_provider_identity_v1
  on billing.refunds (
    provider_code, provider_account_key, provider_environment, provider_refund_id
  )
  where provider_refund_id is not null;

create or replace function billing.enforce_refund_provider_scope_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_transaction record;
begin
  -- Parent transaction identity is immutable in PR #131. A non-locking read
  -- avoids taking a SHARE lock that could conflict with the reservation
  -- trigger's subsequent UPDATE lock on the same transaction row.
  select t.provider_code, t.provider_account_key, t.provider_environment,
         t.currency
    into source_transaction
    from billing.transactions t
   where t.id = new.transaction_id;

  if not found then
    raise exception 'refund parent transaction not found' using errcode = '23503';
  end if;

  if tg_op = 'INSERT' then
    -- Preserve compatibility with existing test fixtures and server writers:
    -- scope is derived from the parent transaction, never supplied by a client.
    if new.provider_code is null then
      new.provider_code := source_transaction.provider_code;
    end if;
    if new.provider_account_key is null then
      new.provider_account_key := source_transaction.provider_account_key;
    end if;
    if new.provider_environment is null then
      new.provider_environment := source_transaction.provider_environment;
    end if;
  elsif new.provider_code is distinct from old.provider_code
     or new.provider_account_key is distinct from old.provider_account_key
     or new.provider_environment is distinct from old.provider_environment then
    raise exception 'refund provider scope is immutable'
      using errcode = '23514';
  end if;

  if new.provider_code is distinct from source_transaction.provider_code
     or new.provider_account_key is distinct from source_transaction.provider_account_key
     or new.provider_environment is distinct from source_transaction.provider_environment then
    raise exception 'refund provider/account/environment does not match parent transaction'
      using errcode = '23514';
  end if;

  if new.currency is distinct from source_transaction.currency then
    raise exception 'refund currency does not match parent transaction'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.enforce_refund_provider_scope_v1()
  from public, anon, authenticated;

create trigger refunds_provider_scope_guard_v1
before insert or update of transaction_id, provider_code,
  provider_account_key, provider_environment, currency, provider_refund_id
on billing.refunds
for each row execute function billing.enforce_refund_provider_scope_v1();

-- 2) Persist the provider adapter's normalized refund facts on the immutable
-- event row. Raw-body digest and verifier receipt remain separate evidence.
alter table billing.provider_events
  add column normalized_event_type text,
  add column normalized_provider_refund_id text,
  add column normalized_refund_outcome text,
  add column provider_occurred_at timestamptz;

alter table billing.provider_events
  add constraint provider_events_normalized_type_format_v1
    check (
      normalized_event_type is null
      or normalized_event_type ~ '^[a-z][a-z0-9_.-]{1,95}$'
    ),
  add constraint provider_events_normalized_refund_fields_v1
    check (
      (normalized_provider_refund_id is null and normalized_refund_outcome is null)
      or
      (normalized_event_type is not null
        and normalized_provider_refund_id is not null
        and char_length(normalized_provider_refund_id) between 1 and 192
        and normalized_refund_outcome is not null
        and normalized_refund_outcome in ('succeeded', 'failed'))
    ),
  add constraint provider_events_refund_type_requires_identity_v1
    check (
      normalized_event_type not in ('refund.succeeded', 'refund.failed')
      or
      (normalized_provider_refund_id is not null
        and normalized_refund_outcome = case
          when normalized_event_type = 'refund.succeeded' then 'succeeded'
          else 'failed'
        end)
    );

create or replace function billing.guard_provider_event_normalized_refund_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if tg_op = 'UPDATE' then
    if old.normalized_event_type is not null
       and new.normalized_event_type is distinct from old.normalized_event_type then
      raise exception 'normalized provider event type is immutable once assigned'
        using errcode = '23514';
    end if;
    if old.normalized_provider_refund_id is not null
       and new.normalized_provider_refund_id is distinct from old.normalized_provider_refund_id then
      raise exception 'normalized provider refund ID is immutable once assigned'
        using errcode = '23514';
    end if;
    if old.normalized_refund_outcome is not null
       and new.normalized_refund_outcome is distinct from old.normalized_refund_outcome then
      raise exception 'normalized refund outcome is immutable once assigned'
        using errcode = '23514';
    end if;
    if old.provider_occurred_at is not null
       and new.provider_occurred_at is distinct from old.provider_occurred_at then
      raise exception 'provider event timestamp is immutable once assigned'
        using errcode = '23514';
    end if;
  end if;

  if new.normalized_event_type in ('refund.succeeded', 'refund.failed')
     and (new.normalized_provider_refund_id is null
       or new.normalized_refund_outcome is null) then
    raise exception 'normalized refund event requires refund identity and outcome'
      using errcode = '23514';
  end if;

  if new.normalized_event_type = 'refund.succeeded'
     and new.normalized_refund_outcome is distinct from 'succeeded' then
    raise exception 'refund success event outcome mismatch'
      using errcode = '23514';
  end if;

  if new.normalized_event_type = 'refund.failed'
     and new.normalized_refund_outcome is distinct from 'failed' then
    raise exception 'refund failure event outcome mismatch'
      using errcode = '23514';
  end if;

  if new.processing_status = 'processing'
     and (new.normalized_event_type is null
       or (new.normalized_event_type in ('refund.succeeded', 'refund.failed')
         and new.normalized_provider_refund_id is null)) then
    raise exception 'provider event cannot be processed before normalization'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.guard_provider_event_normalized_refund_v1()
  from public, anon, authenticated;

create trigger provider_events_normalized_refund_guard_v1
before insert or update of normalized_event_type, normalized_provider_refund_id,
  normalized_refund_outcome, provider_occurred_at, processing_status
on billing.provider_events
for each row execute function billing.guard_provider_event_normalized_refund_v1();

-- No callable refund RPC or privilege changes are included in this proposal.
-- Existing private-schema/RLS/table privileges remain unchanged.

commit;
