-- Verified refund webhook RPC regression tests.
-- Disposable PostgreSQL/Supabase-compatible database only; all valid fixtures roll back.
begin;

create or replace function billing.test_force_refund_order_failure_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if old.status = 'paid'
     and new.status = 'refunded'
     and new.id::text = current_setting('billing.test_fail_order_id', true) then
    raise exception 'injected test-only order finalization failure'
      using errcode = '23514';
  end if;
  return new;
end;
$function$;

create trigger test_force_refund_order_failure_v1
before update of status on billing.orders
for each row execute function billing.test_force_refund_order_failure_v1();

do $test$
declare
  user_id uuid := gen_random_uuid();
  plan_row record;
  account_id uuid := gen_random_uuid();
  inactive_account_id uuid := gen_random_uuid();
  other_account_id uuid := gen_random_uuid();
  order_partial uuid := gen_random_uuid();
  order_race uuid := gen_random_uuid();
  order_failure uuid := gen_random_uuid();
  order_rollback uuid := gen_random_uuid();
  tx_partial uuid := gen_random_uuid();
  tx_race uuid := gen_random_uuid();
  tx_failure uuid := gen_random_uuid();
  tx_rollback uuid := gen_random_uuid();
  refund_300 uuid := gen_random_uuid();
  refund_700 uuid := gen_random_uuid();
  refund_race uuid := gen_random_uuid();
  refund_failure uuid := gen_random_uuid();
  refund_rollback uuid := gen_random_uuid();
  now_value timestamptz := clock_timestamp();
  result_value jsonb;
  failed boolean;
  event_status text;
  quarantine_reason text;
  refund_status text;
  transaction_status text;
  order_status text;
  function_args text;
  error_message text;
