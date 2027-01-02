-- Billing provider-event quarantine state v1.
-- Schema-only addition. This migration does not change refund RPC outcomes,
-- webhook HTTP acknowledgements, retry policy, provider calls, or financial rows.

alter table billing.provider_events
  drop constraint provider_events_processing_status_check;

alter table billing.provider_events
  add constraint provider_events_processing_status_check
  check (processing_status in ('received','processing','processed','ignored','failed','quarantined'));

alter table billing.provider_events
  add column quarantined_at timestamptz,
  add column quarantine_code text;

alter table billing.provider_events
  add constraint provider_events_quarantine_state_check
  check (
    (
      processing_status = 'quarantined'
      and quarantined_at is not null
      and quarantined_at >= received_at
      and quarantine_code is not null
      and quarantine_code ~ '^[a-z][a-z0-9_]{1,63}$'
      and processed_at is null
    )
    or
    (
      processing_status <> 'quarantined'
      and quarantined_at is null
      and quarantine_code is null
    )
  );

create index provider_events_quarantine_review_idx
  on billing.provider_events (quarantined_at, provider_code, provider_event_id)
  where processing_status = 'quarantined';

create or replace function billing.guard_provider_event_transition_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.provider_code is distinct from old.provider_code
     or new.provider_event_id is distinct from old.provider_event_id
     or new.payload_digest is distinct from old.payload_digest then
    raise exception 'provider event identity and payload digest are immutable'
      using errcode = '23514';
  end if;

  if new.processing_status is not distinct from old.processing_status then
    return new;
  end if;

  if not (
    (old.processing_status = 'received' and new.processing_status in ('processing', 'ignored'))
    or (old.processing_status = 'processing' and new.processing_status in ('processed', 'failed', 'quarantined'))
    or (old.processing_status = 'failed' and new.processing_status = 'processing')
  ) then
    raise exception 'invalid provider event transition: % -> %', old.processing_status, new.processing_status
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create or replace function billing.validate_initial_success_state_v2()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  current_order record;
  current_transaction record;
  current_event record;
  successful_refunds numeric;
begin
  if tg_table_name = 'orders' then
    select o.status, o.paid_at, o.amount_minor
      into current_order
      from billing.orders o
     where o.id = new.id;

    if not found then
      return null;
    end if;

    if current_order.status = 'paid' then
      if current_order.paid_at is null or not exists (
        select 1 from billing.transactions t
         where t.order_id = new.id and t.status = 'succeeded'
      ) then
        raise exception 'paid order requires a successful capture transaction'
          using errcode = '23514';
      end if;
    elsif current_order.status = 'refunded' then
      select coalesce(sum(r.amount_minor), 0)
        into successful_refunds
        from billing.transactions t
        join billing.refunds r on r.transaction_id = t.id
       where t.order_id = new.id and r.status = 'succeeded';

      if successful_refunds <> current_order.amount_minor
         or not exists (
           select 1 from billing.transactions t
            where t.order_id = new.id and t.status = 'refunded'
         ) then
        raise exception 'refunded order requires a fully refunded capture'
          using errcode = '23514';
      end if;
    end if;

  elsif tg_table_name = 'transactions' then
    select t.status, t.verified_at, t.amount_minor, t.order_id
      into current_transaction
      from billing.transactions t
     where t.id = new.id;

    if not found then
      return null;
    end if;

    if current_transaction.status = 'succeeded' then
      if current_transaction.verified_at is null then
        raise exception 'successful transaction requires a verification timestamp'
          using errcode = '23514';
      end if;
    elsif current_transaction.status = 'refunded' then
      select coalesce(sum(r.amount_minor), 0)
        into successful_refunds
        from billing.refunds r
       where r.transaction_id = new.id and r.status = 'succeeded';

      if successful_refunds <> current_transaction.amount_minor
         or not exists (
           select 1 from billing.orders o
            where o.id = current_transaction.order_id and o.status = 'refunded'
         ) then
        raise exception 'refunded transaction requires full successful refunds and a refunded order'
          using errcode = '23514';
      end if;
    end if;

  elsif tg_table_name = 'provider_events' then
    select e.processing_status, e.processed_at, e.quarantined_at, e.quarantine_code
      into current_event
      from billing.provider_events e
     where e.id = new.id;

    if found
       and current_event.processing_status = 'processed'
       and current_event.processed_at is null then
      raise exception 'terminal provider event requires processed_at'
        using errcode = '23514';
    end if;

    if found
       and current_event.processing_status = 'quarantined'
       and (current_event.processed_at is not null
         or current_event.quarantined_at is null
         or current_event.quarantine_code is null) then
      raise exception 'quarantined provider event requires quarantine fields and no processed_at'
        using errcode = '23514';
    end if;
  end if;

  return null;
end;
$function$;

drop trigger provider_events_terminal_state_v2 on billing.provider_events;
create constraint trigger provider_events_terminal_state_v2
after insert or update of processing_status, processed_at, quarantined_at, quarantine_code
on billing.provider_events
deferrable initially deferred
for each row execute function billing.validate_initial_success_state_v2();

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

  if old.quarantined_at is not null
     and new.quarantined_at is distinct from old.quarantined_at then
    raise exception 'provider event quarantine timestamp is immutable once assigned'
      using errcode = '23514';
  end if;

  if old.quarantine_code is not null
     and new.quarantine_code is distinct from old.quarantine_code then
    raise exception 'provider event quarantine code is immutable once assigned'
      using errcode = '23514';
  end if;

  if old.processing_status in ('processed', 'ignored', 'quarantined')
     and new.failure_code is distinct from old.failure_code then
    raise exception 'terminal provider event failure code is immutable'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

drop trigger provider_events_audit_immutable_v2 on billing.provider_events;
create trigger provider_events_audit_immutable_v2
before update of metadata, received_at, processed_at, failure_code, quarantined_at, quarantine_code
on billing.provider_events
for each row execute function billing.guard_provider_event_audit_immutability_v2();

revoke all on function billing.guard_provider_event_transition_v1()
  from public, anon, authenticated;
revoke all on function billing.validate_initial_success_state_v2()
  from public, anon, authenticated;
revoke all on function billing.guard_provider_event_audit_immutability_v2()
  from public, anon, authenticated;

comment on column billing.provider_events.quarantined_at is
  'Timestamp at which a processing provider event entered durable manual-review quarantine.';
comment on column billing.provider_events.quarantine_code is
  'Non-sensitive stable reason code for a quarantined provider event; never store payloads or secrets.';
