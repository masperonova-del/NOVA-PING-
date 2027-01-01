-- PROPOSAL ONLY — financial reconciliation evidence regression tests.
-- Run after all Billing migrations and checkout/proof/event/financial proposals.
-- Synthetic fixtures only. Entire test transaction is rolled back.

begin;

do $test$
declare
  u uuid := pg_catalog.gen_random_uuid();
  plan_id_value uuid;
  order_id_value uuid := pg_catalog.gen_random_uuid();
  session_id_value uuid;
  event_id_value uuid;
  receipt_id_value uuid := pg_catalog.gen_random_uuid();
  tx_id_value uuid := pg_catalog.gen_random_uuid();
  capture_id_value uuid;
  finalization_id_value uuid := pg_catalog.gen_random_uuid();
  now_value timestamptz := pg_catalog.clock_timestamp();
  second_session_id uuid;
  second_event_id uuid;
  second_receipt_id uuid := pg_catalog.gen_random_uuid();
  bad_tx_id uuid := pg_catalog.gen_random_uuid();
  second_order_id uuid := pg_catalog.gen_random_uuid();
  second_user_id uuid;
  third_session_id uuid := pg_catalog.gen_random_uuid();
  third_event_id uuid := pg_catalog.gen_random_uuid();
  third_receipt_id uuid := pg_catalog.gen_random_uuid();
  third_tx_id uuid := pg_catalog.gen_random_uuid();
