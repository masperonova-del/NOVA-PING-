-- Service-role-only public bridge tests for the private Billing schema.
-- Disposable PostgreSQL/Supabase-compatible database only; all fixtures roll back.
begin;

do $test$
declare
  user_id uuid := gen_random_uuid();
  account_id uuid := gen_random_uuid();
  order_id uuid := gen_random_uuid();
  transaction_id uuid := gen_random_uuid();
  plan_id uuid;
  context_value jsonb;
  now_value timestamptz := clock_timestamp();
  denied boolean := false;
begin
  if not has_function_privilege('service_role',
       'public.get_sebpay_refund_context_v1(uuid,text)', 'EXECUTE')
     or has_function_privilege('anon',
       'public.get_sebpay_refund_context_v1(uuid,text)', 'EXECUTE')
     or has_function_privilege('authenticated',
       'public.get_sebpay_refund_context_v1(uuid,text)', 'EXECUTE')
     or not has_function_privilege('service_role',
       'public.process_verified_sebpay_refund_event_v3(uuid,text,text,text,text,text,text,numeric,text,numeric,text,text)', 'EXECUTE')
     or has_function_privilege('anon',
       'public.process_verified_sebpay_refund_event_v3(uuid,text,text,text,text,text,text,numeric,text,numeric,text,text)', 'EXECUTE')
     or has_function_privilege('authenticated',
       'public.process_verified_sebpay_refund_event_v3(uuid,text,text,text,text,text,text,numeric,text,numeric,text,text)', 'EXECUTE') then
    raise exception 'TEST FAILURE: bridge execute grants are not service_role-only';
  end if;

  insert into auth.users (
    id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at
  ) values (
    user_id,'authenticated','authenticated',user_id::text || '@sebpay-bridge.test','',
    now_value,now_value,now_value
  );
  select id into strict plan_id from billing.plans where code='weekly';

  insert into billing.provider_accounts (
    id,provider_code,environment,account_key,active
  ) values (account_id,'sebpay','test','sebpay-bridge-test-account',true);

  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    provider_payment_kind,provider_checkout_session_id,created_at,expires_at
  ) values (
    order_id,user_id,plan_id,'weekly',7,'GA','XAF',1000,'paid',
    'sebpay-bridge-order-000001','sebpay','NOVA-SEBPAY-BRIDGE-01',account_id,
    'checkout','sebpay-bridge-session-01',now_value,now_value+interval '30 minutes'
  );

  insert into billing.transactions (
    id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,
    provider_account_id,verified_at,created_at
  ) values (
    transaction_id,order_id,'sebpay','sebpay-bridge-payment-01',1000,'XAF','succeeded',
    account_id,now_value,now_value
  );

  insert into billing.refunds (
    transaction_id,provider_refund_id,amount_minor,currency,status,reason_code,idempotency_key,provider_account_id
  ) values (
    transaction_id,'sebpay-bridge-refund-01',250,'XAF','pending','customer_request',
    'sebpay-bridge-refund-idem-0001',account_id
  );

  context_value := public.get_sebpay_refund_context_v1(account_id,'sebpay-bridge-refund-01');
  if context_value->>'status' <> 'matched'
     or context_value#>>'{refund,provider_refund_id}' <> 'sebpay-bridge-refund-01'
     or context_value#>>'{transaction,provider_transaction_id}' <> 'sebpay-bridge-payment-01'
     or context_value#>>'{order,provider_reference}' <> 'NOVA-SEBPAY-BRIDGE-01'
     or context_value#>>'{order,provider_checkout_session_id}' <> 'sebpay-bridge-session-01' then
    raise exception 'TEST FAILURE: bridge did not return the exact account-scoped parent context';
  end if;

  context_value := public.get_sebpay_refund_context_v1(account_id,'unknown-refund');
  if context_value->>'status' <> 'unmatched' then
    raise exception 'TEST FAILURE: unknown refund was not reported unmatched';
  end if;

  update billing.provider_accounts set active=false where id=account_id;
  begin
    perform public.get_sebpay_refund_context_v1(account_id,'sebpay-bridge-refund-01');
  exception when check_violation then
    denied := true;
  end;
  if not denied then
    raise exception 'TEST FAILURE: inactive SebPay account was accepted';
  end if;

  raise notice 'PASS service-role bridge grants: service_role only';
  raise notice 'PASS service-role bridge: exact refund -> transaction -> order context';
  raise notice 'PASS service-role bridge: unmatched refund and inactive account fail closed';
end;
$test$;

rollback;
