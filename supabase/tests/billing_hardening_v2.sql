-- Billing hardening v2 regression tests.
-- Disposable PostgreSQL/Supabase-compatible database only; all valid fixtures roll back.
begin;

do $test$
declare
  test_user uuid := gen_random_uuid();
  plan_weekly record;
  plan_monthly record;
  order_a uuid := gen_random_uuid();
  order_b uuid := gen_random_uuid();
  unpaid_order uuid := gen_random_uuid();
  reconciliation_order uuid := gen_random_uuid();
  tx_a uuid := gen_random_uuid();
  reconciliation_tx uuid := gen_random_uuid();
  tx_b uuid := gen_random_uuid();
  event_a uuid := gen_random_uuid();
  subscription_a uuid := gen_random_uuid();
  now_value timestamptz := clock_timestamp();
begin
  insert into auth.users (id, aud, role, email, encrypted_password, email_confirmed_at, created_at, updated_at)
  values (test_user, 'authenticated', 'authenticated',
          test_user::text || '@billing-hardening.test', '', now_value, now_value, now_value);

  select id, code, duration_days into strict plan_weekly
    from billing.plans where code = 'weekly';
  select id, code, duration_days into strict plan_monthly
    from billing.plans where code = 'monthly';

  -- Two valid paid orders and a succeeded capture form the immutable identity fixture.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at,paid_at
  ) values
    (order_a,test_user,plan_weekly.id,plan_weekly.code,plan_weekly.duration_days,'GA','XAF',
     1000,'paid','hardening-order-key-0001','test_provider','hardening-order-ref-001',
     now_value,now_value+interval '30 minutes',now_value),
    (order_b,test_user,plan_monthly.id,plan_monthly.code,plan_monthly.duration_days,'GA','XAF',
     2000,'paid','hardening-order-key-0002','test_provider','hardening-order-ref-002',
     now_value,now_value+interval '30 minutes',now_value);

  insert into billing.transactions (
    id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,verified_at,created_at
  ) values
    (tx_a,order_a,'test_provider','hardening-provider-tx-001',1000,'XAF','succeeded',now_value,now_value),
    (tx_b,order_b,'test_provider','hardening-provider-tx-002',2000,'XAF','succeeded',now_value,now_value);

  -- A paid order inserted without a successful capture must fail at transaction end.
  begin
    insert into billing.orders (
      id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
      amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at,paid_at
    ) values (
      gen_random_uuid(),test_user,plan_weekly.id,plan_weekly.code,plan_weekly.duration_days,'GA','XAF',
      1000,'paid','hardening-invalid-paid-001','test_provider','hardening-invalid-paid-ref',
      now_value,now_value+interval '30 minutes',now_value
    );
    set constraints all immediate;
    raise exception 'TEST FAILURE: paid order without capture committed';
  exception when check_violation then
    null;
  end;

  -- A verified capture may be recorded while its order remains pending;
  -- this is the recoverable state used by server-side reconciliation.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at
  ) values (
    reconciliation_order,test_user,plan_weekly.id,plan_weekly.code,plan_weekly.duration_days,'GA','XAF',
    1000,'pending','hardening-reconciliation-order-01','test_provider','hardening-reconciliation-ref',
    now_value,now_value+interval '30 minutes'
  );
  insert into billing.transactions (
    id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,verified_at,created_at
  ) values (
    reconciliation_tx,reconciliation_order,'test_provider','hardening-reconciliation-tx',
    1000,'XAF','succeeded',now_value,now_value
  );

  -- A succeeded transaction without verification evidence must fail.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at
  ) values (
    unpaid_order,test_user,plan_weekly.id,plan_weekly.code,plan_weekly.duration_days,'GA','XAF',
    1000,'pending','hardening-unpaid-order-01','test_provider','hardening-unpaid-ref',
    now_value,now_value+interval '30 minutes'
  );

  begin
    insert into billing.transactions (
      order_id,provider_code,provider_transaction_id,amount_minor,currency,status,verified_at,created_at
    ) values (
      unpaid_order,'test_provider','hardening-invalid-success-tx',1000,'XAF','succeeded',null,now_value
    );
    set constraints all immediate;
    raise exception 'TEST FAILURE: succeeded transaction against unpaid order committed';
  exception when check_violation then
    null;
  end;

  -- Price and idempotency snapshots are immutable even before payment activity.
  begin
    update billing.orders set amount_minor=amount_minor+1 where id=unpaid_order;
    raise exception 'TEST FAILURE: unpaid order amount snapshot changed';
  exception when check_violation then
    null;
  end;
  begin
    update billing.orders set idempotency_key='rewritten-order-idempotency-key'
     where id=unpaid_order;
    raise exception 'TEST FAILURE: order idempotency key changed';
  exception when check_violation then
    null;
  end;

  -- Transaction order/provider/amount/currency identity cannot be reassigned.
  begin
    update billing.transactions set order_id=order_b where id=tx_a;
    raise exception 'TEST FAILURE: transaction order binding changed';
  exception when check_violation then
    null;
  end;
  begin
    update billing.transactions set provider_code='other_provider' where id=tx_a;
    raise exception 'TEST FAILURE: transaction provider changed';
  exception when check_violation then
    null;
  end;
  begin
    update billing.transactions set provider_transaction_id='different-provider-tx' where id=tx_a;
    raise exception 'TEST FAILURE: provider transaction ID changed';
  exception when check_violation then
    null;
  end;

  -- Order owner/plan snapshot/market cannot change after payment activity.
  begin
    update billing.orders set plan_id=plan_monthly.id,
      plan_code_snapshot=plan_monthly.code,
      duration_days_snapshot=plan_monthly.duration_days
     where id=order_a;
    raise exception 'TEST FAILURE: paid order plan snapshot changed';
  exception when check_violation then
    null;
  end;
  begin
    update billing.orders set market_code='FR' where id=order_a;
    raise exception 'TEST FAILURE: paid order market changed';
  exception when check_violation then
    null;
  end;

  -- Provider event may be bound once, but cannot be moved to another order.
  insert into billing.provider_events (
    id,provider_code,provider_event_id,order_id,payload_digest,processing_status
  ) values (
    event_a,'test_provider','hardening-event-001',order_a,repeat('a',64),'received'
  );
  begin
    update billing.provider_events set order_id=order_b where id=event_a;
    raise exception 'TEST FAILURE: provider event order binding changed';
  exception when check_violation then
    null;
  end;

  begin
    update billing.provider_events set metadata='{"rewritten":true}'::jsonb where id=event_a;
    raise exception 'TEST FAILURE: provider event metadata changed';
  exception when check_violation then
    null;
  end;
  begin
    update billing.provider_events set received_at=received_at+interval '1 second' where id=event_a;
    raise exception 'TEST FAILURE: provider event received_at changed';
  exception when check_violation then
    null;
  end;
  update billing.provider_events set processing_status='processing' where id=event_a;
  update billing.provider_events set processing_status='processed',processed_at=now_value where id=event_a;
  begin
    update billing.provider_events set processed_at=processed_at+interval '1 second' where id=event_a;
    raise exception 'TEST FAILURE: provider event processed_at changed';
  exception when check_violation then
    null;
  end;
  begin
    update billing.provider_events set failure_code='rewritten' where id=event_a;
    raise exception 'TEST FAILURE: terminal provider event failure_code changed';
  exception when check_violation then
    null;
  end;

  -- Subscription identity and exact entitlement period are immutable.
  insert into billing.subscriptions (
    id,user_id,plan_id,source_order_id,status,starts_at,ends_at
  ) values (
    subscription_a,test_user,plan_weekly.id,order_a,'active',
    now_value,now_value+interval '7 days'
  );
  begin
    update billing.subscriptions set ends_at=ends_at+interval '1 day' where id=subscription_a;
    raise exception 'TEST FAILURE: subscription end was mutable';
  exception when check_violation then
    null;
  end;
  begin
    update billing.subscriptions set source_order_id=order_b where id=subscription_a;
    raise exception 'TEST FAILURE: subscription source order was mutable';
  exception when check_violation then
    null;
  end;

  -- Terminal statuses cannot be supplied as the initial row state.
  begin
    insert into billing.orders (
      user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
      amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at
    ) values (
      test_user,plan_weekly.id,plan_weekly.code,plan_weekly.duration_days,'GA','XAF',
      1000,'cancelled','hardening-initial-terminal-order','test_provider','hardening-terminal-order-ref',
      now_value,now_value+interval '30 minutes'
    );
    raise exception 'TEST FAILURE: terminal order initial state accepted';
  exception when check_violation then
    null;
  end;

  begin
    insert into billing.transactions (
      order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at
    ) values (
      unpaid_order,'test_provider','hardening-initial-failed-tx',1000,'XAF','failed',now_value
    );
    raise exception 'TEST FAILURE: terminal transaction initial state accepted';
  exception when check_violation then
    null;
  end;

  begin
    insert into billing.provider_events (
      provider_code,provider_event_id,order_id,payload_digest,processing_status,processed_at
    ) values (
      'test_provider','hardening-initial-processed-event',order_a,repeat('b',64),'processed',now_value
    );
    raise exception 'TEST FAILURE: processed event initial state accepted';
  exception when check_violation then
    null;
  end;

  -- A provider refund ID can be attached once but cannot later be reassigned.
  insert into billing.refunds (
    transaction_id,idempotency_key,amount_minor,currency,status,reason_code
  ) values (
    tx_a,'hardening-refund-key-000001',1000,'XAF','requested','test_identity'
  );
  begin
    update billing.refunds set reason_code='rewritten_reason'
     where transaction_id=tx_a;
    raise exception 'TEST FAILURE: refund reason_code changed';
  exception when check_violation then
    null;
  end;
  update billing.refunds set provider_refund_id='hardening-provider-refund-001'
   where transaction_id=tx_a;
  begin
    update billing.refunds set provider_refund_id='hardening-provider-refund-002'
     where transaction_id=tx_a;
    raise exception 'TEST FAILURE: provider refund identity changed';
  exception when check_violation then
    null;
  end;

  -- Flush the initial paid/succeeded fixture checks before exercising a later refund.
  set constraints all immediate;
  set constraints all deferred;

  -- A fully refunded capture cannot leave its order in the paid state.
  begin
    update billing.refunds set status='pending' where transaction_id=tx_a;
    update billing.refunds set status='succeeded' where transaction_id=tx_a;
    update billing.transactions set status='refunded' where id=tx_a;
    set constraints all immediate;
    raise exception 'TEST FAILURE: refunded transaction left its order paid';
  exception when check_violation then
    null;
  end;

  -- The complete transaction -> order transition is valid when committed together.
  update billing.refunds set status='pending' where transaction_id=tx_a;
  update billing.refunds set status='succeeded' where transaction_id=tx_a;
  update billing.transactions set status='refunded' where id=tx_a;
  update billing.orders set status='refunded' where id=order_a;
  set constraints all immediate;

  -- Ledger history must not be removable by row deletes.
  begin
    delete from billing.orders where id=order_a;
    raise exception 'TEST FAILURE: order delete was accepted';
  exception when check_violation then
    null;
  end;
  begin
    delete from billing.transactions where id=tx_a;
    raise exception 'TEST FAILURE: transaction delete was accepted';
  exception when check_violation then
    null;
  end;
  begin
    delete from billing.provider_events where id=event_a;
    raise exception 'TEST FAILURE: provider event delete was accepted';
  exception when check_violation then
    null;
  end;
  begin
    delete from billing.subscriptions where id=subscription_a;
    raise exception 'TEST FAILURE: subscription delete was accepted';
  exception when check_violation then
    null;
  end;
  begin
    delete from billing.refunds where transaction_id=tx_a;
    raise exception 'TEST FAILURE: refund delete was accepted';
  exception when check_violation then
    null;
  end;

  if has_table_privilege('service_role','billing.orders','DELETE')
     or has_table_privilege('service_role','billing.orders','TRUNCATE')
     or has_table_privilege('service_role','billing.transactions','DELETE')
     or has_table_privilege('service_role','billing.transactions','TRUNCATE')
     or has_table_privilege('service_role','billing.provider_events','DELETE')
     or has_table_privilege('service_role','billing.provider_events','TRUNCATE')
     or has_table_privilege('service_role','billing.subscriptions','DELETE')
     or has_table_privilege('service_role','billing.subscriptions','TRUNCATE')
     or has_table_privilege('service_role','billing.refunds','DELETE')
     or has_table_privilege('service_role','billing.refunds','TRUNCATE') then
    raise exception 'TEST FAILURE: service_role retains ledger DELETE or TRUNCATE privileges';
  end if;

  raise notice 'PASS: v2 blocks unsupported paid/succeeded initial states and protects financial identity bindings';
end;
$test$;

rollback;
