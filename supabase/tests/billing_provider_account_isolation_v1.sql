-- Provider-account isolation v1 regression tests.
-- Disposable PostgreSQL/Supabase-compatible database only; all valid fixtures roll back.
begin;

do $test$
declare
  user_id uuid := gen_random_uuid();
  plan_row record;
  account_test_a uuid := gen_random_uuid();
  account_test_b uuid := gen_random_uuid();
  account_live uuid := gen_random_uuid();
  order_a uuid := gen_random_uuid();
  order_b uuid := gen_random_uuid();
  order_live uuid := gen_random_uuid();
  tx_a uuid := gen_random_uuid();
  tx_b uuid := gen_random_uuid();
  tx_live uuid := gen_random_uuid();
  event_a uuid := gen_random_uuid();
  event_b uuid := gen_random_uuid();
  refund_a uuid := gen_random_uuid();
  refund_b uuid := gen_random_uuid();
  now_value timestamptz := clock_timestamp();
  failed boolean;
begin
  insert into auth.users (
    id, aud, role, email, encrypted_password, email_confirmed_at, created_at, updated_at
  ) values (
    user_id, 'authenticated', 'authenticated', user_id::text || '@provider-account.test',
    '', now_value, now_value, now_value
  );

  select id, code, duration_days into strict plan_row
    from billing.plans where code = 'weekly';

  insert into billing.provider_accounts (id, provider_code, environment, account_key, active)
  values
    (account_test_a, 'test_provider', 'test', 'merchant-test-a', true),
    (account_test_b, 'test_provider', 'test', 'merchant-test-b', true),
    (account_live, 'test_provider', 'live', 'merchant-live-a', true);

  -- Same provider reference is legal across distinct merchant accounts/environments.
  insert into billing.orders (
    id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
    amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
    created_at,expires_at
  ) values
    (order_a,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',1000,'pending',
     'provider-account-order-a-0001','test_provider','same-provider-order-ref',account_test_a,
     now_value,now_value+interval '30 minutes'),
    (order_b,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',1000,'pending',
     'provider-account-order-b-0001','test_provider','same-provider-order-ref',account_test_b,
     now_value,now_value+interval '30 minutes'),
    (order_live,user_id,plan_row.id,plan_row.code,plan_row.duration_days,'GA','XAF',1000,'pending',
     'provider-account-order-live01','test_provider','same-provider-order-ref',account_live,
     now_value,now_value+interval '30 minutes');

  -- Provider transaction IDs can repeat only across distinct account scopes.
  insert into billing.transactions (
    id,order_id,provider_code,provider_account_id,provider_transaction_id,
    amount_minor,currency,status,created_at
  ) values
    (tx_a,order_a,'test_provider',account_test_a,'same-provider-tx',1000,'XAF','pending',now_value),
    (tx_b,order_b,'test_provider',account_test_b,'same-provider-tx',1000,'XAF','pending',now_value),
    (tx_live,order_live,'test_provider',account_live,'same-provider-tx',1000,'XAF','pending',now_value);

  update billing.transactions
     set status='succeeded', verified_at=now_value
   where id in (tx_a,tx_b,tx_live);
  update billing.orders set status='paid', paid_at=now_value
   where id in (order_a,order_b,order_live);

  -- Event IDs are deduplicated per merchant account, not globally per provider.
  insert into billing.provider_events (
    id,provider_code,provider_account_id,provider_event_id,order_id,payload_digest
  ) values
    (event_a,'test_provider',account_test_a,'same-provider-event',order_a,repeat('a',64)),
    (event_b,'test_provider',account_test_b,'same-provider-event',order_b,repeat('b',64));

  -- Refund IDs use the same account-scoped identity and must match the transaction account.
  insert into billing.refunds (
    id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
    status,reason_code,idempotency_key,created_at
  ) values
    (refund_a,tx_a,account_test_a,'same-provider-refund',100,'XAF','requested','customer_request','provider-account-refund-a-01',now_value),
    (refund_b,tx_b,account_test_b,'same-provider-refund',100,'XAF','requested','customer_request','provider-account-refund-b-01',now_value);

  -- Legacy unbound identities remain compatible and keep their historical
  -- provider-global uniqueness. The future webhook RPC must reject these rows.
  insert into billing.provider_events (
    provider_code,provider_event_id,payload_digest
  ) values ('test_provider','legacy-unbound-event',repeat('c',64));

  failed := false;
  begin
    insert into billing.provider_events (
      provider_code,provider_event_id,payload_digest
    ) values ('test_provider','legacy-unbound-event',repeat('d',64));
  exception when unique_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: duplicate legacy event identity was accepted';
  end if;

  -- Parent account mismatch is rejected for transactions, events, and refunds.
  failed := false;
  begin
    insert into billing.transactions (
      order_id,provider_code,provider_account_id,provider_transaction_id,
      amount_minor,currency,status
    ) values (order_a,'test_provider',account_test_b,'wrong-account-tx',1000,'XAF','pending');
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: transaction account mismatch was accepted';
  end if;

  failed := false;
  begin
    insert into billing.provider_events (
      provider_code,provider_account_id,provider_event_id,order_id,payload_digest
    ) values ('test_provider',account_test_b,'wrong-account-event',order_a,repeat('d',64));
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: event account mismatch was accepted';
  end if;

  failed := false;
  begin
    insert into billing.refunds (
      transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,status,reason_code
    ) values (tx_a,account_test_b,'wrong-account-refund',100,'XAF','requested','customer_request');
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: refund account mismatch was accepted';
  end if;

  -- A binding cannot be changed after it has been assigned.
  failed := false;
  begin
    update billing.orders set provider_account_id=account_test_b where id=order_a;
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: immutable order account binding was changed';
  end if;

  -- Same event ID within the same account must still be rejected.
  failed := false;
  begin
    insert into billing.provider_events (
      provider_code,provider_account_id,provider_event_id,payload_digest
    ) values ('test_provider',account_test_a,'same-provider-event',repeat('e',64));
  exception when unique_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: duplicate event ID in one account was accepted';
  end if;

  -- Registry uniqueness separates test/live and distinct merchant accounts.
  if (select count(*) from billing.provider_accounts
       where provider_code='test_provider') <> 3 then
    raise exception 'TEST FAILURE: provider account registry fixture count mismatch';
  end if;

  raise notice 'PASS: provider references, transaction IDs, event IDs and refund IDs are account-scoped';
  raise notice 'PASS: test/live and merchant account identities remain isolated';
  raise notice 'PASS: legacy unbound identities retain global uniqueness; account-bound identities are scoped';
  raise notice 'PASS: cross-table account mismatches and binding rewrites are rejected';
