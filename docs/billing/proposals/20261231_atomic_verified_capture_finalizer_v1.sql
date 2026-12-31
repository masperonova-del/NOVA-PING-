-- PROPOSAL ONLY — NOVA PAY verified-capture finalizer v1.
-- Depends on Billing core + integrity + state transitions + hardening v2,
-- checkout-session, payment-proof, event-processing and financial-evidence proposals.
-- Disposable PostgreSQL 17 only. NEVER apply to live Supabase.
--
-- This function does not contact a provider or authenticate a webhook. It trusts
-- only the immutable verifier/capture evidence written by the privileged server.
-- The same-plan extension / different-plan rejection policy below is proposed
-- for review; product approval is still required before any production use.

begin;

create or replace function billing.finalize_verified_capture_v1(
  p_order_id uuid,
  p_checkout_session_id uuid,
  p_provider_event_row_id uuid,
  p_verification_receipt_id uuid,
  p_transaction_id uuid,
  p_capture_evidence_id uuid
)
returns table (
  finalization_id uuid,
  outcome text
)
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
declare
  order_row billing.orders%rowtype;
  session_row billing.checkout_sessions%rowtype;
  event_row billing.provider_events%rowtype;
  transaction_row billing.transactions%rowtype;
  capture_row billing.payment_capture_evidence%rowtype;
  receipt_row billing.provider_event_verifications%rowtype;
  existing_row record;
  active_plan_count integer;
  active_plan_id uuid;
  latest_active_end timestamptz;
  grant_start timestamptz;
  grant_end timestamptz;
  finalized_at_value timestamptz;
  new_finalization_id uuid;
