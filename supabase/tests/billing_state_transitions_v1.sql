-- Billing state transition v1 tests.
-- Disposable PostgreSQL/Supabase-compatible test database only. All changes roll back.
begin;

do $test$
declare
  user_id uuid := gen_random_uuid();
  weekly record;
  order_paid uuid := gen_random_uuid();
  order_failed uuid := gen_random_uuid();
  order_cancelled uuid := gen_random_uuid();
  order_expired uuid := gen_random_uuid();
  order_refund uuid := gen_random_uuid();
  order_refund_failed uuid := gen_random_uuid();
  tx_paid uuid := gen_random_uuid();
  tx_refund uuid := gen_random_uuid();
  tx_refund_failed uuid := gen_random_uuid();
  event_processed uuid := gen_random_uuid();
  event_ignored uuid := gen_random_uuid();
  event_retry uuid := gen_random_uuid();
  now_value timestamptz := clock_timestamp();
begin
  insert into auth.users (id, aud, role, email, encrypted_password, email_confirmed_at, created_at, updated_at)
  values (user_id, 'authenticated', 'authenticated', user_id::text || '@billing-state.test', '', now_value, now_value, now_value);

  select id, code, duration_days into strict weekly
    from billing.plans where code = 'weekly';

  -- Fixtures for legal order transitions.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at,paid_at
  ) values
    (order_paid,user_id,weekly.id,weekly.code,weekly.duration_days,'GA','XAF',1000,'pending','state-order-paid-0001','test_provider','state-ref-paid',now_value,now_value+interval '30 minutes',null),
    (order_failed,user_id,weekly.id,weekly.code,weekly.duration_days,'GA','XAF',1000,'created','state-order-failed-01','test_provider','state-ref-failed',now_value,now_value+interval '30 minutes',null),
    (order_cancelled,user_id,weekly.id,weekly.code,weekly.duration_days,'GA','XAF',1000,'created','state-order-cancelled1','test_provider','state-ref-cancelled',now_value,now_value+interval '30 minutes',null),
    (order_expired,user_id,weekly.id,weekly.code,weekly.duration_days,'GA','XAF',1000,'created','state-order-expired-001','test_provider','state-ref-expired',now_value,now_value+interval '30 minutes',null),
    (order_refund,user_id,weekly.id,weekly.code,weekly.duration_days,'GA','XAF',1000,'paid','state-order-refund-001','test_provider','state-refund',now_value,now_value+interval '30 minutes',now_value),
    (order_refund_failed,user_id,weekly.id,weekly.code,weekly.duration_days,'GA','XAF',1000,'paid','state-order-refund-f01','test_provider','state-refund-failed',now_value,now_value+interval '30 minutes',now_value);

  insert into billing.transactions (
    id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at
  ) values (tx_paid,order_paid,'test_provider','state-tx-paid',1000,'XAF','pending',now_value);
  update billing.transactions set status='succeeded', verified_at=now_value where id=tx_paid;
  update billing.orders set status='paid', paid_at=now_value where id=order_paid;
  update billing.orders set status='pending' where id=order_failed;
  update billing.orders set status='failed' where id=order_failed;
  update billing.orders set status='pending' where id=order_cancelled;
  update billing.orders set status='cancelled' where id=order_cancelled;
  update billing.orders set status='expired' where id=order_expired;

  -- Failed/cancelled/expired/refunded orders are terminal.
  begin
    update billing.orders set status='pending' where id=order_failed;
    raise exception 'TEST FAILURE: failed order reopened';
  exception when check_violation then null;
  end;
  begin
    update billing.orders set status='pending' where id=order_cancelled;
    raise exception 'TEST FAILURE: cancelled order reopened';
  exception when check_violation then null;
  end;
  begin
    update billing.orders set status='pending' where id=order_expired;
    raise exception 'TEST FAILURE: expired order reopened';
  exception when check_violation then null;
  end;

  -- A full refund sequence: requested -> pending -> succeeded -> transaction refunded -> order refunded.
  insert into billing.transactions (
    id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,verified_at,created_at
  ) values
    (tx_refund,order_refund,'test_provider','state-tx-refund',1000,'XAF','succeeded',now_value,now_value),
    (tx_refund_failed,order_refund_failed,'test_provider','state-tx-refund-failed',1000,'XAF','succeeded',now_value,now_value);

  insert into billing.refunds (
    transaction_id,idempotency_key,amount_minor,currency,status,reason_code
  ) values
    (tx_refund,'state-refund-key-000001',1000,'XAF','requested','test_full'),
    (tx_refund_failed,'state-refund-key-000002',1000,'XAF','requested','test_failed');

  update billing.refunds set status='pending' where transaction_id=tx_refund;
  update billing.refunds set status='succeeded' where transaction_id=tx_refund;
  update billing.transactions set status='refunded' where id=tx_refund;
  update billing.orders set status='refunded' where id=order_refund;

  update billing.refunds set status='failed' where transaction_id=tx_refund_failed;

  begin
    update billing.refunds set status='succeeded' where transaction_id=tx_refund_failed;
    raise exception 'TEST FAILURE: failed refund became successful';
  exception when check_violation then null;
  end;
  begin
    update billing.transactions set status='succeeded' where id=tx_refund;
    raise exception 'TEST FAILURE: refunded transaction reopened';
  exception when check_violation then null;
  end;
  begin
    update billing.orders set status='paid' where id=order_refund;
    raise exception 'TEST FAILURE: refunded order reopened';
  exception when check_violation then null;
  end;

  -- A transaction cannot become refunded while successful refunds are partial.
  begin
    update billing.transactions set status='refunded' where id=tx_refund_failed;
    raise exception 'TEST FAILURE: transaction refunded without full successful refund';
  exception when check_violation then null;
  end;

  -- Provider event lifecycle and immutable identity/digest.
  insert into billing.provider_events (
    id,provider_code,provider_event_id,order_id,payload_digest,processing_status
  ) values
    (event_processed,'test_provider','state-event-processed',order_paid,repeat('b',64),'received'),
    (event_ignored,'test_provider','state-event-ignored',order_paid,repeat('c',64),'received'),
    (event_retry,'test_provider','state-event-retry',order_paid,repeat('d',64),'received');

  update billing.provider_events set processing_status='processing' where id=event_processed;
  update billing.provider_events set processing_status='processed', processed_at=clock_timestamp() where id=event_processed;
  update billing.provider_events set processing_status='ignored' where id=event_ignored;
  update billing.provider_events set processing_status='processing' where id=event_retry;
  update billing.provider_events set processing_status='failed', failure_code='test_retry' where id=event_retry;
  update billing.provider_events set processing_status='processing', failure_code=null where id=event_retry;

  begin
    update billing.provider_events set processing_status='received' where id=event_processed;
    raise exception 'TEST FAILURE: processed event reopened';
  exception when check_violation then null;
  end;
  begin
    update billing.provider_events set payload_digest=repeat('e',64) where id=event_retry;
    raise exception 'TEST FAILURE: provider event digest was mutable';
  exception when check_violation then null;
  end;

  -- Illegal forward skips are rejected.
  begin
    update billing.orders set status='paid', paid_at=clock_timestamp() where id=order_expired;
    raise exception 'TEST FAILURE: expired order transitioned to paid';
  exception when check_violation then null;
  end;
  begin
    update billing.provider_events set processing_status='processed' where id=event_ignored;
    raise exception 'TEST FAILURE: provider event skipped processing state';
  exception when check_violation then null;
  end;
end;
$test$;

rollback;
