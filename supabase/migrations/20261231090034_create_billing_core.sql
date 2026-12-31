-- NOVA PING Billing core schema v1
-- No provider integration, live prices, or client write access is enabled here.

create schema if not exists billing;
revoke all on schema billing from public, anon, authenticated;
grant usage on schema billing to service_role;

create table billing.plans (
  id uuid primary key default gen_random_uuid(),
  code text not null unique check (code ~ '^[a-z][a-z0-9_]{1,47}$'),
  duration_days smallint not null check (duration_days in (7, 30, 365)),
  active boolean not null default false,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table billing.plan_prices (
  id uuid primary key default gen_random_uuid(),
  plan_id uuid not null references billing.plans(id) on delete restrict,
  market_code char(2) not null check (market_code ~ '^[A-Z]{2}$'),
  currency char(3) not null check (currency ~ '^[A-Z]{3}$'),
  amount_minor bigint not null check (amount_minor > 0),
  active boolean not null default false,
  valid_from timestamptz not null default now(),
  valid_until timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  check (valid_until is null or valid_until > valid_from)
);

create unique index plan_prices_one_active_market_currency
  on billing.plan_prices (plan_id, market_code, currency)
  where active;

create table billing.orders (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete restrict,
  plan_id uuid not null references billing.plans(id) on delete restrict,
  plan_code_snapshot text not null,
  duration_days_snapshot smallint not null check (duration_days_snapshot in (7, 30, 365)),
  market_code char(2) not null check (market_code ~ '^[A-Z]{2}$'),
  currency char(3) not null check (currency ~ '^[A-Z]{3}$'),
  amount_minor bigint not null check (amount_minor > 0),
  status text not null default 'created'
    check (status in ('created','pending','paid','failed','cancelled','expired','refunded')),
  idempotency_key text not null check (char_length(idempotency_key) between 16 and 128),
  provider_code text,
  provider_reference text,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null default (now() + interval '30 minutes'),
  paid_at timestamptz,
  updated_at timestamptz not null default now(),
  unique (user_id, idempotency_key),
  check (expires_at > created_at),
  check (paid_at is null or paid_at >= created_at)
);

create unique index orders_provider_reference_unique
  on billing.orders (provider_code, provider_reference)
  where provider_code is not null and provider_reference is not null;

create index orders_user_created_at_idx
  on billing.orders (user_id, created_at desc);

create table billing.transactions (
  id uuid primary key default gen_random_uuid(),
  order_id uuid not null references billing.orders(id) on delete restrict,
  provider_code text not null,
  provider_transaction_id text,
  amount_minor bigint not null check (amount_minor > 0),
  currency char(3) not null check (currency ~ '^[A-Z]{3}$'),
  status text not null
    check (status in ('pending','succeeded','failed','cancelled','refunded')),
  verified_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  check (verified_at is null or verified_at >= created_at)
);

create unique index transactions_provider_transaction_unique
  on billing.transactions (provider_code, provider_transaction_id)
  where provider_transaction_id is not null;

create index transactions_order_id_idx on billing.transactions (order_id);

create table billing.provider_events (
  id uuid primary key default gen_random_uuid(),
  provider_code text not null,
  provider_event_id text not null,
  order_id uuid references billing.orders(id) on delete restrict,
  payload_digest text not null check (payload_digest ~ '^[0-9a-f]{64}$'),
  metadata jsonb not null default '{}'::jsonb check (jsonb_typeof(metadata) = 'object'),
  processing_status text not null default 'received'
    check (processing_status in ('received','processing','processed','ignored','failed')),
  failure_code text,
  received_at timestamptz not null default now(),
  processed_at timestamptz,
  unique (provider_code, provider_event_id),
  check (processed_at is null or processed_at >= received_at)
);

create index provider_events_order_id_idx on billing.provider_events (order_id);
create index provider_events_unprocessed_idx
  on billing.provider_events (received_at)
  where processing_status in ('received','failed');

create table billing.subscriptions (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete restrict,
  plan_id uuid not null references billing.plans(id) on delete restrict,
  source_order_id uuid not null unique references billing.orders(id) on delete restrict,
  status text not null check (status in ('active','expired','revoked')),
  starts_at timestamptz not null,
  ends_at timestamptz not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  check (ends_at > starts_at)
);

create index subscriptions_user_ends_at_idx
  on billing.subscriptions (user_id, ends_at desc);

create table billing.refunds (
  id uuid primary key default gen_random_uuid(),
  transaction_id uuid not null references billing.transactions(id) on delete restrict,
  provider_refund_id text,
  amount_minor bigint not null check (amount_minor > 0),
  currency char(3) not null check (currency ~ '^[A-Z]{3}$'),
  status text not null default 'requested'
    check (status in ('requested','pending','succeeded','failed')),
  reason_code text not null check (char_length(reason_code) between 2 and 64),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create unique index refunds_provider_refund_unique
  on billing.refunds (provider_refund_id)
  where provider_refund_id is not null;

create index refunds_transaction_id_idx on billing.refunds (transaction_id);

create or replace function billing.set_updated_at()
returns trigger
language plpgsql
set search_path = pg_catalog
as $$
begin
  new.updated_at := pg_catalog.now();
  return new;
end;
$$;

revoke all on function billing.set_updated_at() from public, anon, authenticated;

create trigger plans_set_updated_at before update on billing.plans
  for each row execute function billing.set_updated_at();
create trigger plan_prices_set_updated_at before update on billing.plan_prices
  for each row execute function billing.set_updated_at();
create trigger orders_set_updated_at before update on billing.orders
  for each row execute function billing.set_updated_at();
create trigger transactions_set_updated_at before update on billing.transactions
  for each row execute function billing.set_updated_at();
create trigger subscriptions_set_updated_at before update on billing.subscriptions
  for each row execute function billing.set_updated_at();
create trigger refunds_set_updated_at before update on billing.refunds
  for each row execute function billing.set_updated_at();

alter table billing.plans enable row level security;
alter table billing.plan_prices enable row level security;
alter table billing.orders enable row level security;
alter table billing.transactions enable row level security;
alter table billing.provider_events enable row level security;
alter table billing.subscriptions enable row level security;
alter table billing.refunds enable row level security;

create policy orders_read_own
  on billing.orders for select to authenticated
  using ((select auth.uid()) = user_id);

create policy subscriptions_read_own
  on billing.subscriptions for select to authenticated
  using ((select auth.uid()) = user_id);

revoke all on all tables in schema billing from public, anon, authenticated;
grant all on all tables in schema billing to service_role;

insert into billing.plans (code, duration_days, active)
values ('weekly', 7, false), ('monthly', 30, false), ('annual', 365, false)
on conflict (code) do nothing;

do $$
begin
  if (select count(*) from billing.plans) <> 3 then
    raise exception 'Billing plan seed verification failed';
  end if;
  if exists (
    select 1 from pg_tables
    where schemaname = 'billing'
      and tablename in ('plans','plan_prices','orders','transactions','provider_events','subscriptions','refunds')
      and rowsecurity is not true
  ) then
    raise exception 'RLS verification failed';
  end if;
end;
$$;
