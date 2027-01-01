-- NOVA PING Billing provider-account isolation v1.
-- Adds merchant-account and test/live scoping only. No webhook RPC, provider
-- verification, checkout, refund execution, or live provider integration.
-- Apply only after reviewing the dependent Billing PR chain.

create table billing.provider_accounts (
  id uuid primary key default gen_random_uuid(),
  provider_code text not null
    check (provider_code ~ '^[a-z][a-z0-9_]{1,47}$'),
  environment text not null
    check (environment in ('test', 'live')),
  -- Opaque merchant-account label/identifier, never a credential or secret.
  account_key text not null
    check (char_length(account_key) between 1 and 128),
  active boolean not null default false,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (provider_code, environment, account_key),
  unique (id, provider_code)
);

create trigger provider_accounts_set_updated_at
before update on billing.provider_accounts
for each row execute function billing.set_updated_at();

alter table billing.provider_accounts enable row level security;
create policy provider_accounts_deny_client_access
  on billing.provider_accounts for all to anon, authenticated
  using (false) with check (false);

revoke all on table billing.provider_accounts from public, anon, authenticated;
grant select, insert, update on table billing.provider_accounts to service_role;
revoke delete, truncate on table billing.provider_accounts from service_role;

create or replace function billing.guard_provider_account_identity_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.provider_code is distinct from old.provider_code
     or new.environment is distinct from old.environment
     or new.account_key is distinct from old.account_key
     or new.created_at is distinct from old.created_at then
    raise exception 'provider account identity is immutable; only active status may change'
      using errcode = '23514';
  end if;
  return new;
end;
$function$;

revoke all on function billing.guard_provider_account_identity_v1()
  from public, anon, authenticated;

create trigger provider_accounts_identity_immutable_v1
before update of provider_code, environment, account_key, created_at
on billing.provider_accounts
for each row execute function billing.guard_provider_account_identity_v1();

alter table billing.orders
  add column provider_account_id uuid;

alter table billing.transactions
  add column provider_account_id uuid;

alter table billing.provider_events
  add column provider_account_id uuid;

alter table billing.refunds
  add column provider_account_id uuid;

alter table billing.orders
  add constraint orders_provider_account_fkey
  foreign key (provider_account_id, provider_code)
  references billing.provider_accounts (id, provider_code)
  on update restrict on delete restrict;

alter table billing.transactions
  add constraint transactions_provider_account_fkey
  foreign key (provider_account_id, provider_code)
  references billing.provider_accounts (id, provider_code)
  on update restrict on delete restrict;

alter table billing.provider_events
  add constraint provider_events_provider_account_fkey
  foreign key (provider_account_id, provider_code)
  references billing.provider_accounts (id, provider_code)
  on update restrict on delete restrict;

alter table billing.refunds
  add constraint refunds_provider_account_fkey
  foreign key (provider_account_id)
  references billing.provider_accounts (id)
  on update restrict on delete restrict;

-- Keep legacy unscoped uniqueness for rows that predate account binding, while
-- making all account-bound identifiers unique only within their merchant account.
drop index billing.orders_provider_reference_unique;
create unique index orders_provider_reference_legacy_unique
  on billing.orders (provider_code, provider_reference)
  where provider_account_id is null
    and provider_code is not null and provider_reference is not null;
create unique index orders_provider_reference_account_unique
  on billing.orders (provider_account_id, provider_reference)
  where provider_account_id is not null and provider_reference is not null;

drop index billing.transactions_provider_transaction_unique;
create unique index transactions_provider_transaction_legacy_unique
  on billing.transactions (provider_code, provider_transaction_id)
  where provider_account_id is null and provider_transaction_id is not null;
create unique index transactions_provider_transaction_account_unique
  on billing.transactions (provider_account_id, provider_transaction_id)
  where provider_account_id is not null and provider_transaction_id is not null;

alter table billing.provider_events
  drop constraint provider_events_provider_code_provider_event_id_key;
create unique index provider_events_identity_legacy_unique
  on billing.provider_events (provider_code, provider_event_id)
  where provider_account_id is null;
create unique index provider_events_identity_account_unique
  on billing.provider_events (provider_account_id, provider_event_id)
  where provider_account_id is not null;

drop index billing.refunds_provider_refund_unique;
create unique index refunds_provider_refund_legacy_unique
  on billing.refunds (provider_refund_id)
  where provider_account_id is null and provider_refund_id is not null;
create unique index refunds_provider_refund_account_unique
  on billing.refunds (provider_account_id, provider_refund_id)
  where provider_account_id is not null and provider_refund_id is not null;