begin
  if p_order_id is null
     or p_checkout_session_id is null
     or p_provider_event_row_id is null
     or p_verification_receipt_id is null
     or p_transaction_id is null
     or p_capture_evidence_id is null then
    raise exception 'all six evidence identifiers are required'
      using errcode = '22023';
  end if;

  -- Lock order first. This matches the capture-evidence guard's first lock and
  -- serializes all finalizers for one order before checking idempotency.
  select o.* into order_row
    from billing.orders o
   where o.id = p_order_id
   for update;
  if not found then
    raise exception 'finalizer order not found' using errcode = '23503';
  end if;

  -- Exact retry: a committed finalization is returned only when the complete
  -- six-ID tuple matches. Any alternate evidence for this order is a conflict.
  select f.id, f.transaction_id, f.verification_receipt_id,
         f.capture_evidence_id, c.checkout_session_id, c.provider_event_row_id
    into existing_row
    from billing.payment_finalizations f
    join billing.payment_capture_evidence c
      on c.id = f.capture_evidence_id
   where f.order_id = p_order_id;

  if found then
    if existing_row.transaction_id is distinct from p_transaction_id
       or existing_row.verification_receipt_id is distinct from p_verification_receipt_id
       or existing_row.capture_evidence_id is distinct from p_capture_evidence_id
       or existing_row.checkout_session_id is distinct from p_checkout_session_id
       or existing_row.provider_event_row_id is distinct from p_provider_event_row_id then
      raise exception 'order already finalized with different evidence identity'
        using errcode = '23514';
    end if;

    return query select existing_row.id, 'already_finalized'::text;
    return;
  end if;

  -- Global lock order: order -> session -> event -> transaction -> capture.
  -- The immutable verifier receipt is read after the event lock.
  select s.* into session_row
    from billing.checkout_sessions s
   where s.id = p_checkout_session_id
   for update;
  if not found then
    raise exception 'checkout session not found' using errcode = '23503';
  end if;

  select e.* into event_row
    from billing.provider_events e
   where e.id = p_provider_event_row_id
   for update;
  if not found then
    raise exception 'provider event not found' using errcode = '23503';
  end if;

  select t.* into transaction_row
    from billing.transactions t
   where t.id = p_transaction_id
   for update;
  if not found then
    raise exception 'capture transaction not found' using errcode = '23503';
  end if;

  select c.* into capture_row
    from billing.payment_capture_evidence c
   where c.id = p_capture_evidence_id
   for update;
  if not found then
    raise exception 'capture evidence not found' using errcode = '23503';
  end if;

  select v.* into receipt_row
    from billing.provider_event_verifications v
   where v.id = p_verification_receipt_id;
  if not found then
    raise exception 'verification receipt not found' using errcode = '23503';
  end if;

  finalized_at_value := pg_catalog.clock_timestamp();

  if order_row.status is distinct from 'pending'
     or order_row.expires_at <= finalized_at_value then
    raise exception 'order is not eligible for paid finalization'
      using errcode = '23514';
  end if;

  if session_row.order_id is distinct from p_order_id
     or session_row.status not in ('ready', 'pending', 'unknown')
     or session_row.provider_session_reference is null then
    raise exception 'checkout attempt is not eligible for finalization'
      using errcode = '23514';
  end if;

  if event_row.order_id is distinct from p_order_id
     or event_row.checkout_session_id is distinct from p_checkout_session_id then
    raise exception 'provider event is not correlated to the active order attempt'
      using errcode = '23514';
  end if;

  if receipt_row.provider_event_row_id is distinct from p_provider_event_row_id
     or receipt_row.raw_body_sha256 is distinct from event_row.payload_digest then
    raise exception 'verifier receipt does not authenticate this exact event digest'
      using errcode = '23514';
  end if;

  if transaction_row.order_id is distinct from p_order_id
     or transaction_row.checkout_session_id is distinct from p_checkout_session_id
     or transaction_row.status is distinct from 'succeeded'
     or transaction_row.verified_at is null
     or transaction_row.provider_transaction_id is null then
    raise exception 'transaction is not a verified successful capture for this attempt'
      using errcode = '23514';
  end if;

  if capture_row.order_id is distinct from p_order_id
     or capture_row.checkout_session_id is distinct from p_checkout_session_id
     or capture_row.provider_event_row_id is distinct from p_provider_event_row_id
     or capture_row.verification_receipt_id is distinct from p_verification_receipt_id
     or capture_row.transaction_id is distinct from p_transaction_id
     or capture_row.normalized_capture_status is distinct from 'succeeded'
     or capture_row.provider_transaction_id is distinct from transaction_row.provider_transaction_id
     or capture_row.captured_amount_minor is distinct from order_row.amount_minor
     or capture_row.captured_amount_minor is distinct from transaction_row.amount_minor
     or capture_row.currency is distinct from order_row.currency
     or capture_row.currency is distinct from transaction_row.currency then
    raise exception 'capture evidence does not match the exact order/session/event/receipt/transaction'
      using errcode = '23514';
  end if;

  if order_row.provider_code is distinct from session_row.provider_code
     or order_row.provider_account_key is distinct from session_row.provider_account_key
     or order_row.provider_environment is distinct from session_row.provider_environment
     or order_row.provider_code is distinct from event_row.provider_code
     or order_row.provider_account_key is distinct from event_row.provider_account_key
     or order_row.provider_environment is distinct from event_row.provider_environment
     or order_row.provider_code is distinct from receipt_row.provider_code
     or order_row.provider_account_key is distinct from receipt_row.provider_account_key
     or order_row.provider_environment is distinct from receipt_row.provider_environment
     or order_row.provider_code is distinct from transaction_row.provider_code
     or order_row.provider_account_key is distinct from transaction_row.provider_account_key
     or order_row.provider_environment is distinct from transaction_row.provider_environment
     or order_row.provider_code is distinct from capture_row.provider_code
     or order_row.provider_account_key is distinct from capture_row.provider_account_key
     or order_row.provider_environment is distinct from capture_row.provider_environment then
    raise exception 'provider/account/environment scope mismatch'
      using errcode = '23514';
  end if;

  if exists (
    select 1 from billing.refunds r
    where r.transaction_id = p_transaction_id
  ) then
    raise exception 'capture with any refund record is excluded from finalization v1'
      using errcode = '23514';
  end if;

  if exists (
    select 1 from billing.subscriptions s
    where s.source_order_id = p_order_id
  ) then
    raise exception 'source order already has an entitlement without a finalization record'
      using errcode = '23514';
  end if;

  -- Serialize all entitlement decisions for this user. This mirrors the
  -- existing disposable policy fixture; the policy itself still needs approval.
  perform pg_catalog.pg_advisory_xact_lock(
    pg_catalog.hashtextextended(order_row.user_id::text, 0)
  );

  -- Refresh the decision timestamp only after acquiring the per-user lock.
  -- A transaction may have waited behind another order finalizer; using a
  -- pre-wait timestamp could make its entitlement start before the grant that
  -- just committed, creating overlapping same-plan periods.
  finalized_at_value := pg_catalog.clock_timestamp();

  if order_row.expires_at <= finalized_at_value then
    raise exception 'order expired while waiting for entitlement serialization'
      using errcode = '23514';
  end if;

  select count(distinct s.plan_id)::integer,
         (array_agg(distinct s.plan_id))[1],
         max(s.ends_at)
    into active_plan_count, active_plan_id, latest_active_end
    from billing.subscriptions s
   where s.user_id = order_row.user_id
     and s.status = 'active'
     and s.starts_at <= finalized_at_value
     and finalized_at_value < s.ends_at;

  if active_plan_count > 1 then
    raise exception 'multiple active plans exist; entitlement requires manual review'
      using errcode = '23514';
  end if;

  if active_plan_count = 1 and active_plan_id is distinct from order_row.plan_id then
    raise exception 'different active plan blocks this entitlement under proposed v1 policy'
      using errcode = '23514';
  end if;

  if active_plan_count = 1 then
    grant_start := latest_active_end;
  else
    grant_start := finalized_at_value;
  end if;
  grant_end := grant_start
    + pg_catalog.make_interval(days => order_row.duration_days_snapshot::integer);

  -- The order, capture and evidence locks are already held. Trigger guards
  -- independently re-check the succeeded transaction and exact source order.
  update billing.orders
     set status = 'paid',
         paid_at = finalized_at_value
   where id = p_order_id;

  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    order_row.user_id, order_row.plan_id, p_order_id, 'active',
    grant_start, grant_end
  );

  insert into billing.payment_finalizations (
    order_id, transaction_id, verification_receipt_id, capture_evidence_id,
    finalized_at, finalizer_name, finalizer_version
  ) values (
    p_order_id, p_transaction_id, p_verification_receipt_id, p_capture_evidence_id,
    finalized_at_value, 'verified_capture_finalizer', '1.0.0'
  )
  returning id into new_finalization_id;

  update billing.checkout_sessions
     set status = 'completed'
   where id = p_checkout_session_id;

  return query select new_finalization_id, 'finalized'::text;
end;
$function$;

revoke all on function billing.finalize_verified_capture_v1(
  uuid, uuid, uuid, uuid, uuid, uuid
) from public, anon, authenticated;
grant execute on function billing.finalize_verified_capture_v1(
  uuid, uuid, uuid, uuid, uuid, uuid
) to service_role;

commit;
