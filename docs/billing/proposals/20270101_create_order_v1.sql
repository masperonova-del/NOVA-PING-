-- PROPOSAL ONLY — NOVA PAY W-01 secure order creation v1.
-- Depends on:
--   1) supabase/migrations/20261231090034_create_billing_core.sql
--   2) supabase/migrations/20261231094000_billing_hardening_v2.sql
--   3) docs/billing/proposals/20261231_checkout_idempotency_sessions_v1.sql
--   4) the request-fingerprint columns added by the checkout proposal.
--
-- Disposable PostgreSQL 17 only. This is NOT a production migration.
-- It creates no provider session, payment, transaction, subscription, or
-- entitlement. It does not revoke existing service_role table privileges.
--
-- Launch market policy in this proposal: Gabon only, GA / XAF.
-- This is a technical default pending commercial/product approval. It is
-- intentionally hard-coded here so an untrusted client cannot choose a
-- market or currency. A future market expansion requires a reviewed v2 API.

begin;

create or replace function billing.create_order_v1(
  p_user_id uuid,
  p_plan_code text,
  p_idempotency_key text,
  p_request_fingerprint_version smallint,
  p_request_fingerprint text
)
returns table (
  order_id uuid,
  order_status text,
  market_code character(2),
  currency character(3),
  amount_minor bigint,
  expires_at timestamptz,
  replayed boolean
)
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
declare
  existing_order billing.orders%rowtype;
  created_order billing.orders%rowtype;
  selected_plan_id uuid;
  selected_plan_code text;
  selected_duration_days smallint;
  selected_price_id uuid;
  selected_currency character(3);
  selected_amount_minor bigint;
  decision_at timestamptz;
begin
  -- User identity is supplied only by the trusted Edge Function after it
  -- verifies the caller's access token with Supabase Auth. service_role
  -- cannot independently prove that mapping; see the caller contract.
  if p_user_id is null
     or p_plan_code is null
     or p_plan_code !~ '^[a-z][a-z0-9_]{1,47}$'
     or p_idempotency_key is null
     or pg_catalog.char_length(p_idempotency_key) not between 16 and 128
     or p_request_fingerprint_version is distinct from 1
     or p_request_fingerprint is null
     or p_request_fingerprint !~ '^[0-9a-f]{64}$' then
    raise exception 'invalid create-order request'
      using errcode = '22023';
  end if;

  -- Serialize retries for this exact user/key pair. Hash collisions only
  -- serialize unrelated requests; they cannot make them share an order.
  perform pg_catalog.pg_advisory_xact_lock(
    pg_catalog.hashtextextended(
      p_user_id::text || ':' || p_idempotency_key,
      0
    )
  );

  -- Resolve retries before reading the live catalogue. A retry must keep its
  -- original price snapshot even if the plan/price was later changed or
  -- deactivated. The original order is never silently replaced.
  select o.*
    into existing_order
    from billing.orders o
   where o.user_id = p_user_id
     and o.idempotency_key = p_idempotency_key
   for update;

  if found then
    if existing_order.request_fingerprint_version is distinct from p_request_fingerprint_version
       or existing_order.request_fingerprint is distinct from p_request_fingerprint
       or existing_order.plan_code_snapshot is distinct from p_plan_code
       or existing_order.market_code is distinct from 'GA'::character(2)
       or existing_order.currency is distinct from 'XAF'::character(3) then
      raise exception 'idempotency key was already used for a different request'
        using errcode = 'P1004';
    end if;

    return query
      select existing_order.id,
             existing_order.status,
             existing_order.market_code,
             existing_order.currency,
             existing_order.amount_minor,
             existing_order.expires_at,
             true;
    return;
  end if;

  -- One timestamp is used for the entire catalogue decision. Locking the
  -- chosen plan and price rows prevents their mutation until this transaction
  -- commits, so the order snapshot is internally consistent.
  decision_at := pg_catalog.clock_timestamp();

  begin
    select p.id, p.code, p.duration_days,
           pp.id, pp.currency, pp.amount_minor
      into strict selected_plan_id, selected_plan_code, selected_duration_days,
                  selected_price_id, selected_currency, selected_amount_minor
      from billing.plans p
      join billing.plan_prices pp
        on pp.plan_id = p.id
     where p.code = p_plan_code
       and p.active is true
       and pp.market_code = 'GA'
       and pp.currency = 'XAF'
       and pp.active is true
       and pp.valid_from <= decision_at
       and (pp.valid_until is null or pp.valid_until > decision_at)
     for share of p, pp;
  exception
    when no_data_found then
      raise exception 'active plan or eligible GA/XAF price not found'
        using errcode = 'P1002';
    when too_many_rows then
      raise exception 'ambiguous active GA/XAF price; order creation refused'
        using errcode = 'P1003';
  end;

  insert into billing.orders (
    user_id,
    plan_id,
    plan_code_snapshot,
    duration_days_snapshot,
    market_code,
    currency,
    amount_minor,
    status,
    idempotency_key,
    request_fingerprint_version,
    request_fingerprint,
    created_at,
    expires_at
  ) values (
    p_user_id,
    selected_plan_id,
    selected_plan_code,
    selected_duration_days,
    'GA',
    selected_currency,
    selected_amount_minor,
    'created',
    p_idempotency_key,
    p_request_fingerprint_version,
    p_request_fingerprint,
    decision_at,
    decision_at + interval '30 minutes'
  )
  returning * into created_order;

  return query
    select created_order.id,
           created_order.status,
           created_order.market_code,
           created_order.currency,
           created_order.amount_minor,
           created_order.expires_at,
           false;
end;
$function$;

revoke all on function billing.create_order_v1(
  uuid, text, text, smallint, text
) from public, anon, authenticated;

grant execute on function billing.create_order_v1(
  uuid, text, text, smallint, text
) to service_role;


-- Public-schema RPC bridge for the Edge Function. The underlying billing
-- schema remains non-public; only service_role can invoke this wrapper.
-- SECURITY INVOKER means the caller must also hold EXECUTE on the inner
-- billing routine, which is granted only to service_role.
create or replace function public.billing_create_order_v1(
  p_user_id uuid,
  p_plan_code text,
  p_idempotency_key text,
  p_request_fingerprint_version smallint,
  p_request_fingerprint text
)
returns table (
  order_id uuid,
  order_status text,
  market_code character(2),
  currency character(3),
  amount_minor bigint,
  expires_at timestamptz,
  replayed boolean
)
language sql
security invoker
set search_path = pg_catalog
as $function$
  select *
    from billing.create_order_v1(
      p_user_id,
      p_plan_code,
      p_idempotency_key,
      p_request_fingerprint_version,
      p_request_fingerprint
    );
$function$;

revoke all on function public.billing_create_order_v1(
  uuid, text, text, smallint, text
) from public, anon, authenticated;

grant execute on function public.billing_create_order_v1(
  uuid, text, text, smallint, text
) to service_role;

commit;
