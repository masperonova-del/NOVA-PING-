-- NOVA PING Billing subscription policy v1 regression tests.
-- Test-only helpers live in pg_temp. This file is executed only against disposable PostgreSQL.
-- No production grant function, endpoint, provider integration, or live Supabase write is created.

begin;
set local time zone 'UTC';

create or replace function pg_temp.seed_paid_order_v1(
  p_user_id uuid,
  p_plan_id uuid,
  p_order_id uuid,
  p_key text
) returns uuid
language plpgsql
as $function$
declare
  plan_row record;
  transaction_id uuid := gen_random_uuid();
begin
  select id, code, duration_days into strict plan_row
    from billing.plans where id = p_plan_id;

  insert into billing.orders (
    id, user_id, plan_id, plan_code_snapshot, duration_days_snapshot,
    market_code, currency, amount_minor, status, idempotency_key,
    provider_code, provider_reference, created_at, expires_at
  ) values (
    p_order_id, p_user_id, plan_row.id, plan_row.code, plan_row.duration_days,
    'GA', 'XAF', 1000, 'pending', p_key,
    'test_provider', 'subscription-test-' || p_order_id::text,
    clock_timestamp(), clock_timestamp() + interval '30 minutes'
  );

  insert into billing.transactions (
    id, order_id, provider_code, provider_transaction_id,
    amount_minor, currency, status, created_at
  ) values (
    transaction_id, p_order_id, 'test_provider',
    'subscription-capture-' || p_order_id::text,
    1000, 'XAF', 'pending', clock_timestamp()
  );

  update billing.transactions
     set status = 'succeeded', verified_at = clock_timestamp()
   where id = transaction_id;

  update billing.orders
     set status = 'paid', paid_at = clock_timestamp()
   where id = p_order_id and status = 'pending';

  if not found then
    raise exception 'TEST SETUP FAILURE: order did not become paid';
  end if;

  return p_order_id;
end;
$function$;

create or replace function pg_temp.simulate_test_only_subscription_grant_v1(
  p_source_order_id uuid,
  p_grant_now timestamptz
) returns uuid
language plpgsql
as $function$
declare
  order_row record;
  active_plan_id uuid;
  active_plan_count integer;
  latest_end timestamptz;
  grant_start timestamptz;
  grant_end timestamptz;
  existing_subscription_id uuid;
  created_subscription_id uuid;
begin
  select s.id into existing_subscription_id
    from billing.subscriptions s
   where s.source_order_id = p_source_order_id;

  if existing_subscription_id is not null then
    return existing_subscription_id;
  end if;

  select o.id, o.user_id, o.plan_id, o.duration_days_snapshot, o.status
    into strict order_row
    from billing.orders o
   where o.id = p_source_order_id;

  if order_row.status <> 'paid' then
    raise exception 'test grant requires a paid source order' using errcode = '23514';
  end if;

  -- Serialize every plan decision for one user, including plan-conflict checks.
  perform pg_advisory_xact_lock(
    hashtextextended(order_row.user_id::text, 0)
  );

  -- Re-check idempotency after acquiring the lock.
  select s.id into existing_subscription_id
    from billing.subscriptions s
   where s.source_order_id = p_source_order_id;

  if existing_subscription_id is not null then
    return existing_subscription_id;
  end if;

  select count(distinct s.plan_id)::integer,
         (array_agg(distinct s.plan_id))[1],
         max(s.ends_at)
    into active_plan_count, active_plan_id, latest_end
    from billing.subscriptions s
   where s.user_id = order_row.user_id
     and s.status = 'active'
     and s.starts_at <= p_grant_now
     and p_grant_now < s.ends_at;

  if active_plan_count > 1 then
    raise exception 'test entitlement state has multiple active plans' using errcode = '23514';
  end if;

  if active_plan_count = 1 and active_plan_id <> order_row.plan_id then
    raise exception 'different plan purchase blocked by active entitlement' using errcode = '23514';
  end if;

  if active_plan_count = 1 then
    grant_start := latest_end;
  else
    grant_start := p_grant_now;
  end if;

  grant_end := grant_start + make_interval(days => order_row.duration_days_snapshot::integer);

  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    order_row.user_id, order_row.plan_id, order_row.id, 'active',
    grant_start, grant_end
  )
  returning id into created_subscription_id;

  return created_subscription_id;
end;
$function$;

do $test$
declare
  user_one uuid := gen_random_uuid();
  user_expired uuid := gen_random_uuid();
  user_conflict uuid := gen_random_uuid();
  weekly_plan uuid;
  monthly_plan uuid;
  order_one uuid := gen_random_uuid();
  order_two uuid := gen_random_uuid();
  order_expired_old uuid := gen_random_uuid();
  order_expired_new uuid := gen_random_uuid();
  order_conflict_weekly uuid := gen_random_uuid();
  order_conflict_monthly uuid := gen_random_uuid();
  now_utc timestamptz := clock_timestamp();
  sub_one uuid;
  sub_two uuid;
  replay_id uuid;
  starts_one timestamptz;
  ends_one timestamptz;
  starts_two timestamptz;
  ends_two timestamptz;
  sub_count bigint;
  did_reject boolean;
