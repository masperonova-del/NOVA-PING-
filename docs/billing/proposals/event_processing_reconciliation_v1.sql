-- PROPOSAL REGRESSION TESTS — run after checkout, proof-ledger and
-- event-processing proposal migrations on disposable PostgreSQL 17 only.
begin;

do $test$
declare
  event_one uuid;
  event_two uuid;
  job_one uuid;
  job_two uuid;
  lease_one uuid;
  lease_two uuid;
  lease_three uuid;
  attempt_one integer;
  task_one uuid;
  task_two uuid;
  task_lease uuid;
  anomaly_one uuid;
  anomaly_duplicate uuid;
  result_state text;
begin
  -- Event without proof must wait and cannot be claimed.
  insert into billing.provider_events (
    provider_code, provider_event_id, order_id,
    provider_account_key, provider_environment,
    payload_digest, processing_status
  ) values (
    'queue_test_provider', 'queue-event-001', null,
    'queue_merchant_sandbox', 'sandbox',
    repeat('1',64), 'received'
  ) returning id into event_one;

  select id into strict job_one
    from billing.event_processing_jobs
   where provider_event_row_id = event_one;

  if (select state from billing.event_processing_jobs where id = job_one)
       <> 'waiting_for_auth' then
    raise exception 'TEST FAILURE: unauthenticated event was not held';
  end if;

  if exists (
    select 1 from billing.claim_event_processing_jobs_v1(10,60,'queue-test-1')
  ) then
    raise exception 'TEST FAILURE: event without verifier receipt was claimable';
  end if;

  insert into billing.provider_event_verifications (
    provider_event_row_id, provider_code, provider_account_key,
    provider_environment, verifier_name, verifier_version,
    authentication_scheme, raw_body_sha256, verified_at
  ) values (
    event_one, 'queue_test_provider', 'queue_merchant_sandbox',
    'sandbox', 'fixture_verifier', '1.0.0',
    'fixture-only-auth-proof', repeat('1',64), pg_catalog.now()
  );

  if (select state from billing.event_processing_jobs where id = job_one)
       <> 'queued' then
    raise exception 'TEST FAILURE: authenticated event was not queued';
  end if;

  -- Scoped duplicate ID with conflicting digest creates a redacted anomaly.
  anomaly_one := billing.record_provider_event_digest_conflict_v1(
    'queue_test_provider','queue_merchant_sandbox','sandbox',
    'queue-event-001',repeat('2',64)
  );
  anomaly_duplicate := billing.record_provider_event_digest_conflict_v1(
    'queue_test_provider','queue_merchant_sandbox','sandbox',
    'queue-event-001',repeat('2',64)
  );
  if anomaly_one is null or anomaly_duplicate is distinct from anomaly_one then
    raise exception 'TEST FAILURE: conflicting duplicate anomaly is not idempotent';
  end if;

  -- First claim receives a lease and attempt number 1.
  select c.lease_token, c.attempt_number
    into lease_one, attempt_one
    from billing.claim_event_processing_jobs_v1(1,60,'queue-test-1') c
   where c.job_id = job_one;

  if lease_one is null or attempt_one <> 1 then
    raise exception 'TEST FAILURE: event claim did not create attempt 1';
  end if;

  result_state := billing.finish_event_processing_job_v1(
    job_one, lease_one, 'retryable_failure', 'provider_lookup_timeout'
  );
  if result_state <> 'retry_wait' then
    raise exception 'TEST FAILURE: retryable failure did not enter retry_wait';
  end if;

  -- Force due time only inside this disposable test to avoid waiting for backoff.
  update billing.event_processing_jobs
     set available_at = pg_catalog.now() - interval '1 second'
   where id = job_one;

  select c.lease_token, c.attempt_number
    into lease_two, attempt_one
    from billing.claim_event_processing_jobs_v1(1,60,'queue-test-2') c
   where c.job_id = job_one;

  if lease_two is null or attempt_one <> 2 then
    raise exception 'TEST FAILURE: retry did not create attempt 2';
  end if;

  result_state := billing.finish_event_processing_job_v1(
    job_one, lease_two, 'completed', null
  );
  if result_state <> 'completed' then
    raise exception 'TEST FAILURE: successful processing did not complete';
  end if;

  -- A completed job cannot be claimed or completed a second time.
  if exists (
    select 1 from billing.claim_event_processing_jobs_v1(10,60,'queue-test-3')
  ) then
    raise exception 'TEST FAILURE: completed event job was claimed again';
  end if;

  begin
    perform billing.finish_event_processing_job_v1(
      job_one, lease_two, 'completed', null
    );
    raise exception 'TEST FAILURE: duplicate completion was accepted';
  exception when serialization_failure then
    null;
  end;

  -- Expired lease is reclaimable, but the old token is fenced out.
  insert into billing.provider_events (
    provider_code, provider_event_id, order_id,
    provider_account_key, provider_environment,
    payload_digest, processing_status
  ) values (
    'queue_test_provider', 'queue-event-002', null,
    'queue_merchant_sandbox', 'sandbox',
    repeat('3',64), 'received'
  ) returning id into event_two;

  insert into billing.provider_event_verifications (
    provider_event_row_id, provider_code, provider_account_key,
    provider_environment, verifier_name, verifier_version,
    authentication_scheme, raw_body_sha256, verified_at
  ) values (
    event_two, 'queue_test_provider', 'queue_merchant_sandbox',
    'sandbox', 'fixture_verifier', '1.0.0',
    'fixture-only-auth-proof', repeat('3',64), pg_catalog.now()
  );

  select id into strict job_two
    from billing.event_processing_jobs
   where provider_event_row_id = event_two;

  select c.lease_token into lease_three
    from billing.claim_event_processing_jobs_v1(1,60,'queue-test-4') c
   where c.job_id = job_two;

  update billing.event_processing_jobs
     set lease_expires_at = pg_catalog.now() - interval '1 second'
   where id = job_two;

  select c.lease_token into lease_one
    from billing.claim_event_processing_jobs_v1(1,60,'queue-test-5') c
   where c.job_id = job_two;

  if lease_one is null or lease_one = lease_three then
    raise exception 'TEST FAILURE: expired lease was not replaced';
  end if;

  begin
    perform billing.finish_event_processing_job_v1(
      job_two, lease_three, 'completed', null
    );
    raise exception 'TEST FAILURE: stale lease token was accepted';
  exception when serialization_failure then
    null;
  end;

  perform billing.finish_event_processing_job_v1(
    job_two, lease_one, 'permanent_failure', 'unmatched_event'
  );

  -- Reconciliation task deduplication and lease completion.
  task_one := billing.enqueue_reconciliation_task_v1(
    'provider_status_lookup',
    'queue-test-lookup-event-0001',
    event_two, null, null,
    '{"reason":"ambiguous_status","fixture":true}'::jsonb
  );
  task_two := billing.enqueue_reconciliation_task_v1(
    'provider_status_lookup',
    'queue-test-lookup-event-0001',
    event_two, null, null,
    '{"reason":"ambiguous_status","fixture":true}'::jsonb
  );

  if task_one is distinct from task_two then
    raise exception 'TEST FAILURE: reconciliation deduplication created two tasks';
  end if;

  select c.lease_token into task_lease
    from billing.claim_reconciliation_tasks_v1(10,60,'reconcile-test-1') c
   where c.task_id = task_one;

  if task_lease is null then
    raise exception 'TEST FAILURE: reconciliation task was not claimable';
  end if;

  result_state := billing.finish_reconciliation_task_v1(
    task_one, task_lease, 'completed', null
  );
  if result_state <> 'completed' then
    raise exception 'TEST FAILURE: reconciliation task did not complete';
  end if;

  raise notice 'PASS: unauthenticated events wait for a verifier receipt';
  raise notice 'PASS: authenticated events enter the durable processing queue';
  raise notice 'PASS: conflicting duplicate digest is recorded idempotently without raw body';
  raise notice 'PASS: retry creates a new attempt and preserves attempt history';
  raise notice 'PASS: completed jobs cannot be processed twice';
  raise notice 'PASS: expired lease is reclaimed and stale token is fenced out';
  raise notice 'PASS: reconciliation tasks are deduplicated and lease-protected';
end;
$test$;

rollback;
