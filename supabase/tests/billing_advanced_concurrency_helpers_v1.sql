-- Test-only shared orchestration helper for C01/C02.
-- Installed only in the disposable PostgreSQL 17 CI database and dropped after tests.
-- This is not production code and does not verify a real provider result.
create schema billing_test;

create or replace function billing_test.process_verified_test_event_v1(
  p_event_id uuid,
  p_expected_digest text,
  p_gate_key bigint default null
) returns uuid
language plpgsql
set search_path = pg_catalog
as $function$
declare
  e record;
  o record;
  v_transaction_id uuid;
  v_subscription_id uuid;
  v_now timestamptz;
begin
  select id, provider_code, order_id, payload_digest, processing_status
    into e
    from billing.provider_events
   where id = p_event_id
   for update;

  if not found then
    raise exception 'test event not found' using errcode = 'P0002';
  end if;
  if e.payload_digest is distinct from p_expected_digest then
    raise exception 'test event digest mismatch' using errcode = '23514';
  end if;

  if e.processing_status = 'processed' then
    select id into v_subscription_id
      from billing.subscriptions where source_order_id = e.order_id;
    if v_subscription_id is null then
      raise exception 'processed event has no test entitlement' using errcode = '23514';
    end if;
    return v_subscription_id;
  end if;
  if e.processing_status <> 'received' then
    raise exception 'test event is not claimable' using errcode = '23514';
  end if;

  update billing.provider_events
     set processing_status = 'processing'
   where id = p_event_id;

  select id, user_id, plan_id, duration_days_snapshot, amount_minor,
         currency, provider_code, provider_reference, status, expires_at
    into o
    from billing.orders
   where id = e.order_id
   for update;

  if not found then
    raise exception 'test order not found' using errcode = '23514';
  end if;

  -- Test controller holds this advisory key until the competing worker is observed
  -- waiting on the relevant row lock. This is a deterministic two-session barrier.
  if p_gate_key is not null then
    perform pg_advisory_xact_lock(p_gate_key);
  end if;

  if o.status <> 'pending'
     or o.expires_at <= clock_timestamp()
     or o.provider_code is distinct from e.provider_code then
    raise exception 'test order is not eligible for capture' using errcode = '23514';
  end if;

  -- The provider result is assumed pre-verified for this database-only test.
  insert into billing.transactions (
    order_id, provider_code, provider_transaction_id,
    amount_minor, currency, status, created_at
  ) values (
    o.id, o.provider_code, 'test-only-' || p_event_id::text,
    o.amount_minor, o.currency, 'pending', clock_timestamp()
  ) returning id into v_transaction_id;

  update billing.transactions
     set status = 'succeeded', verified_at = clock_timestamp()
   where id = v_transaction_id;

  update billing.orders
     set status = 'paid', paid_at = clock_timestamp()
   where id = o.id and status = 'pending';
  if not found then
    raise exception 'test order conditional paid transition failed' using errcode = '23514';
  end if;

  v_now := clock_timestamp();
  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    o.user_id, o.plan_id, o.id, 'active', v_now,
    v_now + make_interval(days => o.duration_days_snapshot::integer)
  ) returning id into v_subscription_id;

  update billing.provider_events
     set processing_status = 'processed', processed_at = clock_timestamp()
   where id = p_event_id and processing_status = 'processing';
  if not found then
    raise exception 'test event finalization failed' using errcode = '23514';
  end if;

  return v_subscription_id;
end;
$function$;


-- C04 test-only failure notification application. A stale failure received after
-- payment is ignored; a failure applied while pending closes the order. A later
-- success cannot reopen that terminal order and remains available for reconciliation.
create or replace function billing_test.apply_test_failure_event_v1(
  p_event_id uuid,
  p_expected_digest text
) returns text
language plpgsql
set search_path = pg_catalog
as $function$
declare
  e record;
  o record;
begin
  select id, provider_code, order_id, payload_digest, processing_status
    into e
    from billing.provider_events
   where id = p_event_id
   for update;

  if not found then
    raise exception 'test failure event not found' using errcode = 'P0002';
  end if;
  if e.payload_digest is distinct from p_expected_digest then
    raise exception 'test failure event digest mismatch' using errcode = '23514';
  end if;
  if e.processing_status = 'processed' then
    return 'already_processed';
  end if;
  if e.processing_status <> 'received' then
    raise exception 'test failure event is not claimable' using errcode = '23514';
  end if;

  select id, provider_code, status
    into o
    from billing.orders
   where id = e.order_id
   for update;

  if not found then
    raise exception 'test failure order not found' using errcode = '23514';
  end if;
  if o.provider_code is distinct from e.provider_code then
    raise exception 'test failure event provider mismatch' using errcode = '23514';
  end if;

  -- Stale notifications are classified directly from received to ignored.
  if o.status = 'paid' then
    update billing.provider_events
       set processing_status = 'ignored', failure_code = 'stale_failure_after_paid'
     where id = p_event_id;
    return 'stale_failure_ignored';
  elsif o.status = 'pending' then
    update billing.provider_events
       set processing_status = 'processing'
     where id = p_event_id;
    update billing.orders set status = 'failed' where id = o.id;
    update billing.provider_events
       set processing_status = 'processed', processed_at = clock_timestamp()
     where id = p_event_id;
    return 'order_failed';
  else
    update billing.provider_events
       set processing_status = 'ignored', failure_code = 'order_not_pending'
     where id = p_event_id;
    return 'failure_ignored';
  end if;
