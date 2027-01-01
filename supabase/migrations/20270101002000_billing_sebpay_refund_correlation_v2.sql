-- SebPay-specific refund correlation wrapper v2.
-- Keeps the v1 state machine, but validates the signed event's original
-- payment identity and the provider's read-only aggregate snapshot in the
-- SAME database transaction. Any mismatch raises and rolls back v1 changes.
-- Sandbox account only; no deployment is performed by this migration.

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

  if result_value->>'status' not in ('processed', 'duplicate', 'ignored', 'conflict') then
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
  if result_value->>'status' in ('duplicate', 'ignored', 'conflict') then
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
  'Private service_role-only SebPay sandbox refund handler. Wraps v1 idempotent state machine and atomically validates original payment identity, XAF amount/currency, and provider aggregate refund snapshot against the local ledger.';
