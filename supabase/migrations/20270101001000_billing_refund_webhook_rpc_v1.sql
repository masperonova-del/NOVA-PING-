-- NOVA PING Billing verified refund provider-event RPC v1.
-- This is a private database operation only. It does not verify signatures,
-- contact a provider, initiate refunds, or implement an Edge Function.
-- Caller must verify the exact raw webhook bytes before invoking this RPC.

-- Deferred checks must inspect the final row state at commit time. The v2
-- implementation inspected the queued NEW image, which incorrectly rejected a
-- paid -> refunded transition performed atomically within one transaction.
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
    select e.processing_status, e.processed_at
      into current_event
      from billing.provider_events e
     where e.id = new.id;

    if found
       and current_event.processing_status = 'processed'
       and current_event.processed_at is null then
      raise exception 'terminal provider event requires processed_at'
        using errcode = '23514';
    end if;
  end if;

  return null;
end;
$function$;

revoke all on function billing.validate_initial_success_state_v2()
  from public, anon, authenticated;

create or replace function billing.process_verified_refund_provider_event_v1(
  p_provider_account_id uuid,
  p_provider_event_id text,
  p_payload_digest text,
  p_provider_refund_id text,
  p_outcome text
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog
as $function$
declare
  account_row record;
  event_row record;
  refund_lookup record;
  order_row record;
  refund_row record;
  transaction_row record;
  successful_refunds numeric;
  now_value timestamptz := pg_catalog.clock_timestamp();
begin
  if p_provider_account_id is null
     or p_provider_event_id is null
     or char_length(p_provider_event_id) not between 1 and 255
     or p_provider_refund_id is null
     or char_length(p_provider_refund_id) not between 1 and 255
     or p_payload_digest is null
     or p_payload_digest !~ '^[0-9a-f]{64}$'
     or p_outcome is null
     or p_outcome not in ('succeeded', 'failed') then
    raise exception 'invalid verified refund event arguments'
      using errcode = '22023';
  end if;

  select a.id, a.provider_code, a.environment, a.active
    into account_row
    from billing.provider_accounts a
   where a.id = p_provider_account_id
   for share;

  if not found then
    raise exception 'provider account not found' using errcode = '23503';
  end if;
  if account_row.active is not true then
    raise exception 'provider account is inactive' using errcode = '23514';
  end if;

  -- Insert-if-absent plus row locking serializes concurrent deliveries of the
  -- same account/event identity. A digest collision is never treated as replay.
  insert into billing.provider_events (
    provider_code, provider_account_id, provider_event_id, payload_digest,
    processing_status
  ) values (
    account_row.provider_code, account_row.id, p_provider_event_id, p_payload_digest,
    'received'
  )
  on conflict do nothing;

  select e.id, e.provider_code, e.provider_account_id, e.provider_event_id,
         e.order_id, e.payload_digest, e.processing_status
    into event_row
    from billing.provider_events e
   where e.provider_account_id = p_provider_account_id
     and e.provider_event_id = p_provider_event_id
   for update;

  if not found then
    raise exception 'provider event identity could not be locked'
      using errcode = '40001';
  end if;

  if event_row.payload_digest is distinct from p_payload_digest then
    raise exception 'provider event ID was reused with a different payload digest'
      using errcode = '23514';
  end if;

  if event_row.processing_status in ('processed', 'ignored') then
    return jsonb_build_object('status', 'duplicate', 'event_id', event_row.id);
  end if;

  if event_row.processing_status not in ('received', 'failed') then
    raise exception 'provider event is not eligible for processing'
      using errcode = '23514';
  end if;

  update billing.provider_events
     set processing_status = 'processing',
         failure_code = null
   where id = event_row.id;

  -- Never correlate by amount/currency or payload metadata. The provider refund
  -- ID must already be bound to a refund row in this exact merchant account.
  select r.id as refund_id, r.transaction_id, t.order_id
    into refund_lookup
    from billing.refunds r
    join billing.transactions t on t.id = r.transaction_id
   where r.provider_account_id = p_provider_account_id
     and r.provider_refund_id = p_provider_refund_id;

  if not found then
    update billing.provider_events
       set processing_status = 'failed',
           failure_code = 'refund_not_correlated'
     where id = event_row.id;
    return jsonb_build_object(
      'status', 'unmatched',
      'retryable', true,
      'event_id', event_row.id
    );
  end if;

  -- Global lock order: event -> order -> refund -> transaction.
  select o.id, o.status, o.provider_code, o.provider_account_id
    into order_row
    from billing.orders o
   where o.id = refund_lookup.order_id
   for update;

  if not found then
    raise exception 'refund parent order not found' using errcode = '23503';
  end if;

  select r.id, r.transaction_id, r.provider_account_id, r.provider_refund_id,
         r.amount_minor, r.currency, r.status
    into refund_row
    from billing.refunds r
   where r.id = refund_lookup.refund_id
   for update;

  if not found
     or refund_row.provider_account_id is distinct from p_provider_account_id
     or refund_row.provider_refund_id is distinct from p_provider_refund_id
     or order_row.provider_account_id is distinct from p_provider_account_id
     or order_row.provider_code is distinct from account_row.provider_code then
    raise exception 'refund/account/order correlation changed during processing'
      using errcode = '23514';
  end if;

  select t.id, t.order_id, t.provider_account_id, t.status, t.amount_minor, t.currency
    into transaction_row
    from billing.transactions t
   where t.id = refund_row.transaction_id
   for update;

  if not found
     or transaction_row.order_id is distinct from order_row.id
     or transaction_row.provider_account_id is distinct from p_provider_account_id then
    raise exception 'refund transaction/account correlation is invalid'
      using errcode = '23514';
  end if;

  if refund_row.status = 'succeeded' then
    if p_outcome = 'failed' then
      update billing.provider_events
         set order_id = order_row.id,
             processing_status = 'processed',
             processed_at = now_value,
             failure_code = 'stale_failure_after_success'
       where id = event_row.id;
      return jsonb_build_object(
        'status', 'ignored',
        'reason', 'refund_already_succeeded',
        'event_id', event_row.id
      );
    end if;
  elsif refund_row.status = 'failed' then
    if p_outcome = 'succeeded' then
      update billing.provider_events
         set order_id = order_row.id,
             processing_status = 'failed',
             failure_code = 'refund_terminal_conflict'
       where id = event_row.id;
      return jsonb_build_object(
        'status', 'conflict',
        'reason', 'refund_already_failed',
        'event_id', event_row.id
      );
    end if;
  elsif refund_row.status in ('requested', 'pending') then
    if p_outcome = 'succeeded' then
      if transaction_row.status <> 'succeeded' then
        raise exception 'successful refund requires a succeeded capture'
          using errcode = '23514';
      end if;

      if refund_row.status = 'requested' then
        update billing.refunds set status = 'pending' where id = refund_row.id;
      end if;
      update billing.refunds set status = 'succeeded' where id = refund_row.id;

      select coalesce(sum(r.amount_minor), 0)
        into successful_refunds
        from billing.refunds r
       where r.transaction_id = transaction_row.id
         and r.status = 'succeeded';

      if successful_refunds > transaction_row.amount_minor then
        raise exception 'successful refunds exceed captured amount'
          using errcode = '23514';
      end if;

      if successful_refunds = transaction_row.amount_minor then
        update billing.transactions
           set status = 'refunded'
         where id = transaction_row.id
           and status = 'succeeded';

        update billing.orders
           set status = 'refunded'
         where id = order_row.id
           and status = 'paid';
      end if;
    else
      update billing.refunds set status = 'failed' where id = refund_row.id;
    end if;
  else
    raise exception 'unsupported refund state'
      using errcode = '23514';
  end if;

  update billing.provider_events
     set order_id = order_row.id,
         processing_status = 'processed',
         processed_at = now_value,
         failure_code = null
   where id = event_row.id;

  return jsonb_build_object(
    'status', 'processed',
    'event_id', event_row.id,
    'refund_id', refund_row.id,
    'refund_outcome', p_outcome
  );
end;
$function$;

revoke all on function billing.process_verified_refund_provider_event_v1(uuid,text,text,text,text)
  from public, anon, authenticated;
grant execute on function billing.process_verified_refund_provider_event_v1(uuid,text,text,text,text)
  to service_role;

comment on function billing.process_verified_refund_provider_event_v1(uuid,text,text,text,text) is
  'Private service_role-only handler for an already signature-verified refund webhook. It trusts no financial values from the payload, correlates by account-scoped provider refund ID, and atomically updates refund/payment states.';
