-- NOVA PING Billing hardening v2.
-- Adds immutable financial identity bindings and deferred consistency checks for
-- success/refund states inserted directly rather than reached through UPDATE.
-- This remains schema protection only: no provider, webhook, checkout, worker,
-- outbox, or real payment execution is introduced.

create or replace function billing.guard_order_identity_immutability_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.user_id is distinct from old.user_id
     or new.plan_id is distinct from old.plan_id
     or new.plan_code_snapshot is distinct from old.plan_code_snapshot
     or new.duration_days_snapshot is distinct from old.duration_days_snapshot
     or new.market_code is distinct from old.market_code
     or new.amount_minor is distinct from old.amount_minor
     or new.currency is distinct from old.currency
     or new.idempotency_key is distinct from old.idempotency_key
     or new.created_at is distinct from old.created_at
     or new.expires_at is distinct from old.expires_at then
    raise exception 'order identity, price snapshot, idempotency key and lifecycle timestamps are immutable'
      using errcode = '23514';
  end if;

  if old.provider_code is not null
     and new.provider_code is distinct from old.provider_code then
    raise exception 'order provider identity is immutable once assigned'
      using errcode = '23514';
  end if;

  if old.provider_reference is not null
     and new.provider_reference is distinct from old.provider_reference then
    raise exception 'order provider reference is immutable once assigned'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger orders_identity_immutable_v2
before update of user_id, plan_id, plan_code_snapshot, duration_days_snapshot, market_code,
  amount_minor, currency, idempotency_key, created_at, expires_at, provider_code, provider_reference
on billing.orders
for each row execute function billing.guard_order_identity_immutability_v2();

create or replace function billing.guard_transaction_identity_immutability_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.order_id is distinct from old.order_id
     or new.provider_code is distinct from old.provider_code
     or new.amount_minor is distinct from old.amount_minor
     or new.currency is distinct from old.currency
     or new.created_at is distinct from old.created_at then
    raise exception 'transaction order, financial identity and creation timestamp are immutable'
      using errcode = '23514';
  end if;

  if old.provider_transaction_id is not null
     and new.provider_transaction_id is distinct from old.provider_transaction_id then
    raise exception 'provider transaction identity is immutable once assigned'
      using errcode = '23514';
  end if;

  if old.verified_at is not null and new.verified_at is distinct from old.verified_at then
    raise exception 'transaction verification timestamp is immutable once assigned'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger transactions_identity_immutable_v2
before update of order_id, provider_code, provider_transaction_id, amount_minor, currency, verified_at, created_at
on billing.transactions
for each row execute function billing.guard_transaction_identity_immutability_v2();

create or replace function billing.guard_provider_event_order_binding_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if old.order_id is not null and new.order_id is distinct from old.order_id then
    raise exception 'provider event order binding is immutable once assigned'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger provider_events_order_binding_immutable_v2
before update of order_id on billing.provider_events
for each row execute function billing.guard_provider_event_order_binding_v2();

create or replace function billing.guard_subscription_period_immutability_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.user_id is distinct from old.user_id
     or new.plan_id is distinct from old.plan_id
     or new.source_order_id is distinct from old.source_order_id
     or new.starts_at is distinct from old.starts_at
     or new.ends_at is distinct from old.ends_at
     or new.created_at is distinct from old.created_at then
    raise exception 'subscription owner, plan, source order, entitlement period and creation timestamp are immutable'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger subscriptions_period_immutable_v2
before update of user_id, plan_id, source_order_id, starts_at, ends_at, created_at
on billing.subscriptions
for each row execute function billing.guard_subscription_period_immutability_v2();

create or replace function billing.validate_initial_success_state_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  target_order_id uuid;
  target_amount bigint;
  successful_refunds numeric;