begin
  if has_function_privilege('anon',
       'billing.process_verified_refund_provider_event_v1(uuid,text,text,text,text)', 'EXECUTE')
     or has_function_privilege('authenticated',
       'billing.process_verified_refund_provider_event_v1(uuid,text,text,text,text)', 'EXECUTE')
     or not has_function_privilege('service_role',
       'billing.process_verified_refund_provider_event_v1(uuid,text,text,text,text)', 'EXECUTE') then
    raise exception 'TEST FAILURE: refund RPC privileges are not service_role-only';
  end if;

  select pg_get_function_arguments(
    'billing.process_verified_refund_provider_event_v1(uuid,text,text,text,text)'::regprocedure
  ) into function_args;
  if function_args ilike '%amount_minor%'
     or function_args ilike '%currency%'
     or function_args ilike '%order_id%'
     or function_args ilike '%transaction_id%'
     or function_args ilike '%user_id%' then
    raise exception 'TEST FAILURE: refund RPC accepts untrusted financial or ownership fields';
  end if;

  insert into auth.users (
    id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at
  ) values (
    user_id,'authenticated','authenticated',user_id::text || '@refund-rpc.test','',
    now_value,now_value,now_value
  );

  select id, code, duration_days into strict plan_row
    from billing.plans where code='weekly';

  insert into billing.provider_accounts (
    id,provider_code,environment,account_key,active
  ) values
    (account_id,'test_provider','test','refund-rpc-test-account',true),
    (inactive_account_id,'test_provider','test','refund-rpc-inactive-account',false),
    (other_account_id,'test_provider','live','refund-rpc-other-active-account',true);

  -- Partial refund path: 300 succeeds while the order and capture remain paid/succeeded.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    created_at,expires_at,paid_at
  ) values (
    order_partial,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',
    1000,'paid','refund-rpc-order-partial-001','test_provider','refund-rpc-order-ref-1',
    account_id,now_value,now_value+interval '30 minutes',now_value
  );
  insert into billing.transactions (
    id,order_id,provider_code,provider_account_id,provider_transaction_id,
    amount_minor,currency,status,verified_at,created_at
  ) values (
    tx_partial,order_partial,'test_provider',account_id,'refund-rpc-tx-partial',
    1000,'XAF','succeeded',now_value,now_value
  );
  insert into billing.refunds (
    id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
    status,reason_code,idempotency_key
  ) values
    (refund_300,tx_partial,account_id,'refund-rpc-provider-refund-300',300,'XAF',
     'pending','test_partial','refund-rpc-idempotency-300-001'),
    (refund_700,tx_partial,account_id,'refund-rpc-provider-refund-700',700,'XAF',
     'pending','test_final','refund-rpc-idempotency-700-001');

  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-300',repeat('a',64),
    'refund-rpc-provider-refund-300','succeeded'
  );
  if result_value->>'status' <> 'processed' then
    raise exception 'TEST FAILURE: partial refund event was not processed: %', result_value;
  end if;

  select status into refund_status from billing.refunds where id=refund_300;
  select status into transaction_status from billing.transactions where id=tx_partial;
  select status into order_status from billing.orders where id=order_partial;
  if refund_status <> 'succeeded' or transaction_status <> 'succeeded' or order_status <> 'paid' then
    raise exception 'TEST FAILURE: partial refund changed parent payment state';
  end if;

  -- Exact event replay is idempotent; same event ID with another digest is rejected.
  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-300',repeat('a',64),
    'refund-rpc-provider-refund-300','succeeded'
  );
  if result_value->>'status' <> 'duplicate' then
    raise exception 'TEST FAILURE: exact event replay was not idempotent: %', result_value;
  end if;

  failed := false;
  begin
    perform billing.process_verified_refund_provider_event_v1(
      account_id,'refund-rpc-event-300',repeat('b',64),
      'refund-rpc-provider-refund-300','succeeded'
    );
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: event digest collision was accepted';
  end if;

  -- Final refund moves transaction and order to refunded atomically.
  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-700',repeat('c',64),
    'refund-rpc-provider-refund-700','succeeded'
  );
  select status into transaction_status from billing.transactions where id=tx_partial;
  select status into order_status from billing.orders where id=order_partial;
  if result_value->>'status' <> 'processed'
     or transaction_status <> 'refunded'
     or order_status <> 'refunded' then
    raise exception 'TEST FAILURE: final refund did not atomically refund transaction and order';
  end if;

  -- A later failure event cannot downgrade an already successful refund.
  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-late-failure',repeat('d',64),
    'refund-rpc-provider-refund-300','failed'
  );
  select status into refund_status from billing.refunds where id=refund_300;
  if result_value->>'status' <> 'ignored' or refund_status <> 'succeeded' then
    raise exception 'TEST FAILURE: late failure event downgraded a successful refund';
  end if;

  -- Webhook-before-provider-ID-binding: first delivery is safely unmatched; retry
  -- after the trusted refund worker binds the provider ID processes the same event.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    created_at,expires_at,paid_at
  ) values (
    order_race,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',
    500,'paid','refund-rpc-order-race-0001','test_provider','refund-rpc-order-ref-2',
    account_id,now_value,now_value+interval '30 minutes',now_value
  );
  insert into billing.transactions (
    id,order_id,provider_code,provider_account_id,provider_transaction_id,
    amount_minor,currency,status,verified_at,created_at
  ) values (
    tx_race,order_race,'test_provider',account_id,'refund-rpc-tx-race',
    500,'XAF','succeeded',now_value,now_value
  );
  insert into billing.refunds (
    id,transaction_id,provider_account_id,amount_minor,currency,status,reason_code,idempotency_key
  ) values (
    refund_race,tx_race,account_id,500,'XAF','pending','test_race','refund-rpc-idempotency-race-001'
  );

  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-race',repeat('e',64),
    'refund-rpc-provider-refund-late','succeeded'
  );
  if result_value->>'status' <> 'unmatched' then
    raise exception 'TEST FAILURE: unbound refund webhook was not safely unmatched: %', result_value;
  end if;

  select processing_status into event_status
    from billing.provider_events
   where provider_account_id=account_id and provider_event_id='refund-rpc-event-race';
  if event_status <> 'failed' then
    raise exception 'TEST FAILURE: unmatched event was not retained as failed/retryable';
  end if;

  update billing.refunds
     set provider_refund_id='refund-rpc-provider-refund-late'
   where id=refund_race;

  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-race',repeat('e',64),
    'refund-rpc-provider-refund-late','succeeded'
  );
  select status into transaction_status from billing.transactions where id=tx_race;
  select status into order_status from billing.orders where id=order_race;
  if result_value->>'status' <> 'processed'
     or transaction_status <> 'refunded'
     or order_status <> 'refunded' then
    raise exception 'TEST FAILURE: retry after provider ID binding did not reconcile';
  end if;

  -- Provider-declared failure releases the reservation and never refunds the capture.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    created_at,expires_at,paid_at
  ) values (
    order_failure,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',
    1000,'paid','refund-rpc-order-failure-01','test_provider','refund-rpc-order-ref-3',
    account_id,now_value,now_value+interval '30 minutes',now_value
  );
  insert into billing.transactions (
    id,order_id,provider_code,provider_account_id,provider_transaction_id,
    amount_minor,currency,status,verified_at,created_at
  ) values (
    tx_failure,order_failure,'test_provider',account_id,'refund-rpc-tx-failure',
    1000,'XAF','succeeded',now_value,now_value
  );
  insert into billing.refunds (
    id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
    status,reason_code,idempotency_key
  ) values (
    refund_failure,tx_failure,account_id,'refund-rpc-provider-refund-fail',250,'XAF',
    'pending','test_failure','refund-rpc-idempotency-fail-001'
  );

  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-failure',repeat('f',64),
    'refund-rpc-provider-refund-fail','failed'
  );
  select status into refund_status from billing.refunds where id=refund_failure;
  select status into transaction_status from billing.transactions where id=tx_failure;
  select status into order_status from billing.orders where id=order_failure;
  if result_value->>'status' <> 'processed'
     or refund_status <> 'failed'
     or transaction_status <> 'succeeded'
     or order_status <> 'paid' then
    raise exception 'TEST FAILURE: provider failure outcome changed capture/order state';
  end if;

  -- Contradictory success after a terminal provider failure is durably quarantined.
  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-quarantine',repeat('9',64),
    'refund-rpc-provider-refund-fail','succeeded'
  );
  select processing_status, quarantine_code
    into event_status, quarantine_reason
    from billing.provider_events
   where provider_account_id=account_id
     and provider_event_id='refund-rpc-event-quarantine';
  select status into refund_status from billing.refunds where id=refund_failure;
  if result_value->>'status' <> 'quarantined'
     or result_value->>'manual_review' <> 'true'
     or event_status <> 'quarantined'
     or quarantine_reason <> 'refund_already_failed'
     or refund_status <> 'failed'
     or not exists (
       select 1 from billing.provider_events
        where provider_account_id=account_id
          and provider_event_id='refund-rpc-event-quarantine'
          and quarantined_at is not null
          and processed_at is null
     ) then
    raise exception 'TEST FAILURE: contradictory refund success was not durably quarantined: %', result_value;
  end if;

  -- Exact quarantine replay is idempotent and cannot re-run financial mutations.
  result_value := billing.process_verified_refund_provider_event_v1(
    account_id,'refund-rpc-event-quarantine',repeat('9',64),
    'refund-rpc-provider-refund-fail','succeeded'
  );
  if result_value->>'status' <> 'quarantined'
     or result_value->>'replayed' <> 'true' then
    raise exception 'TEST FAILURE: exact quarantined replay was not idempotent: %', result_value;
  end if;

  -- Reusing the quarantined event ID with another digest is rejected, without
  -- changing its durable quarantine record.
  failed := false;
  begin
    perform billing.process_verified_refund_provider_event_v1(
      account_id,'refund-rpc-event-quarantine',repeat('8',64),
      'refund-rpc-provider-refund-fail','succeeded'
    );
  exception when check_violation then
    failed := true;
  end;
  select processing_status, quarantine_code
    into event_status, quarantine_reason
    from billing.provider_events
   where provider_account_id=account_id
     and provider_event_id='refund-rpc-event-quarantine';
  if not failed or event_status <> 'quarantined'
     or quarantine_reason <> 'refund_already_failed' then
    raise exception 'TEST FAILURE: digest collision altered or bypassed quarantine';
  end if;

  -- Invalid digest and inactive/unknown accounts fail before financial mutation.
  failed := false;
  begin
    perform billing.process_verified_refund_provider_event_v1(
      account_id,'refund-rpc-invalid-digest','bad',
      'refund-rpc-provider-refund-fail','failed'
    );
  exception when invalid_parameter_value then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: malformed payload digest was accepted';
  end if;

  failed := false;
  begin
    perform billing.process_verified_refund_provider_event_v1(
      inactive_account_id,'refund-rpc-inactive-event',repeat('1',64),
      'some-refund','failed'
    );
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: inactive provider account was accepted';
  end if;

  failed := false;
  begin
    perform billing.process_verified_refund_provider_event_v1(
      gen_random_uuid(),'refund-rpc-unknown-event',repeat('1',64),
      'some-refund','failed'
    );
  exception when foreign_key_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: unknown provider account was accepted';
  end if;

  -- An account cannot process a refund ID bound to another account.
  result_value := billing.process_verified_refund_provider_event_v1(
    other_account_id,'refund-rpc-other-account-event',repeat('2',64),
    'refund-rpc-provider-refund-fail','failed'
  );
  if result_value->>'status' <> 'unmatched' then
    raise exception 'TEST FAILURE: cross-account refund ID unexpectedly resolved';
  end if;

  -- Reservation trigger remains the final over-refund guard.
  failed := false;
  begin
    insert into billing.refunds (
      transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
      status,reason_code,idempotency_key
    ) values (
      tx_failure,account_id,'refund-rpc-overrefund',1001,'XAF','pending',
      'test_overrefund','refund-rpc-idempotency-over-001'
    );
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: over-refund reservation was accepted';
  end if;

  -- Atomic rollback: force the final order transition to fail after the refund
  -- and transaction updates; the entire RPC call must leave no partial writes.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    created_at,expires_at,paid_at
  ) values (
    order_rollback,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',
    400,'paid','refund-rpc-order-rollback-01','test_provider','refund-rpc-order-ref-rollback',
    account_id,now_value,now_value+interval '30 minutes',now_value
  );
  insert into billing.transactions (
    id,order_id,provider_code,provider_account_id,provider_transaction_id,
    amount_minor,currency,status,verified_at,created_at
  ) values (
    tx_rollback,order_rollback,'test_provider',account_id,'refund-rpc-tx-rollback',
    400,'XAF','succeeded',now_value,now_value
  );
  insert into billing.refunds (
    id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
    status,reason_code,idempotency_key
  ) values (
    refund_rollback,tx_rollback,account_id,'refund-rpc-provider-refund-rollback',400,'XAF',
    'pending','test_rollback','refund-rpc-idempotency-rollback-01'
  );

  perform set_config('billing.test_fail_order_id', order_rollback::text, true);
  failed := false;
  begin
    perform billing.process_verified_refund_provider_event_v1(
      account_id,'refund-rpc-event-rollback',repeat('3',64),
      'refund-rpc-provider-refund-rollback','succeeded'
    );
  exception when others then
    get stacked diagnostics error_message = message_text;
    failed := true;
  end;
  if not failed
     or error_message not like '%injected test-only order finalization failure%' then
    raise exception 'TEST FAILURE: unexpected rollback error: %', error_message;
  end if;

  select status into refund_status from billing.refunds where id=refund_rollback;
  select status into transaction_status from billing.transactions where id=tx_rollback;
  select status into order_status from billing.orders where id=order_rollback;
  if refund_status <> 'pending'
     or transaction_status <> 'succeeded'
     or order_status <> 'paid'
     or exists (
       select 1 from billing.provider_events
        where provider_account_id=account_id
          and provider_event_id='refund-rpc-event-rollback'
     ) then
    raise exception 'TEST FAILURE: partial refund/event writes survived injected rollback';
  end if;

  raise notice 'PASS RPE-01: RPC execution is restricted to service_role';
  raise notice 'PASS RPE-02/03: inactive/unknown and cross-account identities fail closed';
  raise notice 'PASS RPE-04/05/06: digest validation, exact replay and digest collision';
  raise notice 'PASS RPE-07/08: account-scoped refund correlation and webhook-before-ID retry';
  raise notice 'PASS RPE-09: RPC accepts no client-supplied financial or ownership fields';
  raise notice 'PASS RPE-10/11/12/13: partial/final refunds, over-refund guard and late outcome protection';
  raise notice 'PASS RPE-14: injected order-finalization failure rolls back event, refund and transaction updates';
end;
$test$;

drop trigger test_force_refund_order_failure_v1 on billing.orders;
drop function billing.test_force_refund_order_failure_v1();

set constraints all immediate;
rollback;
