-- SebPay trusted payment lookup identity tests.
-- Disposable PostgreSQL/Supabase-compatible database only; all fixtures roll back.
begin;

do $test$
declare
  user_id uuid := gen_random_uuid();
  account_id uuid := gen_random_uuid();
  collection_order_id uuid := gen_random_uuid();
  checkout_order_id uuid := gen_random_uuid();
  invalid_order_id uuid := gen_random_uuid();
  plan_id uuid;
  now_value timestamptz := clock_timestamp();
  failed boolean;
begin
  insert into auth.users (
    id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at
  ) values (
    user_id,'authenticated','authenticated',user_id::text || '@sebpay-lookup.test','',
    now_value,now_value,now_value
  );

  select id into strict plan_id from billing.plans where code='weekly';

  insert into billing.provider_accounts (
    id,provider_code,environment,account_key,active
  ) values (account_id,'sebpay','test','sebpay-lookup-identity-test',true);

  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    provider_payment_kind,provider_checkout_session_id,created_at,expires_at
  ) values
    (collection_order_id,user_id,plan_id,'weekly',7,'GA','XAF',1000,'pending',
     'sebpay-lookup-collection-0001','sebpay','sebpay-collection-ref-01',account_id,
     'collection',null,now_value,now_value+interval '30 minutes'),
    (checkout_order_id,user_id,plan_id,'weekly',7,'GA','XAF',1000,'pending',
     'sebpay-lookup-checkout-00001','sebpay','sebpay-checkout-ref-01',account_id,
     'checkout','sebpay-session-0001',now_value,now_value+interval '30 minutes');

  if not exists (
    select 1 from billing.orders
     where id=collection_order_id
       and provider_payment_kind='collection'
       and provider_checkout_session_id is null
  ) or not exists (
    select 1 from billing.orders
     where id=checkout_order_id
       and provider_payment_kind='checkout'
       and provider_checkout_session_id='sebpay-session-0001'
  ) then
    raise exception 'TEST FAILURE: valid SebPay lookup identities were not persisted';
  end if;

  -- A checkout order without a persisted session ID must be rejected.
  failed := false;
  begin
    insert into billing.orders (
      id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
      amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
      provider_payment_kind,provider_checkout_session_id,created_at,expires_at
    ) values (
      invalid_order_id,user_id,plan_id,'weekly',7,'GA','XAF',1000,'pending',
      'sebpay-lookup-invalid-0001','sebpay','sebpay-invalid-ref-01',account_id,
      'checkout',null,now_value,now_value+interval '30 minutes'
    );
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: checkout without session identity was accepted';
  end if;

  -- A lookup kind may be assigned once, but cannot be silently changed later.
  failed := false;
  begin
    update billing.orders
       set provider_payment_kind='collection',
           provider_checkout_session_id=null
     where id=checkout_order_id;
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: immutable checkout identity was changed';
  end if;

  -- Checkout session IDs are unique within the trusted merchant account.
  failed := false;
  begin
    insert into billing.orders (
      id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
      amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
      provider_payment_kind,provider_checkout_session_id,created_at,expires_at
    ) values (
      gen_random_uuid(),user_id,plan_id,'weekly',7,'GA','XAF',1000,'pending',
      'sebpay-lookup-duplicate-0001','sebpay','sebpay-duplicate-ref-01',account_id,
      'checkout','sebpay-session-0001',now_value,now_value+interval '30 minutes'
    );
  exception when unique_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: duplicate checkout session ID was accepted';
  end if;

  raise notice 'PASS SebPay lookup identity: collection and checkout modes persist distinctly';
  raise notice 'PASS SebPay lookup identity: checkout requires a trusted persisted session ID';
  raise notice 'PASS SebPay lookup identity: lookup identity is immutable and account-unique';
end;
$test$;

rollback;
