-- NOVA PING Billing integrity v1.
-- Enforces ownership, plan snapshots, full-payment matching and refund reservation.
-- No payment provider, webhook, checkout or financial write endpoint is introduced.
-- Partial payments are intentionally unsupported in v1: a successful transaction
-- must match the order's full amount and currency.

-- Preserve the exact plan identity/snapshot referenced by an order.
alter table billing.plans
  add constraint plans_id_code_duration_unique
  unique (id, code, duration_days);

alter table billing.orders
  add constraint orders_plan_snapshot_fkey
  foreign key (plan_id, plan_code_snapshot, duration_days_snapshot)
  references billing.plans (id, code, duration_days)
  on update restrict on delete restrict;

-- A refund request needs its own stable idempotency key before a provider ID exists.
-- This migration intentionally fails if legacy refund rows exist without a safe backfill.
alter table billing.refunds
  add column idempotency_key text not null
  check (char_length(idempotency_key) between 16 and 128);

create unique index refunds_transaction_idempotency_unique
  on billing.refunds (transaction_id, idempotency_key);

-- A subscription must reference the same owner and plan as its source order.
alter table billing.orders
  add constraint orders_id_user_plan_unique
  unique (id, user_id, plan_id);

alter table billing.subscriptions
  add constraint subscriptions_source_order_owner_plan_fkey
  foreign key (source_order_id, user_id, plan_id)
  references billing.orders (id, user_id, plan_id)
  on update restrict on delete restrict;

-- Updating this version on every refund reservation creates a real row-version
-- conflict for concurrent transactions, including stricter isolation levels.
alter table billing.transactions
  add column refund_reservation_version bigint not null default 0
  check (refund_reservation_version >= 0);

-- A single order cannot have multiple successful captures.
create unique index transactions_one_capture_per_order_v1
  on billing.transactions (order_id)
  where status in ('succeeded', 'refunded');

create or replace function billing.prevent_order_terms_rewrite_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if (new.amount_minor is distinct from old.amount_minor
      or new.currency is distinct from old.currency
      or new.provider_code is distinct from old.provider_code
      or new.provider_reference is distinct from old.provider_reference)
     and (
       old.status = 'paid'
       or exists (select 1 from billing.transactions t where t.order_id = old.id)
       or exists (select 1 from billing.provider_events e where e.order_id = old.id)
     ) then
    raise exception 'order financial terms are immutable after payment activity begins' using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.prevent_order_terms_rewrite_v1() from public, anon, authenticated;

create trigger orders_financial_terms_immutable_v1
before update of amount_minor, currency, provider_code, provider_reference
on billing.orders
for each row execute function billing.prevent_order_terms_rewrite_v1();

create or replace function billing.enforce_transaction_matches_order_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_order record;
begin
  select o.amount_minor, o.currency, o.provider_code, o.provider_reference
    into source_order
    from billing.orders as o
   where o.id = new.order_id
   for share;

  if not found then
    raise exception 'billing order not found' using errcode = '23503';
  end if;

  if source_order.provider_code is null
     or new.provider_code is distinct from source_order.provider_code then
    raise exception 'transaction provider does not match order' using errcode = '23514';
  end if;

  if new.status in ('succeeded', 'refunded')
     and (new.provider_transaction_id is null or source_order.provider_reference is null) then
    raise exception 'successful capture requires provider transaction and order references' using errcode = '23514';
  end if;

  if new.amount_minor is distinct from source_order.amount_minor
     or new.currency is distinct from source_order.currency then
    raise exception 'transaction amount or currency does not match order' using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.enforce_transaction_matches_order_v1() from public, anon, authenticated;

create trigger transactions_match_order_v1
before insert or update of order_id, provider_code, amount_minor, currency
on billing.transactions
for each row execute function billing.enforce_transaction_matches_order_v1();

create or replace function billing.enforce_provider_event_order_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_provider_code text;
begin
  if new.order_id is null then
    return new;
  end if;

  select o.provider_code
    into source_provider_code
    from billing.orders as o
   where o.id = new.order_id
   for share;

  if not found then
    raise exception 'billing order not found' using errcode = '23503';
  end if;

  if source_provider_code is null
     or new.provider_code is distinct from source_provider_code then
    raise exception 'provider event does not match order provider' using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.enforce_provider_event_order_v1() from public, anon, authenticated;

create trigger provider_events_match_order_v1
before insert or update of order_id, provider_code
on billing.provider_events
for each row execute function billing.enforce_provider_event_order_v1();

create or replace function billing.enforce_subscription_source_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_order record;
begin
  select o.status, o.paid_at, o.duration_days_snapshot
    into source_order
    from billing.orders as o
   where o.id = new.source_order_id
   for share;

  if not found then
    raise exception 'billing source order not found' using errcode = '23503';
  end if;

  if source_order.status <> 'paid' or source_order.paid_at is null then
    raise exception 'subscription source order is not paid' using errcode = '23514';
  end if;

  if new.ends_at <> new.starts_at + pg_catalog.make_interval(days => source_order.duration_days_snapshot::integer) then
    raise exception 'subscription duration does not match source order snapshot' using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.enforce_subscription_source_v1() from public, anon, authenticated;

create trigger subscriptions_validate_source_v1
before insert or update of source_order_id, starts_at, ends_at, status
on billing.subscriptions
for each row execute function billing.enforce_subscription_source_v1();

create or replace function billing.enforce_refund_reservation_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  source_transaction record;
  reserved_amount numeric;
begin
  -- Serialize all refund reservations for one transaction. This prevents two
  -- concurrent requests from independently observing the same remaining balance.
  update billing.transactions as t
     set refund_reservation_version = t.refund_reservation_version + 1
   where t.id = new.transaction_id
   returning t.amount_minor, t.currency, t.status
        into source_transaction;

  if not found then
    raise exception 'billing transaction not found' using errcode = '23503';
  end if;

  if source_transaction.status <> 'succeeded' then
    raise exception 'refund requires a succeeded transaction' using errcode = '23514';
  end if;

  if new.currency is distinct from source_transaction.currency then
    raise exception 'refund currency does not match transaction' using errcode = '23514';
  end if;

  select coalesce(sum(r.amount_minor), 0)
    into reserved_amount
    from billing.refunds as r
   where r.transaction_id = new.transaction_id
     and r.status in ('requested', 'pending', 'succeeded')
     and r.id is distinct from new.id;

  if new.status in ('requested', 'pending', 'succeeded')
     and (reserved_amount > source_transaction.amount_minor
          or new.amount_minor > source_transaction.amount_minor - reserved_amount) then
    raise exception 'refund reservations exceed captured transaction amount' using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.enforce_refund_reservation_v1() from public, anon, authenticated;

create trigger refunds_reserve_amount_v1
before insert or update of transaction_id, amount_minor, currency, status
on billing.refunds
for each row execute function billing.enforce_refund_reservation_v1();

-- Internal trigger functions are not callable as RPCs; execution is through triggers.
