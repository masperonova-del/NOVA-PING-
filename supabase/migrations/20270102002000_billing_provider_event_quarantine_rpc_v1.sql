-- Durable provider-event quarantine RPC integration v1.
-- A contradictory success for an already-failed refund is persisted for manual review.
-- Exact quarantined replays are idempotent; digest mismatches remain rejected.
-- HTTP acknowledgement and provider retry policy are intentionally unchanged.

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
         e.order_id, e.payload_digest, e.processing_status,
         e.quarantined_at, e.quarantine_code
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

  if event_row.processing_status = 'quarantined' then
    return jsonb_build_object(
      'status', 'quarantined',
      'reason', event_row.quarantine_code,
      'event_id', event_row.id,
      'manual_review', true,
      'replayed', true
    );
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
             processing_status = 'quarantined',
             quarantined_at = now_value,
             quarantine_code = 'refund_already_failed',
             failure_code = 'refund_terminal_conflict'
       where id = event_row.id;
      return jsonb_build_object(
        'status', 'quarantined',
        'reason', 'refund_already_failed',
        'event_id', event_row.id,
        'manual_review', true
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
  'Private service_role-only verified refund handler. Contradictory success after a terminal refund failure is durably quarantined; exact quarantine replays are idempotent and digest collisions are rejected.';

create or replace function billing.process_verified_sebpay_refund_event_v2(
  p_provider_account_id uuid,
  p_provider_event_id text,
  p_payload_digest text,
  p_provider_refund_id text,
  p_outcome text,
  p_original_provider_transaction_id text,
  p_original_external_reference text,
  p_provider_payment_amount numeric,
  p_provider_payment_currency text,
  p_provider_aggregate_refund_amount numeric,
  p_provider_aggregate_refund_currency text,
  p_provider_aggregate_refund_status text
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog
as $function$
declare
  account_row record;
  result_value jsonb;
  local_row record;
  successful_refunds numeric;
  expected_aggregate_status text;
begin
  if p_provider_account_id is null
     or p_original_provider_transaction_id is null
     or char_length(p_original_provider_transaction_id) not between 1 and 255
     or p_original_external_reference is null
     or char_length(p_original_external_reference) not between 1 and 255
     or p_provider_payment_amount is null
     or p_provider_payment_amount <= 0
     or p_provider_payment_amount <> trunc(p_provider_payment_amount)
     or p_provider_payment_currency is distinct from 'XAF'
     or p_provider_aggregate_refund_amount is null
     or p_provider_aggregate_refund_amount <= 0
     or p_provider_aggregate_refund_amount <> trunc(p_provider_aggregate_refund_amount)
     or p_provider_aggregate_refund_currency is distinct from 'XAF'
     or p_provider_aggregate_refund_status is null
     or p_provider_aggregate_refund_status not in ('partial', 'full') then
    raise exception 'invalid SebPay reconciliation snapshot'
      using errcode = '22023';
  end if;

  select a.id, a.provider_code, a.environment, a.active
    into account_row
    from billing.provider_accounts a
   where a.id = p_provider_account_id
   for share;

  if not found
     or account_row.provider_code <> 'sebpay'
     or account_row.environment <> 'test'
     or account_row.active is not true then
    raise exception 'active SebPay sandbox account required'
      using errcode = '23514';
  end if;

  -- The existing v1 RPC owns event idempotency, locking order, transition
  -- validation and all financial mutations. This wrapper deliberately invokes
  -- it first, then validates the locked rows before this transaction can commit.
  result_value := billing.process_verified_refund_provider_event_v1(
    p_provider_account_id,
    p_provider_event_id,
    p_payload_digest,
    p_provider_refund_id,
    p_outcome
  );

  if result_value->>'status' = 'unmatched' then
    -- Keep the recoverable event, but do not infer its parent from untrusted data.
    return result_value;
  end if;

  if result_value->>'status' not in ('processed', 'duplicate', 'ignored', 'conflict', 'quarantined') then
    raise exception 'unexpected refund reconciliation result'
      using errcode = '23514';
  end if;

  -- Exact local refund -> transaction -> order relationship. The v1 function
  -- has already locked these rows in event -> order -> refund -> transaction
  -- order; these reads therefore validate the same transaction before commit.
  select
    r.id as refund_id,
    r.amount_minor as local_refund_amount,
    r.currency as local_refund_currency,
    r.status as local_refund_status,
    t.id as transaction_id,
    t.provider_transaction_id,
    t.amount_minor as local_payment_amount,
    t.currency as local_payment_currency,
    t.status as local_payment_status,
    o.provider_reference,
    o.provider_account_id as order_account_id,
    o.provider_code as order_provider_code
  into local_row
  from billing.refunds r
  join billing.transactions t on t.id = r.transaction_id
  join billing.orders o on o.id = t.order_id
  where r.provider_account_id = p_provider_account_id
    and r.provider_refund_id = p_provider_refund_id;

  if not found
     or local_row.provider_transaction_id is distinct from p_original_provider_transaction_id
     or local_row.provider_reference is distinct from p_original_external_reference
     or local_row.order_account_id is distinct from p_provider_account_id
     or local_row.order_provider_code is distinct from 'sebpay'
     or local_row.local_payment_amount::numeric is distinct from p_provider_payment_amount
     or local_row.local_payment_currency is distinct from p_provider_payment_currency
     or local_row.local_refund_currency is distinct from p_provider_payment_currency then
    raise exception 'SebPay refund does not match its original local payment'
      using errcode = '23514';
  end if;

  -- A replay or a stale failure that v1 has already classified as ignored
  -- must remain idempotent even if later refunds changed the current aggregate.
  -- Parent identity is still checked above; no financial mutation is possible here.
  if result_value->>'status' in ('duplicate', 'ignored', 'conflict', 'quarantined') then
    return result_value || jsonb_build_object(
      'reconciled', true,
      'provider_refund_id', p_provider_refund_id,
      'original_transaction_id', p_original_provider_transaction_id
    );
  end if;

  select coalesce(sum(r.amount_minor), 0)
    into successful_refunds
    from billing.refunds r
   where r.transaction_id = local_row.transaction_id
     and r.status = 'succeeded';

  if successful_refunds::numeric is distinct from p_provider_aggregate_refund_amount then
    raise exception 'SebPay aggregate refund amount differs from local successful refunds'
      using errcode = '23514';
  end if;

  expected_aggregate_status :=
    case
      when successful_refunds = local_row.local_payment_amount then 'full'
      when successful_refunds > 0 and successful_refunds < local_row.local_payment_amount then 'partial'
      else null
    end;

  if expected_aggregate_status is null
     or expected_aggregate_status is distinct from p_provider_aggregate_refund_status then
    raise exception 'SebPay aggregate refund status differs from local ledger'
      using errcode = '23514';
  end if;

  return result_value || jsonb_build_object(
    'reconciled', true,
    'provider_refund_id', p_provider_refund_id,
    'original_transaction_id', p_original_provider_transaction_id
  );
end;
$function$;

revoke all on function billing.process_verified_sebpay_refund_event_v2(
  uuid,text,text,text,text,text,text,numeric,text,numeric,text,text
) from public, anon, authenticated;
grant execute on function billing.process_verified_sebpay_refund_event_v2(
  uuid,text,text,text,text,text,text,numeric,text,numeric,text,text
) to service_role;

comment on function billing.process_verified_sebpay_refund_event_v2(
  uuid,text,text,text,text,text,text,numeric,text,numeric,text,text
) is
  'Private service_role-only SebPay sandbox refund handler. Validates original payment identity and local ledger; durably quarantined conflicts are returned idempotently without further financial mutation.';
