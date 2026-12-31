-- Test-only atomic orchestration model for NOVA PING Billing.
-- Runs only in the disposable PostgreSQL 17 CI database.
-- This is NOT a production function, provider verifier, webhook, checkout, or payment endpoint.
-- The helper lives in pg_temp and disappears when this psql session ends.
begin;

create function pg_temp.simulate_test_only_verified_capture_v1(
  p_event_id uuid,
  p_expected_digest text,
  p_fail_after text default null
)
returns uuid
language plpgsql
set search_path = pg_catalog
as $function$
declare
  event_row record;
  order_row record;
  transaction_id uuid;
  subscription_id uuid;
  started_at timestamptz;
begin
  if p_fail_after is not null and p_fail_after not in (
    'event_claimed',
    'capture_succeeded',
    'order_paid',
    'subscription_created',
    'event_processed'
  ) then
    raise exception 'unknown test failpoint' using errcode = '22023';
  end if;

  select e.id, e.provider_code, e.order_id, e.payload_digest, e.processing_status
    into event_row
    from billing.provider_events e
   where e.id = p_event_id
   for update;

  if not found then
    raise exception 'test provider event not found' using errcode = 'P0002';
  end if;

  if event_row.payload_digest is distinct from p_expected_digest then
    raise exception 'test event digest mismatch' using errcode = '23514';
  end if;

  if event_row.processing_status = 'processed' then
    select s.id into subscription_id
      from billing.subscriptions s
     where s.source_order_id = event_row.order_id;
    if subscription_id is null then
      raise exception 'processed test event has no entitlement' using errcode = '23514';
    end if;
    return subscription_id;
  end if;

  if event_row.processing_status <> 'received' then
    raise exception 'test event is not claimable' using errcode = '23514';
  end if;

  update billing.provider_events
     set processing_status = 'processing'
   where id = p_event_id;

  if p_fail_after = 'event_claimed' then
    raise exception 'injected test failure after event claim' using errcode = 'P0001';
  end if;

  select o.id, o.user_id, o.plan_id, o.duration_days_snapshot,
         o.amount_minor, o.currency, o.provider_code, o.provider_reference,
         o.status, o.expires_at
    into order_row
    from billing.orders o
   where o.id = event_row.order_id
   for update;

  if not found
     or order_row.status <> 'pending'
     or order_row.expires_at <= pg_catalog.clock_timestamp()
     or order_row.provider_code is distinct from event_row.provider_code then
    raise exception 'test order is not eligible for capture' using errcode = '23514';
  end if;

  -- This simulates a pre-verified provider result. It does not verify signatures,
  -- timestamps, merchant identity, or any real provider protocol.
  insert into billing.transactions (
    order_id, provider_code, provider_transaction_id,
    amount_minor, currency, status, created_at
  ) values (
    order_row.id, order_row.provider_code,
    'test-only-' || p_event_id::text,
    order_row.amount_minor, order_row.currency, 'pending',
    pg_catalog.clock_timestamp()
  )
  returning id into transaction_id;

  update billing.transactions
     set status = 'succeeded',
         verified_at = pg_catalog.clock_timestamp()
   where id = transaction_id;

  if p_fail_after = 'capture_succeeded' then
    raise exception 'injected test failure after capture' using errcode = 'P0001';
  end if;

  update billing.orders
     set status = 'paid',
         paid_at = pg_catalog.clock_timestamp()
   where id = order_row.id
     and status = 'pending';

  if not found then
    raise exception 'test order conditional paid transition failed' using errcode = '23514';
  end if;

  if p_fail_after = 'order_paid' then
    raise exception 'injected test failure after order paid' using errcode = 'P0001';
  end if;

  started_at := pg_catalog.clock_timestamp();

  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    order_row.user_id, order_row.plan_id, order_row.id, 'active',
    started_at,
    started_at + pg_catalog.make_interval(days => order_row.duration_days_snapshot::integer)
  )
  returning id into subscription_id;

  if p_fail_after = 'subscription_created' then
    raise exception 'injected test failure after subscription' using errcode = 'P0001';
  end if;

  update billing.provider_events
     set processing_status = 'processed',
         processed_at = pg_catalog.clock_timestamp()
   where id = p_event_id
     and processing_status = 'processing';

  if not found then
    raise exception 'test provider event finalization failed' using errcode = '23514';
  end if;

  if p_fail_after = 'event_processed' then
    raise exception 'injected test failure after event finalization' using errcode = 'P0001';
  end if;

  return subscription_id;
