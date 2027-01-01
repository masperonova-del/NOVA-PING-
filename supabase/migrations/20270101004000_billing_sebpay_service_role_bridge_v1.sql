-- Service-role-only PostgREST bridge for the private billing schema.
-- The billing schema itself remains unexposed; only these narrow public RPCs
-- are callable by service_role. No client role receives EXECUTE.

create or replace function public.get_sebpay_refund_context_v1(
  p_provider_account_id uuid,
  p_provider_refund_id text
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog
as $function$
declare
  account_row record;
  context_value jsonb;
begin
  if p_provider_account_id is null
     or p_provider_refund_id is null
     or pg_catalog.char_length(p_provider_refund_id) not between 1 and 255 then
    raise exception 'invalid SebPay refund context arguments'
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

  select pg_catalog.jsonb_build_object(
    'status', 'matched',
    'account', pg_catalog.jsonb_build_object(
      'id', account_row.id,
      'provider_code', account_row.provider_code,
      'environment', account_row.environment,
      'active', account_row.active
    ),
    'refund', pg_catalog.jsonb_build_object(
      'id', r.id,
      'transaction_id', r.transaction_id,
      'provider_account_id', r.provider_account_id,
      'provider_refund_id', r.provider_refund_id,
      'amount_minor', r.amount_minor,
      'currency', r.currency,
      'status', r.status
    ),
    'transaction', pg_catalog.jsonb_build_object(
      'id', t.id,
      'order_id', t.order_id,
      'provider_account_id', t.provider_account_id,
      'provider_transaction_id', t.provider_transaction_id,
      'amount_minor', t.amount_minor,
      'currency', t.currency,
      'status', t.status
    ),
    'order', pg_catalog.jsonb_build_object(
      'id', o.id,
      'provider_account_id', o.provider_account_id,
      'provider_code', o.provider_code,
      'provider_reference', o.provider_reference,
      'provider_payment_kind', o.provider_payment_kind,
      'provider_checkout_session_id', o.provider_checkout_session_id,
      'amount_minor', o.amount_minor,
      'currency', o.currency,
      'status', o.status
    )
  )
    into context_value
    from billing.refunds r
    join billing.transactions t on t.id = r.transaction_id
    join billing.orders o on o.id = t.order_id
   where r.provider_account_id = p_provider_account_id
     and r.provider_refund_id = p_provider_refund_id
     and t.provider_account_id = p_provider_account_id
     and o.provider_account_id = p_provider_account_id
     and o.provider_code = 'sebpay';

  return coalesce(context_value, pg_catalog.jsonb_build_object('status', 'unmatched'));
end;
$function$;

revoke all on function public.get_sebpay_refund_context_v1(uuid,text)
  from public, anon, authenticated;
grant execute on function public.get_sebpay_refund_context_v1(uuid,text)
  to service_role;

create or replace function public.process_verified_sebpay_refund_event_v3(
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
begin
  return billing.process_verified_sebpay_refund_event_v2(
    p_provider_account_id,
    p_provider_event_id,
    p_payload_digest,
    p_provider_refund_id,
    p_outcome,
    p_original_provider_transaction_id,
    p_original_external_reference,
    p_provider_payment_amount,
    p_provider_payment_currency,
    p_provider_aggregate_refund_amount,
    p_provider_aggregate_refund_currency,
    p_provider_aggregate_refund_status
  );
end;
$function$;

revoke all on function public.process_verified_sebpay_refund_event_v3(
  uuid,text,text,text,text,text,text,numeric,text,numeric,text,text
) from public, anon, authenticated;
grant execute on function public.process_verified_sebpay_refund_event_v3(
  uuid,text,text,text,text,text,text,numeric,text,numeric,text,text
) to service_role;

comment on function public.get_sebpay_refund_context_v1(uuid,text) is
  'Service-role-only narrow PostgREST bridge to private Billing data; returns only the account-scoped refund, payment and order required for SebPay reconciliation.';
comment on function public.process_verified_sebpay_refund_event_v3(
  uuid,text,text,text,text,text,text,numeric,text,numeric,text,text
) is
  'Service-role-only PostgREST bridge to the private billing SebPay v2 refund state machine.';