end;
$function$;


-- C08: test-only transaction checkpoints used to prove connection loss rolls back
-- every uncommitted database effect. This helper is installed only in disposable CI.
create or replace function billing_test.crash_boundary_test_v1(
  p_event_id uuid,
  p_expected_digest text,
  p_pause_after text
) returns uuid
language plpgsql
set search_path = pg_catalog
as $function$
declare
  e record;
  o record;
  v_transaction_id uuid;
  v_subscription_id uuid;
  v_now timestamptz;
begin
  select id, provider_code, order_id, payload_digest, processing_status
    into e from billing.provider_events where id=p_event_id for update;
  if not found or e.payload_digest is distinct from p_expected_digest
     or e.processing_status <> 'received' then
    raise exception 'C08 event not claimable' using errcode='23514';
  end if;

  update billing.provider_events set processing_status='processing' where id=p_event_id;
  if p_pause_after='claim' then perform pg_sleep(30); end if;

  select id,user_id,plan_id,duration_days_snapshot,amount_minor,currency,
         provider_code,provider_reference,status,expires_at
    into o from billing.orders where id=e.order_id for update;
  if not found or o.status <> 'pending' or o.expires_at <= clock_timestamp() then
    raise exception 'C08 order not eligible' using errcode='23514';
  end if;

  insert into billing.transactions(
    order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at
  ) values (
    o.id,o.provider_code,'c08-test-'||p_event_id::text,o.amount_minor,o.currency,
    'pending',clock_timestamp()
  ) returning id into v_transaction_id;
  if p_pause_after='capture_insert' then perform pg_sleep(30); end if;

  update billing.transactions set status='succeeded',verified_at=clock_timestamp()
   where id=v_transaction_id;
  update billing.orders set status='paid',paid_at=clock_timestamp()
   where id=o.id and status='pending';
  if not found then raise exception 'C08 order payment transition failed'; end if;
  if p_pause_after='order_paid' then perform pg_sleep(30); end if;

  v_now:=clock_timestamp();
  insert into billing.subscriptions(
    user_id,plan_id,source_order_id,status,starts_at,ends_at
  ) values (
    o.user_id,o.plan_id,o.id,'active',v_now,
    v_now+make_interval(days=>o.duration_days_snapshot::integer)
  ) returning id into v_subscription_id;
  if p_pause_after='entitlement' then perform pg_sleep(30); end if;

  update billing.provider_events
     set processing_status='processed',processed_at=clock_timestamp()
   where id=p_event_id and processing_status='processing';
  if not found then raise exception 'C08 event finalization failed'; end if;
  if p_pause_after='event_finalized' then perform pg_sleep(30); end if;

  return v_subscription_id;
end;
$function$;

-- C09: disposable outbox and fake-provider ledger; no network I/O.
create table billing_test.outbox_v1 (
  idempotency_key text primary key,
  operation text not null check (operation in ('capture','refund')),
  amount_minor bigint not null check (amount_minor > 0),
  currency text not null check (currency ~ '^[A-Z]{3}$'),
  delivery_status text not null check (delivery_status in ('pending','delivered')),
  provider_operation_id text unique,
  created_at timestamptz not null default clock_timestamp(),
  delivered_at timestamptz,
  check ((delivery_status='pending' and provider_operation_id is null and delivered_at is null) or (delivery_status='delivered' and provider_operation_id is not null and delivered_at is not null))
);

create table billing_test.fake_provider_ledger_v1 (
  idempotency_key text primary key,
  operation text not null check (operation in ('capture','refund')),
  amount_minor bigint not null check (amount_minor > 0),
  currency text not null check (currency ~ '^[A-Z]{3}$'),
  provider_operation_id text not null unique,
  accepted_at timestamptz not null default clock_timestamp()
);

