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
-- stricter compatibility backstop. Do not drop it until an official provider
-- contract proves refund IDs are account/environment scoped rather than global.

begin;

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

-- This scoped index documents/enforces the intended identity tuple. The
-- pre-existing global unique index remains stricter until provider docs prove
-- that relaxing it is safe.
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
  select t.provider_code, t.provider_account_key, t.provider_environment,
         t.amount_minor, t.currency
    into source_transaction
    from billing.transactions t
   where t.id = new.transaction_id
   for share;

  if not found then
    raise exception 'refund parent transaction not found' using errcode = '23503';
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

  if new.provider_refund_id is not null
     and (new.provider_code is null
       or new.provider_account_key is null
       or new.provider_environment is null) then
    raise exception 'provider refund identity requires complete provider scope'
      using errcode = '23514';
  end if;

  if tg_op = 'UPDATE'
     and (new.provider_code is distinct from old.provider_code
       or new.provider_account_key is distinct from old.provider_account_key
       or new.provider_environment is distinct from old.provider_environment) then
    raise exception 'refund provider scope is immutable'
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

-- This proposal intentionally adds no grants and no callable RPC. Existing
-- private-schema/RLS/table privileges remain unchanged.

commit;
