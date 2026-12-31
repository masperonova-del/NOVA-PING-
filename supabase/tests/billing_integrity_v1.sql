-- Billing integrity v1 regression tests.
-- Run only against a disposable local/test Supabase database after applying
-- migrations. The enclosing transaction is rolled back; no rows persist.
begin;

do $test$
declare
  user_a uuid := gen_random_uuid();
  user_b uuid := gen_random_uuid();
  plan_weekly record;
  plan_monthly record;
  order_id uuid := gen_random_uuid();
  order_b_id uuid := gen_random_uuid();
  transaction_id uuid := gen_random_uuid();
  paid_at_value timestamptz := now();
  starts_at_value timestamptz := now();
  reservation_version bigint;
begin
  insert into auth.users (id, aud, role, email, encrypted_password, email_confirmed_at, created_at, updated_at)
  values
    (user_a, 'authenticated', 'authenticated', user_a::text || '@billing-integrity.test', '', now(), now(), now()),
    (user_b, 'authenticated', 'authenticated', user_b::text || '@billing-integrity.test', '', now(), now(), now());

  select id, code, duration_days into strict plan_weekly
    from billing.plans where code = 'weekly';
  select id, code, duration_days into strict plan_monthly
    from billing.plans where code = 'monthly';

  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference, created_at, expires_at, paid_at
  ) values (
    order_id, user_a, plan_weekly.id, plan_weekly.code, plan_weekly.duration_days,
    'GA', 'XAF', 1000, 'paid', 'integrity-test-key-0001',
    'test_provider', 'integrity-order-ref-0001', paid_at_value,
    paid_at_value + interval '30 minutes', paid_at_value
  );

  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference, created_at, expires_at, paid_at
  ) values (
    order_b_id, user_b, plan_weekly.id, plan_weekly.code, plan_weekly.duration_days,
    'GA', 'XAF', 1000, 'paid', 'integrity-test-key-0002',
    'test_provider', 'integrity-order-ref-0002', paid_at_value,
    paid_at_value + interval '30 minutes', paid_at_value
  );

  insert into billing.transactions (
    id, order_id, provider_code, provider_transaction_id,
    amount_minor, currency, status, verified_at, created_at
  ) values (
    transaction_id, order_id, 'test_provider', 'integrity-transaction-0001',
    1000, 'XAF', 'succeeded', paid_at_value, paid_at_value
  );

  -- Valid subscription: source order owner/plan match and duration snapshot is exact.
  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    user_a, plan_weekly.id, order_id, 'active',
    starts_at_value, starts_at_value + interval '7 days'
  );

  -- An order belonging to user B cannot grant an entitlement to user A.
  begin
    insert into billing.subscriptions (
      user_id, plan_id, source_order_id, status, starts_at, ends_at
    ) values (
      user_a, plan_weekly.id, order_b_id, 'active',
      starts_at_value, starts_at_value + interval '7 days'
    );
    raise exception 'TEST FAILURE: cross-owner subscription was accepted';
  exception when foreign_key_violation then
    null;
  end;

  -- The subscription plan must also match the source order's plan.
  begin
    insert into billing.subscriptions (
      user_id, plan_id, source_order_id, status, starts_at, ends_at
    ) values (
      user_b, plan_monthly.id, order_b_id, 'active',
      starts_at_value, starts_at_value + interval '30 days'
    );
    raise exception 'TEST FAILURE: mismatched subscription plan was accepted';
  exception when foreign_key_violation or check_violation then
    null;
  end;

  -- A transaction cannot claim a different amount from the order.
  begin
    insert into billing.transactions (
      order_id, provider_code, provider_transaction_id,
      amount_minor, currency, status, verified_at
    ) values (
      order_id, 'test_provider', 'integrity-transaction-wrong-amount',
      999, 'XAF', 'succeeded', now()
    );
    raise exception 'TEST FAILURE: mismatched transaction amount was accepted';
  exception when check_violation then
    null;
  end;

  -- A successful capture requires provider-side transaction identity.
  begin
    insert into billing.transactions (
      order_id, provider_code, provider_transaction_id,
      amount_minor, currency, status, verified_at
    ) values (
      order_id, 'test_provider', null, 1000, 'XAF', 'succeeded', now()
    );
    raise exception 'TEST FAILURE: successful capture without provider transaction ID was accepted';
  exception when check_violation then
    null;
  end;

  -- Financial terms cannot be rewritten after a transaction exists.
  begin
    update billing.orders set amount_minor = 2000 where id = order_id;
    raise exception 'TEST FAILURE: order amount was mutable after transaction creation';
  exception when check_violation then
    null;
  end;

  -- Provider events cannot be attributed to an order owned by another provider.
  begin
    insert into billing.provider_events (
      provider_code, provider_event_id, order_id, payload_digest
    ) values (
      'other_provider', 'integrity-event-wrong-provider', order_id,
      repeat('a', 64)
    );
    raise exception 'TEST FAILURE: mismatched provider event was accepted';
  exception when check_violation then
    null;
  end;

  -- Pending/requested refunds reserve capacity, not only succeeded refunds.
  insert into billing.refunds (
    transaction_id, idempotency_key, amount_minor, currency, status, reason_code
  ) values (
    transaction_id, 'refund-idempotency-key-0001', 600, 'XAF', 'requested', 'test_partial'
  );

  -- A repeated refund request key for the same transaction must fail.
  begin
    insert into billing.refunds (
      transaction_id, idempotency_key, amount_minor, currency, status, reason_code
    ) values (
      transaction_id, 'refund-idempotency-key-0001', 1, 'XAF', 'requested', 'test_duplicate'
    );
    raise exception 'TEST FAILURE: duplicate refund idempotency key was accepted';
  exception when unique_violation then
    null;
  end;

  insert into billing.refunds (
    transaction_id, idempotency_key, amount_minor, currency, status, reason_code
  ) values (
    transaction_id, 'refund-idempotency-key-0002', 400, 'XAF', 'pending', 'test_remainder'
  );

  -- A further reservation would exceed the captured amount and must fail.
  begin
    insert into billing.refunds (
      transaction_id, idempotency_key, amount_minor, currency, status, reason_code
    ) values (
      transaction_id, 'refund-idempotency-key-0003', 1, 'XAF', 'requested', 'test_overrun'
    );
    raise exception 'TEST FAILURE: over-refund reservation was accepted';
  exception when check_violation then
    null;
  end;

  select refund_reservation_version into strict reservation_version
    from billing.transactions where id = transaction_id;

  if reservation_version <> 2 then
    raise exception 'TEST FAILURE: refund reservation version should be 2, got %', reservation_version;
  end if;

  -- A refund in a different currency must fail.
  begin
    insert into billing.refunds (
      transaction_id, idempotency_key, amount_minor, currency, status, reason_code
    ) values (
      transaction_id, 'refund-idempotency-key-0004', 1, 'USD', 'requested', 'test_currency'
    );
    raise exception 'TEST FAILURE: refund currency mismatch was accepted';
  exception when check_violation then
    null;
  end;
end;
$test$;

rollback;