end;
$function$;

do $test$
declare
  test_user uuid := gen_random_uuid();
  test_order uuid := gen_random_uuid();
  test_event uuid := gen_random_uuid();
  test_plan record;
  digest_value text := repeat('a', 64);
  failpoint text;
  did_fail boolean;
  subscription_one uuid;
  subscription_replay uuid;
  event_status text;
  order_status text;
  transaction_count bigint;
  subscription_count bigint;
begin
  insert into auth.users (
    id, aud, role, email, encrypted_password,
    email_confirmed_at, created_at, updated_at
  ) values (
    test_user, 'authenticated', 'authenticated',
    test_user::text || '@billing-atomic.test', '',
    pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp()
  );

  select id, code, duration_days into strict test_plan
    from billing.plans where code = 'weekly';

  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference, created_at, expires_at
  ) values (
    test_order, test_user, test_plan.id, test_plan.code, test_plan.duration_days,
    'GA', 'XAF', 1000, 'pending', 'atomic-test-order-key-001',
    'test_provider', 'atomic-test-order-reference',
    pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp() + interval '30 minutes'
  );

  insert into billing.provider_events (
    id, provider_code, provider_event_id, order_id, payload_digest, processing_status
  ) values (
    test_event, 'test_provider', 'atomic-test-event-001',
    test_order, digest_value, 'received'
  );

  -- Each injected exception must roll back every write made earlier in the function.
  foreach failpoint in array array[
    'event_claimed',
    'capture_succeeded',
    'order_paid',
    'subscription_created',
    'event_processed'
  ] loop
    did_fail := false;
    begin
      perform pg_temp.simulate_test_only_verified_capture_v1(
        test_event, digest_value, failpoint
      );
    exception when sqlstate 'P0001' then
      did_fail := true;
    end;

    if not did_fail then
      raise exception 'TEST FAILURE: failpoint % did not abort', failpoint;
    end if;

    select processing_status into event_status
      from billing.provider_events where id = test_event;
    select status into order_status
      from billing.orders where id = test_order;
    select count(*) into transaction_count
      from billing.transactions where order_id = test_order;
    select count(*) into subscription_count
      from billing.subscriptions where source_order_id = test_order;

    if event_status <> 'received'
       or order_status <> 'pending'
       or transaction_count <> 0
       or subscription_count <> 0 then
      raise exception 'TEST FAILURE: partial writes survived failpoint %', failpoint;
    end if;
  end loop;

  -- A successful test transaction creates one capture, paid order, entitlement and processed event.
  subscription_one := pg_temp.simulate_test_only_verified_capture_v1(
    test_event, digest_value, null
  );

  -- Replaying the exact processed event must return the same entitlement without duplicating rows.
  subscription_replay := pg_temp.simulate_test_only_verified_capture_v1(
    test_event, digest_value, null
  );

  select count(*) into transaction_count
    from billing.transactions where order_id = test_order and status = 'succeeded';
  select count(*) into subscription_count
    from billing.subscriptions where source_order_id = test_order;
  select processing_status into event_status
    from billing.provider_events where id = test_event;
  select status into order_status
    from billing.orders where id = test_order;

  if subscription_one is distinct from subscription_replay
     or transaction_count <> 1
     or subscription_count <> 1
     or event_status <> 'processed'
     or order_status <> 'paid' then
    raise exception 'TEST FAILURE: successful replay was not idempotent';
  end if;

  -- A digest mismatch is rejected before any state mutation.
  did_fail := false;
  begin
    perform pg_temp.simulate_test_only_verified_capture_v1(
      test_event, repeat('b', 64), null
    );
  exception when check_violation then
    did_fail := true;
  end;
  if not did_fail then
    raise exception 'TEST FAILURE: mismatched event digest was accepted';
  end if;

  raise notice 'PASS: all five failpoints rolled back event, capture, order and entitlement';
  raise notice 'PASS: successful event replay returned the same subscription without duplicates';
  raise notice 'PASS: mismatched event digest was rejected';
end;
$test$;

rollback;
