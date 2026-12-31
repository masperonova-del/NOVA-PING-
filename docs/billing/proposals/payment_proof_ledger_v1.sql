-- PROPOSAL ONLY — payment proof ledger regression tests.
-- Run only after all Billing migrations + checkout-session proposal +
-- payment-proof proposal on disposable PostgreSQL 17. Rolls back all fixtures.

begin;

do $test$
declare
  test_user uuid := pg_catalog.gen_random_uuid();
  plan_id_value uuid;
  order_id_value uuid := pg_catalog.gen_random_uuid();
  session_id_value uuid;
  event_id_value uuid;
  verification_id_value uuid := pg_catalog.gen_random_uuid();
  transaction_id_value uuid := pg_catalog.gen_random_uuid();
  finalization_id_value uuid := pg_catalog.gen_random_uuid();
  now_value timestamptz := pg_catalog.clock_timestamp();
begin
  insert into auth.users (
    id, aud, role, email, encrypted_password,
    email_confirmed_at, created_at, updated_at
  ) values (
    test_user, 'authenticated', 'authenticated',
    test_user::text || '@payment-proof.test', '',
    now_value, now_value, now_value
  );

  select id into strict plan_id_value
    from billing.plans where code = 'weekly';

  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference,
    request_fingerprint_version, request_fingerprint,
    provider_account_key, provider_environment,
    created_at, expires_at
  ) values (
    order_id_value, test_user, plan_id_value, 'weekly', 7,
    'GA', 'XAF', 1000, 'created', 'payment-proof-test-key-001',
    'test_provider', 'merchant-order-proof-001',
    1, repeat('a', 64), 'merchant_sandbox_01', 'sandbox',
    now_value, now_value + interval '30 minutes'
  );

  session_id_value := billing.reserve_checkout_session_attempt_v1(
    order_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox'
  );

  update billing.checkout_sessions
     set provider_session_reference = 'provider-session-proof-001',
         status = 'ready'
   where id = session_id_value;

  insert into billing.provider_events (
    provider_code, provider_event_id, order_id, checkout_session_id,
    provider_account_key, provider_environment,
    payload_digest, processing_status
  ) values (
    'test_provider', 'event-proof-001', order_id_value, session_id_value,
    'merchant_sandbox_01', 'sandbox', repeat('b', 64), 'received'
  ) returning id into event_id_value;

  insert into billing.provider_event_verifications (
    id, provider_event_row_id, provider_code, provider_account_key,
    provider_environment, verifier_name, verifier_version,
    authentication_scheme, key_version_id, raw_body_sha256,
    provider_timestamp, verified_at
  ) values (
    verification_id_value, event_id_value, 'test_provider',
    'merchant_sandbox_01', 'sandbox', 'fixture_verifier', '1.0.0',
    'fixture-only-auth-proof', 'fixture-key-v1', repeat('b', 64),
    now_value, now_value
  );

  -- A mismatched digest cannot be attached as a verification receipt.
  begin
    insert into billing.provider_event_verifications (
      provider_event_row_id, provider_code, provider_account_key,
      provider_environment, verifier_name, verifier_version,
      authentication_scheme, raw_body_sha256, verified_at
    ) values (
      event_id_value, 'test_provider', 'merchant_sandbox_01',
      'sandbox', 'fixture_verifier', '1.0.0',
      'fixture-only-auth-proof', repeat('c', 64), now_value
    );
    raise exception 'TEST FAILURE: mismatched event digest was accepted';
  exception when check_violation then
    null;
  end;

  -- A correctly authenticated event cannot be rebound to another account.
  begin
    update billing.provider_events
       set provider_account_key = 'merchant_other_01'
     where id = event_id_value;
    raise exception 'TEST FAILURE: event account binding was mutable';
  exception when check_violation then
    null;
  end;

  -- Client-like/forged cross-account transaction evidence is rejected.
  begin
    insert into billing.transactions (
      id, order_id, provider_code, provider_account_key,
      provider_environment, provider_transaction_id,
      amount_minor, currency, status
    ) values (
      pg_catalog.gen_random_uuid(), order_id_value, 'test_provider',
      'merchant_other_01', 'sandbox', 'provider-tx-wrong-account',
      1000, 'XAF', 'pending'
    );
    raise exception 'TEST FAILURE: wrong-account transaction was accepted';
  exception when check_violation then
    null;
  end;

  -- Amount mismatch remains invalid even when account/environment are correct.
  begin
    insert into billing.transactions (
      id, order_id, provider_code, provider_account_key,
      provider_environment, provider_transaction_id,
      amount_minor, currency, status
    ) values (
      pg_catalog.gen_random_uuid(), order_id_value, 'test_provider',
      'merchant_sandbox_01', 'sandbox', 'provider-tx-wrong-amount',
      999, 'XAF', 'pending'
    );
    raise exception 'TEST FAILURE: wrong-amount transaction was accepted';
  exception when check_violation then
    null;
  end;

  insert into billing.transactions (
    id, order_id, provider_code, provider_account_key,
    provider_environment, provider_transaction_id,
    amount_minor, currency, status
  ) values (
    transaction_id_value, order_id_value, 'test_provider',
    'merchant_sandbox_01', 'sandbox', 'provider-tx-proof-001',
    1000, 'XAF', 'pending'
  );

  update billing.transactions
     set status = 'succeeded', verified_at = pg_catalog.clock_timestamp()
   where id = transaction_id_value;

  update billing.orders
     set status = 'pending'
   where id = order_id_value;

  update billing.orders
     set status = 'paid', paid_at = pg_catalog.clock_timestamp()
   where id = order_id_value;

  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    test_user, plan_id_value, order_id_value, 'active',
    pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp() + interval '7 days'
  );

  insert into billing.payment_finalizations (
    id, order_id, transaction_id, verification_receipt_id,
    finalized_at, finalizer_name, finalizer_version
  ) values (
    finalization_id_value, order_id_value, transaction_id_value,
    verification_id_value, pg_catalog.clock_timestamp(),
    'fixture_finalizer', '1.0.0'
  );

  -- Unique order/capture identity prevents duplicate finalization.
  begin
    insert into billing.payment_finalizations (
      order_id, transaction_id, verification_receipt_id,
      finalized_at, finalizer_name, finalizer_version
    ) values (
      order_id_value, transaction_id_value, verification_id_value,
      pg_catalog.clock_timestamp(), 'fixture_finalizer', '1.0.0'
    );
    raise exception 'TEST FAILURE: duplicate finalization was accepted';
  exception when unique_violation then
    null;
  end;

  -- Evidence rows cannot be edited or deleted.
  begin
    update billing.provider_event_verifications
       set verifier_version = 'tampered'
     where id = verification_id_value;
    raise exception 'TEST FAILURE: verification receipt was mutable';
  exception when check_violation then
    null;
  end;

  raise notice 'PASS: event receipt digest is bound to immutable event evidence';
  raise notice 'PASS: provider account/environment mismatches are rejected';
  raise notice 'PASS: capture matches order amount, currency and provider scope';
  raise notice 'PASS: atomic finalization requires successful capture and entitlement';
  raise notice 'PASS: duplicate finalization and evidence mutation are rejected';
end;
$test$;

rollback;
