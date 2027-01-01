-- PROPOSAL ONLY — NOVA PAY checkout idempotency/session SQL regression tests.
-- Run only on a disposable Supabase-compatible PostgreSQL database after applying
-- the proposed migration and all prior Billing migrations. Transaction rolls back.

begin;

do $test$
declare
  test_user uuid := pg_catalog.gen_random_uuid();
  provider_account_id_value uuid := pg_catalog.gen_random_uuid();
  plan_id_value uuid;
  order_id_value uuid := pg_catalog.gen_random_uuid();
  session_one uuid;
  session_two uuid;
  session_row billing.checkout_sessions%rowtype;
  now_value timestamptz := pg_catalog.clock_timestamp();
begin
  insert into auth.users (
    id, aud, role, email, encrypted_password,
    email_confirmed_at, created_at, updated_at
  ) values (
    test_user, 'authenticated', 'authenticated',
    test_user::text || '@checkout-session.test', '',
    now_value, now_value, now_value
  );

  select id into strict plan_id_value
    from billing.plans where code = 'weekly';

  insert into billing.provider_accounts (
    id, provider_code, environment, account_key, active
  ) values (
    provider_account_id_value, 'test_provider', 'test', 'merchant_sandbox_01', true
  );

  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    request_fingerprint_version, request_fingerprint,
    created_at, expires_at
  ) values (
    order_id_value, test_user, plan_id_value, 'weekly', 7,
    'GA', 'XAF', 1000, 'created', 'checkout-session-test-key-0001',
    1, repeat('a', 64), now_value, now_value + interval '30 minutes'
  );

  -- First reservation creates attempt 1 and binds provider/account/environment.
  session_one := billing.reserve_checkout_session_attempt_v1(
    order_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox'
  );

  -- Repeating reservation while the attempt is unresolved returns the same row.
  session_two := billing.reserve_checkout_session_attempt_v1(
    order_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox'
  );

  if session_one is distinct from session_two then
    raise exception 'TEST FAILURE: retry allocated a second active session';
  end if;

  select * into strict session_row
    from billing.checkout_sessions where id = session_one;

  if session_row.attempt_number <> 1
     or session_row.status <> 'creating'
     or length(session_row.provider_idempotency_key) < 16 then
    raise exception 'TEST FAILURE: first attempt fields are invalid';
  end if;

  if not exists (
    select 1 from billing.orders o
     where o.id = order_id_value
       and o.provider_code = 'test_provider'
       and o.provider_account_key = 'merchant_sandbox_01'
       and o.provider_environment = 'sandbox'
       and o.provider_account_id = provider_account_id_value
       and o.provider_reference like 'NOVA-%'
  ) then
    raise exception 'TEST FAILURE: order was not bound to canonical provider account and stable external reference';
  end if;

  -- Session identity cannot be rewritten.
  begin
    update billing.checkout_sessions
       set provider_account_key = 'other_account'
     where id = session_one;
    raise exception 'TEST FAILURE: session provider account was mutable';
  exception when check_violation then
    null;
  end;

  -- Illegal transition is rejected.
  begin
    update billing.checkout_sessions
       set status = 'completed'
     where id = session_one;
    raise exception 'TEST FAILURE: creating -> completed was accepted';
  exception when check_violation then
    null;
  end;

  -- Timeout/ambiguous outcome stays active and cannot create attempt 2.
  update billing.checkout_sessions
     set status = 'unknown'
   where id = session_one;

  session_two := billing.reserve_checkout_session_attempt_v1(
    order_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox'
  );

  if session_one is distinct from session_two then
    raise exception 'TEST FAILURE: unknown outcome allocated a second attempt';
  end if;

  -- Provider reference is write-once.
  update billing.checkout_sessions
     set provider_session_reference = 'test-session-ref-001',
         status = 'ready'
   where id = session_one;

  begin
    update billing.checkout_sessions
       set provider_session_reference = 'test-session-ref-002'
     where id = session_one;
    raise exception 'TEST FAILURE: provider session reference was mutable';
  exception when check_violation then
    null;
  end;

  -- A provider event must point to the exact matching order/provider/session.
  insert into billing.provider_events (
    provider_code, provider_event_id, order_id, checkout_session_id,
    provider_account_key, provider_environment,
    payload_digest, processing_status
  ) values (
    'test_provider', 'checkout-session-event-001', order_id_value,
    session_one, 'merchant_sandbox_01', 'sandbox', repeat('b', 64), 'received'
  );

  begin
    update billing.provider_events
       set checkout_session_id = null
     where provider_event_id = 'checkout-session-event-001';
    raise exception 'TEST FAILURE: event session binding was mutable';
  exception when check_violation then
    null;
  end;

  -- Expiry is terminal; a new reservation creates exactly attempt 2.
  update billing.checkout_sessions
     set status = 'expired'
   where id = session_one;

  session_two := billing.reserve_checkout_session_attempt_v1(
    order_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox'
  );

  if session_two = session_one then
    raise exception 'TEST FAILURE: expired session was reused as a new attempt';
  end if;

  select * into strict session_row
    from billing.checkout_sessions where id = session_two;

  if session_row.attempt_number <> 2 then
    raise exception 'TEST FAILURE: replacement attempt number is not 2';
  end if;

  -- Different provider account/environment is rejected once bound to the order.
  begin
    perform billing.reserve_checkout_session_attempt_v1(
      order_id_value, 'test_provider', 'merchant_production_01', 'production'
    );
    raise exception 'TEST FAILURE: order provider account/environment was switched';
  exception when check_violation then
    null;
  end;

  -- A checkout session cannot be deleted even by the server role's table grant.
  begin
    delete from billing.checkout_sessions where id = session_one;
    raise exception 'TEST FAILURE: checkout session delete was accepted';
  exception when check_violation then
    null;
  end;

  raise notice 'PASS: same-order retry reuses unresolved attempt';
  raise notice 'PASS: unknown outcome blocks duplicate attempt';
  raise notice 'PASS: immutable identity, provider-event binding and transition guards';
  raise notice 'PASS: expired attempt increments attempt number';
end;
$test$;

rollback;