begin
  insert into auth.users (
    id, aud, role, email, encrypted_password,
    email_confirmed_at, created_at, updated_at
  ) values
    (user_one, 'authenticated', 'authenticated', user_one::text || '@subscription.test', '',
     now_utc, now_utc, now_utc),
    (user_expired, 'authenticated', 'authenticated', user_expired::text || '@subscription.test', '',
     now_utc, now_utc, now_utc),
    (user_conflict, 'authenticated', 'authenticated', user_conflict::text || '@subscription.test', '',
     now_utc, now_utc, now_utc);

  select id into strict weekly_plan from billing.plans where code = 'weekly';
  select id into strict monthly_plan from billing.plans where code = 'monthly';

  -- First grant begins at server time and receives the exact snapshotted duration.
  perform pg_temp.seed_paid_order_v1(user_one, weekly_plan, order_one, 'subscription-order-key-001');
  sub_one := pg_temp.simulate_test_only_subscription_grant_v1(order_one, now_utc);

  select starts_at, ends_at into starts_one, ends_one
    from billing.subscriptions where id = sub_one;

  if starts_one is distinct from now_utc
     or ends_one is distinct from now_utc + interval '7 days' then
    raise exception 'TEST FAILURE: first grant interval is not [server_now, server_now + duration)';
  end if;

  -- Active same-plan purchase starts exactly at the prior exclusive end.
  perform pg_temp.seed_paid_order_v1(user_one, weekly_plan, order_two, 'subscription-order-key-002');
  sub_two := pg_temp.simulate_test_only_subscription_grant_v1(order_two, now_utc + interval '1 day');

  select starts_at, ends_at into starts_two, ends_two
    from billing.subscriptions where id = sub_two;

  if starts_two is distinct from ends_one
     or ends_two is distinct from ends_one + interval '7 days' then
    raise exception 'TEST FAILURE: same-plan purchase did not extend from prior ends_at';
  end if;

  -- Replaying the same source order must return the same row and must not extend again.
  replay_id := pg_temp.simulate_test_only_subscription_grant_v1(order_two, now_utc + interval '2 days');
  select count(*) into sub_count
    from billing.subscriptions where user_id = user_one;

  if replay_id is distinct from sub_two or sub_count <> 2 then
    raise exception 'TEST FAILURE: source-order replay created a duplicate extension';
  end if;

  -- An expired entitlement does not push the new period into the past.
  perform pg_temp.seed_paid_order_v1(user_expired, weekly_plan, order_expired_old, 'subscription-order-key-003');
  insert into billing.subscriptions (
    user_id, plan_id, source_order_id, status, starts_at, ends_at
  ) values (
    user_expired, weekly_plan, order_expired_old, 'expired',
    now_utc - interval '14 days', now_utc - interval '7 days'
  );

  perform pg_temp.seed_paid_order_v1(user_expired, weekly_plan, order_expired_new, 'subscription-order-key-004');
  sub_one := pg_temp.simulate_test_only_subscription_grant_v1(order_expired_new, now_utc);

  select starts_at into starts_one from billing.subscriptions where id = sub_one;
  if starts_one is distinct from now_utc then
    raise exception 'TEST FAILURE: expired entitlement did not restart at server time';
  end if;

  -- A different plan is rejected while another plan is active; no row is inserted.
  perform pg_temp.seed_paid_order_v1(user_conflict, weekly_plan, order_conflict_weekly, 'subscription-order-key-005');
  perform pg_temp.simulate_test_only_subscription_grant_v1(order_conflict_weekly, now_utc);
  perform pg_temp.seed_paid_order_v1(user_conflict, monthly_plan, order_conflict_monthly, 'subscription-order-key-006');

  did_reject := false;
  begin
    perform pg_temp.simulate_test_only_subscription_grant_v1(order_conflict_monthly, now_utc + interval '1 day');
  exception when check_violation then
    did_reject := true;
  end;

  if not did_reject then
    raise exception 'TEST FAILURE: different-plan purchase was not rejected';
  end if;

  select count(*) into sub_count
    from billing.subscriptions where source_order_id = order_conflict_monthly;
  if sub_count <> 0 then
    raise exception 'TEST FAILURE: rejected different-plan purchase wrote an entitlement';
  end if;

  raise notice 'PASS: first entitlement starts at server time with exact plan duration';
  raise notice 'PASS: active same-plan purchase extends from exclusive ends_at';
  raise notice 'PASS: replaying a source order does not extend twice';
  raise notice 'PASS: expired entitlement restarts at server time';
  raise notice 'PASS: different-plan purchase is rejected without an entitlement write';
end;
$test$;

rollback;