create or replace function billing_test.fake_provider_accept_v1(p_idempotency_key text,p_operation text,p_amount_minor bigint,p_currency text)
returns text language plpgsql set search_path=pg_catalog as $function$
declare v_existing record;
begin
  if p_idempotency_key is null or length(p_idempotency_key)<16 or p_operation not in ('capture','refund') or p_amount_minor<=0 or p_currency !~ '^[A-Z]{3}$' then
    raise exception 'invalid C09 fake-provider request' using errcode='23514';
  end if;
  insert into billing_test.fake_provider_ledger_v1(idempotency_key,operation,amount_minor,currency,provider_operation_id)
  values(p_idempotency_key,p_operation,p_amount_minor,p_currency,'fake-op-'||p_idempotency_key)
  on conflict(idempotency_key) do nothing;
  select operation,amount_minor,currency,provider_operation_id into v_existing
    from billing_test.fake_provider_ledger_v1 where idempotency_key=p_idempotency_key;
  if v_existing.operation is distinct from p_operation or v_existing.amount_minor is distinct from p_amount_minor or v_existing.currency is distinct from p_currency then
    raise exception 'C09 idempotency key reused with different request' using errcode='23514';
  end if;
  return v_existing.provider_operation_id;
end;
$function$;


-- C07: test-only full event-to-entitlement orchestration for two distinct paid
-- orders belonging to one user. The per-user advisory lock serializes extension
-- decisions. This is disposable test code, not a production RPC or worker.
create or replace function billing_test.process_verified_user_entitlement_test_v1(
  p_event_id uuid,
  p_expected_digest text,
  p_gate_key bigint default null
) returns uuid
language plpgsql
set search_path = pg_catalog
as $function$
declare
  e record;
  o record;
  v_transaction_id uuid;
  v_subscription_id uuid;
  v_now timestamptz;
  v_existing_end timestamptz;
  v_start timestamptz;
begin
  select id, provider_code, order_id, payload_digest, processing_status
    into e from billing.provider_events where id=p_event_id for update;
  if not found then
    raise exception 'C07 event not found' using errcode='P0002';
  end if;
  if e.payload_digest is distinct from p_expected_digest then
    raise exception 'C07 event digest mismatch' using errcode='23514';
  end if;
  if e.processing_status <> 'received' then
    raise exception 'C07 event is not claimable' using errcode='23514';
  end if;

  select id,user_id,plan_id,duration_days_snapshot,amount_minor,currency,
         provider_code,provider_reference,status,expires_at
    into o from billing.orders where id=e.order_id for update;
  if not found then
    raise exception 'C07 order not found' using errcode='P0002';
  end if;
  if o.status <> 'pending' or o.expires_at <= clock_timestamp()
     or o.provider_code is distinct from e.provider_code then
    raise exception 'C07 order is not eligible for capture' using errcode='23514';
  end if;

  -- Serialize all entitlement decisions for this user, regardless of order.
  perform pg_advisory_xact_lock(hashtextextended(o.user_id::text, 0));
  if p_gate_key is not null then
    perform pg_advisory_xact_lock(p_gate_key);
  end if;

  v_now := clock_timestamp();
  if exists (
    select 1 from billing.subscriptions s
     where s.user_id=o.user_id and s.status='active'
       and s.ends_at > v_now and s.plan_id <> o.plan_id
  ) then
    raise exception 'C07 different_plan_active_conflict' using errcode='23514';
  end if;

  select max(s.ends_at) into v_existing_end
    from billing.subscriptions s
   where s.user_id=o.user_id and s.plan_id=o.plan_id
     and s.status='active' and s.ends_at > v_now;
  v_start := coalesce(v_existing_end,v_now);

  update billing.provider_events set processing_status='processing'
   where id=p_event_id and processing_status='received';
  insert into billing.transactions(
    order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at
  ) values (
    o.id,o.provider_code,'c07-test-only-'||p_event_id::text,
    o.amount_minor,o.currency,'pending',clock_timestamp()
  ) returning id into v_transaction_id;

  update billing.transactions set status='succeeded',verified_at=clock_timestamp()
   where id=v_transaction_id;
  update billing.orders set status='paid',paid_at=clock_timestamp()
   where id=o.id and status='pending';
  if not found then
    raise exception 'C07 conditional paid transition failed' using errcode='23514';
  end if;

  insert into billing.subscriptions(
    user_id,plan_id,source_order_id,status,starts_at,ends_at
  ) values (
    o.user_id,o.plan_id,o.id,'active',v_start,
    v_start + make_interval(days=>o.duration_days_snapshot::integer)
  ) returning id into v_subscription_id;

  update billing.provider_events set processing_status='processed',processed_at=clock_timestamp()
   where id=p_event_id and processing_status='processing';
  if not found then
    raise exception 'C07 event finalization failed' using errcode='23514';
  end if;
  return v_subscription_id;
end;
$function$;
