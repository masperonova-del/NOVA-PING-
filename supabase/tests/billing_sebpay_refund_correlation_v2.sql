-- SebPay refund correlation v2 tests.
-- Disposable PostgreSQL/Supabase-compatible database only; all fixtures roll back.
begin;

do $test$
declare
  user_id uuid := gen_random_uuid();
  account_id uuid := gen_random_uuid();
  order_id uuid := gen_random_uuid();
  transaction_id uuid := gen_random_uuid();
  refund_valid uuid := gen_random_uuid();
  refund_wrong_parent uuid := gen_random_uuid();
  refund_wrong_reference uuid := gen_random_uuid();
  refund_wrong_aggregate uuid := gen_random_uuid();
  plan_row record;
  now_value timestamptz := clock_timestamp();
  result_value jsonb;
  failed boolean;
  refund_status text;
  event_count integer;
begin
  insert into auth.users (
    id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at
  ) values (
    user_id,'authenticated','authenticated',user_id::text || '@sebpay-correlation.test','',
    now_value,now_value,now_value
  );

  select id, code, duration_days into strict plan_row
    from billing.plans where code='weekly';

  insert into billing.provider_accounts (
    id,provider_code,environment,account_key,active
  ) values (account_id,'sebpay','test','sebpay-correlation-sandbox',true);

  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    created_at,expires_at,paid_at
  ) values (
    order_id,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',
    1000,'paid','sebpay-correlation-order-0001','sebpay','sebpay-ext-0001',account_id,
    now_value,now_value+interval '30 minutes',now_value
  );

  insert into billing.transactions (
    id,order_id,provider_code,provider_account_id,provider_transaction_id,
    amount_minor,currency,status,verified_at,created_at
  ) values (
    transaction_id,order_id,'sebpay',account_id,'sebpay-original-tx-0001',
    1000,'XAF','succeeded',now_value,now_value
  );

  insert into billing.refunds (
    id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
    status,reason_code,idempotency_key
  ) values
    (refund_valid,transaction_id,account_id,'sebpay-refund-valid',300,'XAF',
     'pending','test_valid','sebpay-idempotency-valid-0001'),
    (refund_wrong_parent,transaction_id,account_id,'sebpay-refund-wrong-parent',100,'XAF',
     'pending','test_wrong_parent','sebpay-idempotency-parent-0001'),
    (refund_wrong_reference,transaction_id,account_id,'sebpay-refund-wrong-reference',100,'XAF',
     'pending','test_wrong_reference','sebpay-idempotency-reference-01'),
    (refund_wrong_aggregate,transaction_id,account_id,'sebpay-refund-wrong-aggregate',100,'XAF',
     'pending','test_wrong_aggregate','sebpay-idempotency-aggregate-01');

  -- Valid event: local provider refund ID, parent payment ID, external reference,
  -- payment snapshot, and aggregate refund snapshot all agree.
  result_value := billing.process_verified_sebpay_refund_event_v2(
    account_id,'sebpay-event-valid-0001',repeat('a',64),'sebpay-refund-valid','succeeded',
    'sebpay-original-tx-0001','sebpay-ext-0001',1000,'XAF',300,'XAF','partial'
  );
  if result_value->>'status' <> 'processed'
     or result_value->>'reconciled' <> 'true' then
    raise exception 'TEST FAILURE: valid SebPay refund was not reconciled: %', result_value;
  end if;

  -- A signed refund ID cannot be rebound to a different original payment.
  failed := false;
  begin
    perform billing.process_verified_sebpay_refund_event_v2(
      account_id,'sebpay-event-wrong-parent',repeat('b',64),'sebpay-refund-wrong-parent','succeeded',
      'attacker-or-wrong-original-id','sebpay-ext-0001',1000,'XAF',400,'XAF','partial'
    );
  exception when check_violation then
    failed := true;
  end;
  select status into refund_status from billing.refunds where id=refund_wrong_parent;
  select count(*) into event_count from billing.provider_events
   where provider_account_id=account_id and provider_event_id='sebpay-event-wrong-parent';
  if not failed or refund_status <> 'pending' or event_count <> 0 then
    raise exception 'TEST FAILURE: wrong original transaction was not rolled back atomically';
  end if;

  -- The provider's external reference must equal the immutable local order reference.
  failed := false;
  begin
    perform billing.process_verified_sebpay_refund_event_v2(
      account_id,'sebpay-event-wrong-reference',repeat('c',64),'sebpay-refund-wrong-reference','succeeded',
      'sebpay-original-tx-0001','different-external-reference',1000,'XAF',400,'XAF','partial'
    );
  exception when check_violation then
    failed := true;
  end;
  select status into refund_status from billing.refunds where id=refund_wrong_reference;
  if not failed or refund_status <> 'pending' then
    raise exception 'TEST FAILURE: wrong external reference was not rolled back atomically';
  end if;

  -- The aggregate from SebPay must equal the local successful-refund ledger after
  -- applying this event; amount/status mismatches cannot commit a refund.
  failed := false;
  begin
    perform billing.process_verified_sebpay_refund_event_v2(
      account_id,'sebpay-event-wrong-aggregate',repeat('d',64),'sebpay-refund-wrong-aggregate','succeeded',
      'sebpay-original-tx-0001','sebpay-ext-0001',1000,'XAF',999,'XAF','partial'
    );
  exception when check_violation then
    failed := true;
  end;
  select status into refund_status from billing.refunds where id=refund_wrong_aggregate;
  if not failed or refund_status <> 'pending' then
    raise exception 'TEST FAILURE: aggregate mismatch was not rolled back atomically';
  end if;

  -- Reject non-XAF / decimal snapshots rather than guessing currency exponents.
  failed := false;
  begin
    perform billing.process_verified_sebpay_refund_event_v2(
      account_id,'sebpay-event-invalid-currency',repeat('e',64),'sebpay-refund-wrong-aggregate','succeeded',
      'sebpay-original-tx-0001','sebpay-ext-0001',1000,'USD',400,'XAF','partial'
    );
  exception when invalid_parameter_value then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: unsupported provider currency snapshot was accepted';
  end if;

  raise notice 'PASS SebPay correlation: exact local refund ID and original payment identity';
  raise notice 'PASS SebPay correlation: wrong parent and external reference roll back all v1 writes';
  raise notice 'PASS SebPay correlation: aggregate amount/status must equal local successful refunds';
  raise notice 'PASS SebPay correlation: currency assumptions fail closed';
end;
$test$;

rollback;