begin
  if tg_table_name = 'orders' then
    if new.status = 'paid' then
      if new.paid_at is null or not exists (
        select 1 from billing.transactions t
         where t.order_id = new.id and t.status = 'succeeded'
      ) then
        raise exception 'paid order requires a successful capture transaction'
          using errcode = '23514';
      end if;
    elsif new.status = 'refunded' then
      select coalesce(sum(r.amount_minor), 0)
        into successful_refunds
        from billing.transactions t
        join billing.refunds r on r.transaction_id = t.id
       where t.order_id = new.id and r.status = 'succeeded';

      if successful_refunds <> new.amount_minor
         or not exists (
           select 1 from billing.transactions t
            where t.order_id = new.id and t.status = 'refunded'
         ) then
        raise exception 'refunded order requires a fully refunded capture'
          using errcode = '23514';
      end if;
    end if;

  elsif tg_table_name = 'transactions' then
    if new.status = 'succeeded' then
      -- Capture verification is required here. The order's own transition guard
      -- independently prevents it from becoming paid without this succeeded row.
      -- Keeping the capture row valid while the order is pending also supports
      -- reconciliation of a provider success whose local order finalization lagged.
      if new.verified_at is null then
        raise exception 'successful transaction requires a verification timestamp'
          using errcode = '23514';
      end if;
    elsif new.status = 'refunded' then
      select coalesce(sum(r.amount_minor), 0)
        into successful_refunds
        from billing.refunds r
       where r.transaction_id = new.id and r.status = 'succeeded';

      if successful_refunds <> new.amount_minor
         or not exists (
           select 1 from billing.orders o
            where o.id = new.order_id and o.status = 'refunded'
         ) then
        raise exception 'refunded transaction requires full successful refunds and a refunded order'
          using errcode = '23514';
      end if;
    end if;

  elsif tg_table_name = 'provider_events' then
    if new.processing_status = 'processed' and new.processed_at is null then
      raise exception 'terminal provider event requires processed_at'
        using errcode = '23514';
    end if;
  end if;

  return null;
end;
$function$;

-- Deferred checks permit a trusted server transaction to insert/update related
-- order and capture rows in either order, while rejecting inconsistent commits.
create constraint trigger orders_success_state_v2
after insert or update of status, paid_at on billing.orders
deferrable initially deferred
for each row execute function billing.validate_initial_success_state_v2();

create constraint trigger transactions_success_state_v2
after insert or update of status, verified_at on billing.transactions
deferrable initially deferred
for each row execute function billing.validate_initial_success_state_v2();

create constraint trigger provider_events_terminal_state_v2
after insert or update of processing_status, processed_at on billing.provider_events
deferrable initially deferred
for each row execute function billing.validate_initial_success_state_v2();

revoke all on function billing.guard_order_identity_immutability_v2() from public, anon, authenticated;
revoke all on function billing.guard_transaction_identity_immutability_v2() from public, anon, authenticated;
revoke all on function billing.guard_provider_event_order_binding_v2() from public, anon, authenticated;
revoke all on function billing.guard_subscription_period_immutability_v2() from public, anon, authenticated;
revoke all on function billing.validate_initial_success_state_v2() from public, anon, authenticated;


create or replace function billing.guard_terminal_initial_state_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if tg_table_name = 'orders' then
    if new.status in ('failed', 'cancelled', 'expired', 'refunded') then
      raise exception 'orders must be created in a non-terminal state'
        using errcode = '23514';
    end if;
  elsif tg_table_name = 'transactions' then
    if new.status in ('failed', 'cancelled', 'refunded') then
      raise exception 'transactions must be created pending; terminal states require a transition'
        using errcode = '23514';
    end if;
  elsif tg_table_name = 'refunds' then
    if new.status in ('failed', 'succeeded') then
      raise exception 'refunds must be created requested or pending; terminal states require a transition'
        using errcode = '23514';
    end if;
  elsif tg_table_name = 'provider_events' then
    if new.processing_status <> 'received' then
      raise exception 'provider events must be created received; processing states require a transition'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create trigger orders_initial_state_guard_v2
before insert on billing.orders
for each row execute function billing.guard_terminal_initial_state_v2();