begin
  insert into auth.users (
    id, aud, role, email, encrypted_password,
    email_confirmed_at, created_at, updated_at
  ) values (
    u, 'authenticated', 'authenticated', u::text || '@financial-reconcile.test',
    '', now_value, now_value, now_value
  );

  select id into strict plan_id_value from billing.plans where code = 'weekly';

  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference, request_fingerprint_version,
    request_fingerprint, provider_account_key, provider_environment,
    created_at, expires_at
  ) values (
    order_id_value, u, plan_id_value, 'weekly', 7, 'GA', 'XAF', 1000,
    'created', 'financial-reconcile-key-001', 'test_provider',
    'merchant-order-frc-001', 1, repeat('d',64),
    'merchant_sandbox_01', 'sandbox', now_value, now_value + interval '30 minutes'
  );

  session_id_value := billing.reserve_checkout_session_attempt_v1(
    order_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox'
  );
  update billing.checkout_sessions
     set provider_session_reference = 'provider-session-frc-001', status = 'ready'
   where id = session_id_value;

  insert into billing.provider_events (
    provider_code, provider_event_id, order_id, checkout_session_id,
    provider_account_key, provider_environment, payload_digest, processing_status
  ) values (
    'test_provider', 'event-frc-001', order_id_value, session_id_value,
    'merchant_sandbox_01', 'sandbox', repeat('e',64), 'received'
  ) returning id into event_id_value;

  insert into billing.provider_event_verifications (
    id, provider_event_row_id, provider_code, provider_account_key,
    provider_environment, verifier_name, verifier_version, authentication_scheme,
    key_version_id, raw_body_sha256, verified_at
  ) values (
    receipt_id_value, event_id_value, 'test_provider', 'merchant_sandbox_01',
    'sandbox', 'fixture_verifier', '1.0.0', 'fixture-only-auth-proof',
    'fixture-key-v1', repeat('e',64), now_value
  );

  insert into billing.transactions (
    id, order_id, checkout_session_id, provider_code, provider_account_key, provider_environment,
    provider_transaction_id, amount_minor, currency, status
  ) values (
    tx_id_value, order_id_value, session_id_value, 'test_provider', 'merchant_sandbox_01',
    'sandbox', 'provider-tx-frc-001', 1000, 'XAF', 'pending'
  );

  update billing.transactions
     set status = 'succeeded', verified_at = pg_catalog.clock_timestamp()
   where id = tx_id_value;
  update billing.orders set status = 'pending' where id = order_id_value;
  update billing.orders
     set status = 'paid', paid_at = pg_catalog.clock_timestamp()
   where id = order_id_value;
  update billing.checkout_sessions set status = 'completed' where id = session_id_value;

  insert into billing.payment_capture_evidence (
    order_id, checkout_session_id, provider_event_row_id, verification_receipt_id,
    transaction_id, provider_code, provider_account_key, provider_environment,
    provider_transaction_id, provider_capture_id, captured_amount_minor, currency,
    normalized_capture_status, adapter_name, adapter_version, normalization_rule_version
  ) values (
    order_id_value, session_id_value, event_id_value, receipt_id_value,
    tx_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox',
    'provider-tx-frc-001', 'provider-capture-frc-001', 1000, 'XAF',
    'succeeded', 'fixture_adapter', '1.0.0', 'capture-normalization-v1'
  ) returning id into capture_id_value;

  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    u, plan_id_value, order_id_value, 'active',
    now_value, now_value + interval '7 days'
  );

  insert into billing.payment_finalizations (
    id, order_id, transaction_id, verification_receipt_id, capture_evidence_id,
    finalized_at, finalizer_name, finalizer_version
  ) values (
    finalization_id_value, order_id_value, tx_id_value, receipt_id_value,
    capture_id_value, pg_catalog.clock_timestamp(), 'fixture_finalizer', '1.0.0'
  );

  -- FRC-01: exact evidence chain permits one finalization.
  if not exists (
    select 1 from billing.payment_finalizations
     where id = finalization_id_value and capture_evidence_id = capture_id_value
  ) then
    raise exception 'TEST FAILURE FRC-01: exact capture was not finalized';
  end if;

  -- FRC-02: refunded is not an allowed normalized capture state.
  begin
    insert into billing.payment_capture_evidence (
      order_id, checkout_session_id, provider_event_row_id, verification_receipt_id,
      transaction_id, provider_code, provider_account_key, provider_environment,
      provider_transaction_id, provider_capture_id, captured_amount_minor, currency,
      normalized_capture_status, adapter_name, adapter_version, normalization_rule_version
    ) values (
      order_id_value, session_id_value, event_id_value, receipt_id_value,
      tx_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox',
      'provider-tx-frc-001', 'provider-capture-frc-refunded', 1000, 'XAF',
      'refunded', 'fixture_adapter', '1.0.0', 'capture-normalization-v1'
    );
    raise exception 'TEST FAILURE FRC-02: refunded state was accepted as capture';
  exception when check_violation then null;
  end;

  -- FRC-03/FRC-04: a receipt/event from another attempt cannot be bound to this capture.
  update billing.transactions set status = 'succeeded' where id = tx_id_value;
  update billing.orders set status = 'paid' where id = order_id_value;

  second_session_id := pg_catalog.gen_random_uuid();
  insert into billing.checkout_sessions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    attempt_number, provider_idempotency_key, status
  ) values (
    second_session_id, order_id_value, 'test_provider', 'merchant_sandbox_01',
    'sandbox', 2, 'fixture-second-attempt-key-001', 'creating'
  );
  update billing.checkout_sessions
     set provider_session_reference = 'provider-session-frc-002', status = 'ready'
   where id = second_session_id;

  insert into billing.provider_events (
    provider_code, provider_event_id, order_id, checkout_session_id,
    provider_account_key, provider_environment, payload_digest, processing_status
  ) values (
    'test_provider', 'event-frc-002', order_id_value, second_session_id,
    'merchant_sandbox_01', 'sandbox', repeat('f',64), 'received'
  ) returning id into second_event_id;

  insert into billing.provider_event_verifications (
    id, provider_event_row_id, provider_code, provider_account_key,
    provider_environment, verifier_name, verifier_version, authentication_scheme,
    raw_body_sha256, verified_at
  ) values (
    second_receipt_id, second_event_id, 'test_provider', 'merchant_sandbox_01',
    'sandbox', 'fixture_verifier', '1.0.0', 'fixture-only-auth-proof',
    repeat('f',64), now_value
  );

  begin
    insert into billing.payment_capture_evidence (
      order_id, checkout_session_id, provider_event_row_id, verification_receipt_id,
      transaction_id, provider_code, provider_account_key, provider_environment,
      provider_transaction_id, provider_capture_id, captured_amount_minor, currency,
      normalized_capture_status, adapter_name, adapter_version, normalization_rule_version
    ) values (
      order_id_value, second_session_id, second_event_id, second_receipt_id,
      tx_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox',
      'provider-tx-frc-001', 'provider-capture-wrong-attempt', 1000, 'XAF',
      'succeeded', 'fixture_adapter', '1.0.0', 'capture-normalization-v1'
    );
    raise exception 'TEST FAILURE FRC-03/04: evidence was rebound to another attempt';
  exception when check_violation then null;
  end;

  -- FRC-05/FRC-07/FRC-08: mismatched scope, amount or currency cannot pass.
  begin
    insert into billing.payment_capture_evidence (
      order_id, checkout_session_id, provider_event_row_id, verification_receipt_id,
      transaction_id, provider_code, provider_account_key, provider_environment,
      provider_transaction_id, provider_capture_id, captured_amount_minor, currency,
      normalized_capture_status, adapter_name, adapter_version, normalization_rule_version
    ) values (
      order_id_value, session_id_value, event_id_value, receipt_id_value,
      tx_id_value, 'test_provider', 'other_account', 'sandbox',
      'provider-tx-frc-001', 'provider-capture-wrong-scope', 1000, 'XAF',
      'succeeded', 'fixture_adapter', '1.0.0', 'capture-normalization-v1'
    );
    raise exception 'TEST FAILURE FRC-05: provider account mismatch accepted';
  exception when check_violation then null;
  end;

  begin
    insert into billing.payment_capture_evidence (
      order_id, checkout_session_id, provider_event_row_id, verification_receipt_id,
      transaction_id, provider_code, provider_account_key, provider_environment,
      provider_transaction_id, provider_capture_id, captured_amount_minor, currency,
      normalized_capture_status, adapter_name, adapter_version, normalization_rule_version
    ) values (
      order_id_value, session_id_value, event_id_value, receipt_id_value,
      tx_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox',
      'provider-tx-frc-001', 'provider-capture-wrong-amount', 999, 'XAF',
      'succeeded', 'fixture_adapter', '1.0.0', 'capture-normalization-v1'
    );
    raise exception 'TEST FAILURE FRC-07: amount mismatch accepted';
  exception when check_violation then null;
  end;

  begin
    insert into billing.payment_capture_evidence (
      order_id, checkout_session_id, provider_event_row_id, verification_receipt_id,
      transaction_id, provider_code, provider_account_key, provider_environment,
      provider_transaction_id, provider_capture_id, captured_amount_minor, currency,
      normalized_capture_status, adapter_name, adapter_version, normalization_rule_version
    ) values (
      order_id_value, session_id_value, event_id_value, receipt_id_value,
      tx_id_value, 'test_provider', 'merchant_sandbox_01', 'sandbox',
      'provider-tx-frc-001', 'provider-capture-wrong-currency', 1000, 'USD',
      'succeeded', 'fixture_adapter', '1.0.0', 'capture-normalization-v1'
    );
    raise exception 'TEST FAILURE FRC-08: currency mismatch accepted';
  exception when check_violation then null;
  end;

  -- FRC-06: capture identity is unique across distinct orders in one
  -- provider/account/environment. A second succeeded transaction on the same
  -- order would be rejected earlier by transactions_one_capture_per_order_v1,
  -- so this fixture uses a separate order to reach the capture-identity index.
  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference, request_fingerprint_version,
    request_fingerprint, provider_account_key, provider_environment,
    created_at, expires_at
  ) values (
    second_order_id, u, plan_id_value, 'weekly', 7, 'GA', 'XAF', 1000,
    'created', 'financial-reconcile-key-002', 'test_provider',
    'merchant-order-frc-002', 1, repeat('a',64),
    'merchant_sandbox_01', 'sandbox', now_value, now_value + interval '30 minutes'
  );
  update billing.orders set status = 'pending' where id = second_order_id;

  insert into billing.checkout_sessions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    attempt_number, provider_idempotency_key, status
  ) values (
    third_session_id, second_order_id, 'test_provider', 'merchant_sandbox_01',
    'sandbox', 1, 'fixture-third-session-key-001', 'creating'
  );
  update billing.checkout_sessions
     set provider_session_reference = 'provider-session-frc-003', status = 'ready'
   where id = third_session_id;

  insert into billing.provider_events (
    id, provider_code, provider_event_id, order_id, checkout_session_id,
    provider_account_key, provider_environment, payload_digest, processing_status
  ) values (
    third_event_id, 'test_provider', 'event-frc-003', second_order_id, third_session_id,
    'merchant_sandbox_01', 'sandbox', repeat('a',64), 'received'
  );

  insert into billing.provider_event_verifications (
    id, provider_event_row_id, provider_code, provider_account_key,
    provider_environment, verifier_name, verifier_version, authentication_scheme,
    raw_body_sha256, verified_at
  ) values (
    third_receipt_id, third_event_id, 'test_provider', 'merchant_sandbox_01',
    'sandbox', 'fixture_verifier', '1.0.0', 'fixture-only-auth-proof',
    repeat('a',64), now_value
  );

  insert into billing.transactions (
    id, order_id, checkout_session_id, provider_code, provider_account_key,
    provider_environment, provider_transaction_id, amount_minor, currency, status
  ) values (
    third_tx_id, second_order_id, third_session_id, 'test_provider', 'merchant_sandbox_01',
    'sandbox', 'provider-tx-frc-003', 1000, 'XAF', 'pending'
  );
  update billing.transactions
     set status = 'succeeded', verified_at = pg_catalog.clock_timestamp()
   where id = third_tx_id;

  begin
    insert into billing.payment_capture_evidence (
      order_id, checkout_session_id, provider_event_row_id, verification_receipt_id,
      transaction_id, provider_code, provider_account_key, provider_environment,
      provider_transaction_id, provider_capture_id, captured_amount_minor, currency,
      normalized_capture_status, adapter_name, adapter_version, normalization_rule_version
    ) values (
      second_order_id, third_session_id, third_event_id, third_receipt_id,
      third_tx_id, 'test_provider', 'merchant_sandbox_01', 'sandbox',
      'provider-tx-frc-003', 'provider-capture-frc-001', 1000, 'XAF',
      'succeeded', 'fixture_adapter', '1.0.0', 'capture-normalization-v1'
    );
    raise exception 'TEST FAILURE FRC-06: duplicate capture identity accepted';
  exception when unique_violation then null;
  end;

  -- FRC-20: client roles have no table privileges.
  if has_table_privilege('authenticated', 'billing.payment_capture_evidence', 'INSERT')
     or has_table_privilege('anon', 'billing.payment_capture_evidence', 'INSERT') then
    raise exception 'TEST FAILURE FRC-20: client role can insert capture evidence';
  end if;

  raise notice 'PASS FRC-01 exact event/receipt/session/transaction chain accepted once';
  raise notice 'PASS FRC-02 refunded transactions rejected as capture evidence';
  raise notice 'PASS FRC-03/FRC-04 cross-attempt evidence rejected';
  raise notice 'PASS FRC-05 provider scope mismatch rejected';
  raise notice 'PASS FRC-06 duplicate capture identity rejected';
  raise notice 'PASS FRC-07/FRC-08 exact amount and currency required';
  raise notice 'PASS FRC-20 client roles cannot insert capture evidence';
end;
$test$;

rollback;
