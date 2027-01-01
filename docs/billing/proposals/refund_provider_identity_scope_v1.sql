-- PROPOSAL ONLY — refund provider identity scope regression tests.
-- Run after the refund provider identity scope proposal on disposable PostgreSQL 17.
-- This tests schema binding only; it does NOT implement or test the future refund RPC.
begin;

do $test$
declare
  test_user uuid := pg_catalog.gen_random_uuid();
  plan_id_value uuid;
  order_id_value uuid := pg_catalog.gen_random_uuid();
  order_id_value_2 uuid := pg_catalog.gen_random_uuid();
  transaction_id_value uuid := pg_catalog.gen_random_uuid();
  transaction_id_value_2 uuid := pg_catalog.gen_random_uuid();
  refund_id_value uuid := pg_catalog.gen_random_uuid();
  event_id_value uuid;
  verification_id_value uuid := pg_catalog.gen_random_uuid();
  unnormalized_event_id uuid;
  now_value timestamptz := pg_catalog.clock_timestamp();
  refund_scope record;
begin
  insert into auth.users (
    id, aud, role, email, encrypted_password,
    email_confirmed_at, created_at, updated_at
  ) values (
    test_user, 'authenticated', 'authenticated',
    test_user::text || '@refund-scope.test', '',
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
    'GA', 'XAF', 1000, 'pending', 'refund-scope-order-key-001',
    'test_provider', 'refund-scope-order-ref-001',
    1, repeat('a', 64), 'merchant_sandbox_01', 'sandbox',
    now_value, now_value + interval '30 minutes'
  );

  insert into billing.transactions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    provider_transaction_id, amount_minor, currency, status, verified_at, created_at
  ) values (
    transaction_id_value, order_id_value, 'test_provider',
    'merchant_sandbox_01', 'sandbox', 'refund-scope-capture-001',
    1000, 'XAF', 'succeeded', now_value, now_value
  );

  -- Legacy-style insert omits the newly added scope columns. The BEFORE trigger
  -- must derive them from the immutable parent transaction.
  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference,
    request_fingerprint_version, request_fingerprint,
    provider_account_key, provider_environment,
    created_at, expires_at
  ) values (
    order_id_value_2, test_user, plan_id_value, 'weekly', 7,
    'GA', 'XAF', 1000, 'pending', 'refund-scope-order-key-002',
    'test_provider', 'refund-scope-order-ref-002',
    1, repeat('d', 64), 'merchant_sandbox_01', 'sandbox',
    now_value, now_value + interval '30 minutes'
  );

  insert into billing.transactions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    provider_transaction_id, amount_minor, currency, status, verified_at, created_at
  ) values (
    transaction_id_value_2, order_id_value_2, 'test_provider',
    'merchant_sandbox_01', 'sandbox', 'refund-scope-capture-002',
    1000, 'XAF', 'succeeded', now_value, now_value
  );

  insert into billing.refunds (
    id, transaction_id, provider_refund_id, amount_minor, currency,
    status, reason_code, idempotency_key
  ) values (
    refund_id_value, transaction_id_value, 'refund-scope-provider-refund-001',
    1000, 'XAF', 'requested', 'test_full', 'refund-scope-key-000001'
  );

  select provider_code, provider_account_key, provider_environment
    into strict refund_scope
    from billing.refunds where id = refund_id_value;

  if refund_scope.provider_code <> 'test_provider'
     or refund_scope.provider_account_key <> 'merchant_sandbox_01'
     or refund_scope.provider_environment <> 'sandbox' then
    raise exception 'TEST FAILURE: refund scope was not derived from parent transaction';
  end if;

  -- A caller cannot forge a different provider/account/environment on a refund.
  begin
    insert into billing.refunds (
      transaction_id, provider_code, provider_account_key, provider_environment,
      amount_minor, currency, status, reason_code, idempotency_key
    ) values (
      transaction_id_value, 'other_provider', 'merchant_other_01', 'production',
      1000, 'XAF', 'requested', 'test_scope', 'refund-scope-key-000002'
    );
    raise exception 'TEST FAILURE: mismatched refund provider scope was accepted';
  exception when check_violation then
    null;
  end;

  insert into billing.provider_events (
    provider_code, provider_account_key, provider_environment,
    provider_event_id, order_id, payload_digest, processing_status
  ) values (
    'test_provider', 'merchant_sandbox_01', 'sandbox',
    'refund-scope-event-001', order_id_value, repeat('b', 64), 'received'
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

  -- The normalizer may assign immutable facts once after authentication.
  update billing.provider_events
     set normalized_event_type = 'refund.succeeded',
         normalized_provider_refund_id = 'refund-scope-provider-refund-001',
         normalized_refund_outcome = 'succeeded',
         provider_occurred_at = now_value
   where id = event_id_value;

  -- Once assigned, normalized identity and outcome cannot be rewritten.
  begin
    update billing.provider_events
       set normalized_provider_refund_id = 'refund-scope-provider-refund-999'
     where id = event_id_value;
    raise exception 'TEST FAILURE: normalized provider refund ID was mutable';
  exception when check_violation then
    null;
  end;

  -- A refund event cannot enter processing until normalization is complete.
  insert into billing.provider_events (
    provider_code, provider_account_key, provider_environment,
    provider_event_id, order_id, payload_digest, processing_status
  ) values (
    'test_provider', 'merchant_sandbox_01', 'sandbox',
    'refund-scope-event-unnormalized', order_id_value, repeat('c', 64), 'received'
  ) returning id into unnormalized_event_id;

  begin
    update billing.provider_events
       set processing_status = 'processing'
     where id = unnormalized_event_id;
    raise exception 'TEST FAILURE: unnormalized provider event entered processing';
  exception when check_violation then
    null;
  end;

  -- The scoped unique index and the original global uniqueness backstop must
  -- both exist until provider-specific ID semantics are documented.
  if not exists (
    select 1 from pg_indexes
     where schemaname = 'billing'
       and indexname = 'refunds_scoped_provider_identity_v1'
  ) then
    raise exception 'TEST FAILURE: scoped provider refund identity index missing';
  end if;

  if not exists (
    select 1 from pg_indexes
     where schemaname = 'billing'
       and indexname = 'refunds_provider_refund_unique'
  ) then
    raise exception 'TEST FAILURE: original global provider refund uniqueness guard was removed';
  end if;

  -- Same scoped refund ID cannot be assigned twice.
  begin
    insert into billing.refunds (
      transaction_id, provider_refund_id, amount_minor, currency,
      status, reason_code, idempotency_key
    ) values (
      transaction_id_value_2, 'refund-scope-provider-refund-001',
      1000, 'XAF', 'requested', 'test_duplicate', 'refund-scope-key-000003'
    );
    raise exception 'TEST FAILURE: duplicate provider refund ID was accepted';
  exception when unique_violation then
    null;
  end;

  raise notice 'PASS: refund scope derives from immutable parent transaction';
  raise notice 'PASS: mismatched provider/account/environment is rejected';
  raise notice 'PASS: normalized refund event evidence is immutable once assigned';
  raise notice 'PASS: unnormalized event cannot enter processing';
  raise notice 'PASS: global and scoped refund identity uniqueness guards remain present';
end;
$test$;

rollback;