create trigger transactions_initial_state_guard_v2
before insert on billing.transactions
for each row execute function billing.guard_terminal_initial_state_v2();

create trigger refunds_initial_state_guard_v2
before insert on billing.refunds
for each row execute function billing.guard_terminal_initial_state_v2();

create trigger provider_events_initial_state_guard_v2
before insert on billing.provider_events
for each row execute function billing.guard_terminal_initial_state_v2();

create or replace function billing.guard_refund_provider_identity_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if old.provider_refund_id is not null
     and new.provider_refund_id is distinct from old.provider_refund_id then
    raise exception 'provider refund identity is immutable once assigned'
      using errcode = '23514';
  end if;
  return new;
end;
$function$;

create trigger refunds_provider_identity_immutable_v2
before update of provider_refund_id on billing.refunds
for each row execute function billing.guard_refund_provider_identity_v2();

revoke all on function billing.guard_terminal_initial_state_v2() from public, anon, authenticated;
revoke all on function billing.guard_refund_provider_identity_v2() from public, anon, authenticated;


-- Financial history is append/transition-only. Removing a ledger row would
-- otherwise bypass deferred consistency checks that run on INSERT/UPDATE.
create or replace function billing.prevent_billing_ledger_delete_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  raise exception 'billing ledger rows cannot be deleted'
    using errcode = '23514';
end;
$function$;

create trigger orders_no_delete_v2
before delete on billing.orders
for each row execute function billing.prevent_billing_ledger_delete_v2();

create trigger transactions_no_delete_v2
before delete on billing.transactions
for each row execute function billing.prevent_billing_ledger_delete_v2();

create trigger provider_events_no_delete_v2
before delete on billing.provider_events
for each row execute function billing.prevent_billing_ledger_delete_v2();

create trigger subscriptions_no_delete_v2
before delete on billing.subscriptions
for each row execute function billing.prevent_billing_ledger_delete_v2();

create trigger refunds_no_delete_v2
before delete on billing.refunds
for each row execute function billing.prevent_billing_ledger_delete_v2();

-- service_role receives broad table privileges in the core migration.
-- Explicitly remove bulk-delete capabilities for the append-only ledger.
revoke delete, truncate on table
  billing.orders,
  billing.transactions,
  billing.provider_events,
  billing.subscriptions,
  billing.refunds
from service_role;

revoke all on function billing.prevent_billing_ledger_delete_v2() from public, anon, authenticated;


create or replace function billing.guard_provider_event_audit_immutability_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.metadata is distinct from old.metadata
     or new.received_at is distinct from old.received_at then
    raise exception 'provider event metadata and received timestamp are immutable'
      using errcode = '23514';
  end if;

  if old.processed_at is not null
     and new.processed_at is distinct from old.processed_at then
    raise exception 'provider event processed timestamp is immutable once assigned'
      using errcode = '23514';
  end if;

  if new.processed_at is not null and new.processing_status <> 'processed' then
    raise exception 'processed_at is only valid for processed provider events'
      using errcode = '23514';
  end if;

  if old.processing_status in ('processed', 'ignored')
     and new.failure_code is distinct from old.failure_code then
    raise exception 'terminal provider event failure code is immutable'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger provider_events_audit_immutable_v2
before update of metadata, received_at, processed_at, failure_code
on billing.provider_events
for each row execute function billing.guard_provider_event_audit_immutability_v2();

create or replace function billing.guard_refund_audit_immutability_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.reason_code is distinct from old.reason_code
     or new.created_at is distinct from old.created_at then
    raise exception 'refund reason and creation timestamp are immutable'
      using errcode = '23514';
  end if;
  return new;
end;
$function$;

create trigger refunds_audit_immutable_v2
before update of reason_code, created_at
on billing.refunds
for each row execute function billing.guard_refund_audit_immutability_v2();

revoke all on function billing.guard_provider_event_audit_immutability_v2() from public, anon, authenticated;
revoke all on function billing.guard_refund_audit_immutability_v2() from public, anon, authenticated;