end;
$test$;

rollback;  -- Parent account mismatch is rejected for transactions, events, and refunds.
  failed := false;
  begin
    insert into billing.transactions (
      order_id,provider_code,provider_account_id,provider_transaction_id,
      amount_minor,currency,status
    ) values (order_a,'test_provider',account_test_b,'wrong-account-tx',1000,'XAF','pending');
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: transaction account mismatch was accepted';
  end if;

  failed := false;
  begin
    insert into billing.provider_events (
      provider_code,provider_account_id,provider_event_id,order_id,payload_digest
    ) values ('test_provider',account_test_b,'wrong-account-event',order_a,repeat('d',64));
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: event account mismatch was accepted';
  end if;

  failed := false;
  begin
    insert into billing.refunds (
      transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,status,reason_code
    ) values (tx_a,account_test_b,'wrong-account-refund',100,'XAF','requested','customer_request');
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: refund account mismatch was accepted';
  end if;

  -- A binding cannot be changed after it has been assigned.
  failed := false;
  begin
    update billing.orders set provider_account_id=account_test_b where id=order_a;
  exception when check_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: immutable order account binding was changed';
  end if;

  -- Same event ID within the same account must still be rejected.
  failed := false;
  begin
    insert into billing.provider_events (
      provider_code,provider_account_id,provider_event_id,payload_digest
    ) values ('test_provider',account_test_a,'same-provider-event',repeat('e',64));
  exception when unique_violation then
    failed := true;
  end;
  if not failed then
    raise exception 'TEST FAILURE: duplicate event ID in one account was accepted';
  end if;

  -- Registry uniqueness separates test/live and distinct merchant accounts.
  if (select count(*) from billing.provider_accounts
       where provider_code='test_provider') <> 3 then
    raise exception 'TEST FAILURE: provider account registry fixture count mismatch';
  end if;

  raise notice 'PASS: provider references, transaction IDs, event IDs and refund IDs are account-scoped';
  raise notice 'PASS: test/live and merchant account identities remain isolated';
  raise notice 'PASS: legacy unbound identities retain global uniqueness; account-bound identities are scoped';
  raise notice 'PASS: cross-table account mismatches and binding rewrites are rejected';
end;
$test$;

rollback;
