-- NOVA PING Billing state transition guards v1.
-- Transition guards only: this does NOT verify provider authenticity or orchestrate payment writes.
-- No provider integration, webhook endpoint, checkout endpoint, or live payment path is added.

create or replace function billing.guard_order_status_transition_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  successful_refunds numeric;
  captured_amount bigint;
begin
  if old.status = 'paid' and new.paid_at is distinct from old.paid_at then
    raise exception 'paid_at is immutable after payment' using errcode = '23514';
  end if;

  if new.status is not distinct from old.status then
    return new;
  end if;

  if not (
    (old.status = 'created' and new.status in ('pending', 'cancelled', 'expired'))
    or (old.status = 'pending' and new.status in ('paid', 'failed', 'cancelled', 'expired'))
    or (old.status = 'paid' and new.status = 'refunded')
  ) then
    raise exception 'invalid order status transition: % -> %', old.status, new.status
      using errcode = '23514';
  end if;

  if new.status = 'paid' then
    if new.paid_at is null or new.paid_at < new.created_at then
      raise exception 'paid order requires a valid paid_at timestamp' using errcode = '23514';
    end if;
    if not exists (
      select 1 from billing.transactions t
       where t.order_id = old.id and t.status = 'succeeded'
    ) then
      raise exception 'paid order requires a succeeded capture transaction' using errcode = '23514';
    end if;
  elsif new.status = 'refunded' then
    select o.amount_minor, coalesce(sum(r.amount_minor), 0)
      into captured_amount, successful_refunds
      from billing.orders o
      left join billing.transactions t on t.order_id = o.id
      left join billing.refunds r
        on r.transaction_id = t.id and r.status = 'succeeded'
     where o.id = old.id
     group by o.amount_minor;

    if successful_refunds <> captured_amount
       or not exists (
         select 1 from billing.transactions t
          where t.order_id = old.id and t.status = 'refunded'
       ) then
      raise exception 'order can be refunded only after the full capture has been refunded'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create or replace function billing.guard_transaction_status_transition_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  successful_refunds numeric;
begin
  if new.status is not distinct from old.status then
    return new;
  end if;

  if not (
    (old.status = 'pending' and new.status in ('succeeded', 'failed', 'cancelled'))
    or (old.status = 'succeeded' and new.status = 'refunded')
  ) then
    raise exception 'invalid transaction status transition: % -> %', old.status, new.status
      using errcode = '23514';
  end if;

  if new.status = 'refunded' then
    select coalesce(sum(r.amount_minor), 0)
      into successful_refunds
      from billing.refunds r
     where r.transaction_id = old.id
       and r.status = 'succeeded';

    if successful_refunds <> old.amount_minor then
      raise exception 'transaction can be refunded only after successful refunds equal the capture'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create or replace function billing.guard_refund_status_transition_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.status is not distinct from old.status then
    return new;
  end if;

  if not (
    (old.status = 'requested' and new.status in ('pending', 'failed'))
    or (old.status = 'pending' and new.status in ('succeeded', 'failed'))
  ) then
    raise exception 'invalid refund status transition: % -> %', old.status, new.status
      using errcode = '23514';
  end if;

  if new.transaction_id is distinct from old.transaction_id
     or new.amount_minor is distinct from old.amount_minor
     or new.currency is distinct from old.currency
     or new.idempotency_key is distinct from old.idempotency_key then
    raise exception 'refund identity and financial terms are immutable' using errcode = '23514';
  end if;

  return new;
end;
$function$;

create or replace function billing.guard_provider_event_transition_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.provider_code is distinct from old.provider_code
     or new.provider_event_id is distinct from old.provider_event_id
     or new.payload_digest is distinct from old.payload_digest then
    raise exception 'provider event identity and payload digest are immutable' using errcode = '23514';
  end if;

  if new.processing_status is not distinct from old.processing_status then
    return new;
  end if;

  if not (
    (old.processing_status = 'received' and new.processing_status in ('processing', 'ignored'))
    or (old.processing_status = 'processing' and new.processing_status in ('processed', 'failed'))
    or (old.processing_status = 'failed' and new.processing_status = 'processing')
  ) then
    raise exception 'invalid provider event transition: % -> %', old.processing_status, new.processing_status
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.guard_order_status_transition_v1() from public, anon, authenticated;
revoke all on function billing.guard_transaction_status_transition_v1() from public, anon, authenticated;
revoke all on function billing.guard_refund_status_transition_v1() from public, anon, authenticated;
revoke all on function billing.guard_provider_event_transition_v1() from public, anon, authenticated;

create trigger orders_status_transition_guard_v1
before update of status, paid_at on billing.orders
for each row execute function billing.guard_order_status_transition_v1();

-- Re-run order/capture consistency checks when a pending transaction is promoted.
drop trigger transactions_match_order_v1 on billing.transactions;
create trigger transactions_match_order_v1
before insert or update of order_id, provider_code, provider_transaction_id, amount_minor, currency, status
on billing.transactions
for each row execute function billing.enforce_transaction_matches_order_v1();

create trigger transactions_status_transition_guard_v1
before update of status on billing.transactions
for each row execute function billing.guard_transaction_status_transition_v1();

create trigger refunds_status_transition_guard_v1
before update of status, transaction_id, amount_minor, currency, idempotency_key on billing.refunds
for each row execute function billing.guard_refund_status_transition_v1();

create trigger provider_events_status_transition_guard_v1
before update of processing_status, provider_code, provider_event_id, payload_digest
on billing.provider_events
for each row execute function billing.guard_provider_event_transition_v1();