create or replace function billing.guard_provider_account_binding_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  account_provider_code text;
  account_is_active boolean;
  binding_changed boolean;
  parent_account_id uuid;
  parent_provider_code text;
begin
  if tg_op = 'INSERT' then
    binding_changed := true;
  else
    binding_changed := new.provider_account_id is distinct from old.provider_account_id;
    if old.provider_account_id is not null and binding_changed then
      raise exception 'provider account binding is immutable once assigned'
        using errcode = '23514';
    end if;
  end if;

  if tg_table_name = 'orders' then
    -- NULL account IDs are retained only for legacy compatibility. The private
    -- webhook RPC must refuse to process unbound provider records.
    null;
  elsif tg_table_name = 'transactions' then
    select o.provider_account_id, o.provider_code
      into parent_account_id, parent_provider_code
      from billing.orders o
     where o.id = new.order_id
     for share;
    if not found then
      raise exception 'billing order not found' using errcode = '23503';
    end if;
    if new.provider_account_id is distinct from parent_account_id
       or new.provider_code is distinct from parent_provider_code then
      raise exception 'transaction provider account must match its order'
        using errcode = '23514';
    end if;
  elsif tg_table_name = 'provider_events' then
    -- Legacy unbound events remain readable/deduplicated in the legacy index;
    -- new webhook processing must require a non-null account ID in its RPC.
    if new.order_id is not null then
      select o.provider_account_id, o.provider_code
        into parent_account_id, parent_provider_code
        from billing.orders o
       where o.id = new.order_id
       for share;
      if not found then
        raise exception 'billing order not found' using errcode = '23503';
      end if;
      if new.provider_account_id is distinct from parent_account_id
         or new.provider_code is distinct from parent_provider_code then
        raise exception 'provider event account must match its bound order'
          using errcode = '23514';
      end if;
    end if;
  elsif tg_table_name = 'refunds' then
    -- Legacy unbound refund IDs retain global uniqueness; webhook processing
    -- must require an account-bound refund and transaction.
    select t.provider_account_id, t.provider_code
      into parent_account_id, parent_provider_code
      from billing.transactions t
     where t.id = new.transaction_id
     for share;
    if not found then
      raise exception 'billing transaction not found' using errcode = '23503';
    end if;
    if new.provider_account_id is distinct from parent_account_id then
      raise exception 'refund provider account must match its transaction'
        using errcode = '23514';
    end if;
  end if;

  if new.provider_account_id is not null then
    select a.provider_code, a.active
      into account_provider_code, account_is_active
      from billing.provider_accounts a
     where a.id = new.provider_account_id
     for share;
    if not found then
      raise exception 'provider account not found' using errcode = '23503';
    end if;

    if tg_table_name = 'refunds' then
      if parent_provider_code is distinct from account_provider_code then
        raise exception 'refund provider account does not match its transaction provider'
          using errcode = '23514';
      end if;
    elsif new.provider_code is distinct from account_provider_code then
      raise exception 'provider code does not match merchant account'
        using errcode = '23514';
    end if;

    if binding_changed and account_is_active is not true then
      raise exception 'inactive provider account cannot receive new bindings'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

revoke all on function billing.guard_provider_account_binding_v1()
  from public, anon, authenticated;

create trigger orders_provider_account_guard_v1
before insert or update of provider_account_id, provider_code, provider_reference
on billing.orders
for each row execute function billing.guard_provider_account_binding_v1();

create trigger transactions_provider_account_guard_v1
before insert or update of provider_account_id, provider_code, provider_transaction_id, order_id
on billing.transactions
for each row execute function billing.guard_provider_account_binding_v1();

create trigger provider_events_provider_account_guard_v1
before insert or update of provider_account_id, provider_code, order_id
on billing.provider_events
for each row execute function billing.guard_provider_account_binding_v1();

create trigger refunds_provider_account_guard_v1
before insert or update of provider_account_id, provider_refund_id, transaction_id
on billing.refunds
for each row execute function billing.guard_provider_account_binding_v1();

comment on table billing.provider_accounts is
  'Non-secret provider merchant-account registry, scoped by provider and test/live environment.';
comment on column billing.provider_accounts.account_key is
  'Opaque provider merchant-account identifier; never store API keys, signing secrets, or credentials here.';
comment on column billing.orders.provider_account_id is
  'Merchant account identity for provider references; immutable once assigned.';
comment on column billing.transactions.provider_account_id is
  'Merchant account identity for provider transaction IDs; must match the parent order.';
comment on column billing.provider_events.provider_account_id is
  'Merchant account identity for event deduplication; NULL is retained for legacy rows and rejected by the webhook RPC.';
comment on column billing.refunds.provider_account_id is
  'Merchant account identity for provider refund IDs; must match the parent transaction.';
