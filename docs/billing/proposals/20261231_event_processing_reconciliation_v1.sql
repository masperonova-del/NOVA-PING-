-- PROPOSAL ONLY — NOVA PAY event processing and reconciliation engine v1.
-- Apply only after checkout-session and payment-proof proposal SQL.
-- Disposable PostgreSQL 17 validation only. Never apply to live Supabase.
-- Provider-specific authentication remains outside this SQL in trusted server code.

begin;

-- 1) Durable queue for authenticated provider events.
create table billing.event_processing_jobs (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  provider_event_row_id uuid not null unique
    references billing.provider_events(id) on delete restrict,
  state text not null default 'waiting_for_auth'
    check (state in (
      'waiting_for_auth','queued','leased','retry_wait',
      'completed','ignored','dead_letter'
    )),
  available_at timestamptz not null default pg_catalog.now(),
  lease_token uuid,
  lease_expires_at timestamptz,
  attempt_count integer not null default 0 check (attempt_count >= 0),
  max_attempts integer not null default 8 check (max_attempts between 1 and 32),
  last_error_code text
    check (last_error_code is null or last_error_code ~ '^[a-z][a-z0-9_]{1,63}$'),
  created_at timestamptz not null default pg_catalog.now(),
  updated_at timestamptz not null default pg_catalog.now(),
  completed_at timestamptz,
  check (
    (state = 'leased' and lease_token is not null and lease_expires_at is not null)
    or
    (state <> 'leased' and lease_token is null and lease_expires_at is null)
  ),
  check (completed_at is null or state = 'completed')
);

create index event_processing_jobs_claim_v1
  on billing.event_processing_jobs (available_at, created_at)
  where state in ('queued','retry_wait','leased');

create table billing.event_processing_attempts (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  job_id uuid not null references billing.event_processing_jobs(id) on delete restrict,
  attempt_number integer not null check (attempt_number > 0),
  lease_token uuid not null unique,
  claimed_at timestamptz not null,
  worker_version text not null
    check (char_length(worker_version) between 1 and 64),
  unique (job_id, attempt_number)
);

create table billing.event_processing_attempt_results (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  attempt_id uuid not null unique
    references billing.event_processing_attempts(id) on delete restrict,
  outcome text not null
    check (outcome in ('completed','ignored','retry_scheduled','dead_letter','lease_expired')),
  error_code text
    check (error_code is null or error_code ~ '^[a-z][a-z0-9_]{1,63}$'),
  finished_at timestamptz not null default pg_catalog.now()
);

-- 2) Conflicting duplicate deliveries are recorded without retaining raw payloads.
create table billing.provider_event_anomalies (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  original_event_row_id uuid not null
    references billing.provider_events(id) on delete restrict,
  provider_code text not null,
  provider_account_key text not null,
  provider_environment text not null
    check (provider_environment in ('sandbox','production')),
  provider_event_id text not null,
  original_payload_digest text not null
    check (original_payload_digest ~ '^[0-9a-f]{64}$'),
  conflicting_payload_digest text not null
    check (conflicting_payload_digest ~ '^[0-9a-f]{64}$'),
  anomaly_code text not null default 'duplicate_event_digest_conflict'
    check (anomaly_code = 'duplicate_event_digest_conflict'),
  observed_at timestamptz not null default pg_catalog.now(),
  unique (original_event_row_id, conflicting_payload_digest),
  check (original_payload_digest <> conflicting_payload_digest)
);

-- Only an authenticated ingress service may call this after it finds an existing
-- scoped event identity. It records digests and identifiers, never raw body data.
create or replace function billing.record_provider_event_digest_conflict_v1(
  p_provider_code text,
  p_provider_account_key text,
  p_provider_environment text,
  p_provider_event_id text,
  p_incoming_payload_digest text
)
returns uuid
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
declare
  anomaly_id uuid;
begin
  if p_incoming_payload_digest !~ '^[0-9a-f]{64}$' then
    raise exception 'invalid incoming payload digest' using errcode = '22023';
  end if;

  insert into billing.provider_event_anomalies (
    original_event_row_id, provider_code, provider_account_key,
    provider_environment, provider_event_id,
    original_payload_digest, conflicting_payload_digest
  )
  select e.id, e.provider_code, e.provider_account_key,
         e.provider_environment, e.provider_event_id,
         e.payload_digest, p_incoming_payload_digest
    from billing.provider_events e
   where e.provider_code = p_provider_code
     and e.provider_account_key = p_provider_account_key
     and e.provider_environment = p_provider_environment
     and e.provider_event_id = p_provider_event_id
     and e.payload_digest <> p_incoming_payload_digest
  on conflict (original_event_row_id, conflicting_payload_digest)
  do update set observed_at = billing.provider_event_anomalies.observed_at
  returning id into anomaly_id;

  return anomaly_id;
end;
$function$;

-- 3) Every persisted event gets a durable waiting job. It becomes claimable only
-- after a verifier receipt is committed for the exact event digest.
create or replace function billing.create_event_processing_job_v1()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
begin
  insert into billing.event_processing_jobs (
    provider_event_row_id, state, available_at
  ) values (new.id, 'waiting_for_auth', pg_catalog.now())
  on conflict (provider_event_row_id) do nothing;
  return new;
end;
$function$;

create trigger provider_events_create_processing_job_v1
after insert on billing.provider_events
for each row execute function billing.create_event_processing_job_v1();

create or replace function billing.release_event_job_after_verification_v1()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
begin
  update billing.event_processing_jobs
     set state = 'queued',
         available_at = pg_catalog.now(),
         updated_at = pg_catalog.now()
   where provider_event_row_id = new.provider_event_row_id
     and state = 'waiting_for_auth';
  return new;
end;
$function$;

create trigger provider_event_verification_release_job_v1
after insert on billing.provider_event_verifications
for each row execute function billing.release_event_job_after_verification_v1();

insert into billing.event_processing_jobs (provider_event_row_id, state)
select e.id,
       case when v.id is null then 'waiting_for_auth' else 'queued' end
  from billing.provider_events e
  left join billing.provider_event_verifications v
    on v.provider_event_row_id = e.id
on conflict (provider_event_row_id) do nothing;

-- 4) Claim with SKIP LOCKED. Expired leases are reclaimable; every claim gets
-- a fresh unguessable token and a unique attempt number.
create or replace function billing.claim_event_processing_jobs_v1(
  p_limit integer,
  p_lease_seconds integer,
  p_worker_version text
)
returns table (
  job_id uuid,
  provider_event_row_id uuid,
  lease_token uuid,
  attempt_number integer,
  lease_expires_at timestamptz
)
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
begin
  if p_limit not between 1 and 50
     or p_lease_seconds not between 10 and 900
     or p_worker_version is null
     or char_length(p_worker_version) not between 1 and 64 then
    raise exception 'invalid worker claim parameters' using errcode = '22023';
  end if;

  return query
  with candidates as (
    select j.id
      from billing.event_processing_jobs j
      join billing.provider_event_verifications v
        on v.provider_event_row_id = j.provider_event_row_id
     where (
       (j.state in ('queued','retry_wait') and j.available_at <= pg_catalog.now())
       or
       (j.state = 'leased' and j.lease_expires_at <= pg_catalog.now())
     )
     order by j.available_at, j.created_at
     limit p_limit
     for update of j skip locked
  ), claimed as (
    update billing.event_processing_jobs j
       set state = 'leased',
           lease_token = pg_catalog.gen_random_uuid(),
           lease_expires_at = pg_catalog.now() + pg_catalog.make_interval(secs => p_lease_seconds),
           attempt_count = j.attempt_count + 1,
           updated_at = pg_catalog.now(),
           last_error_code = case when j.state = 'leased' then 'lease_expired' else j.last_error_code end
      from candidates c
     where j.id = c.id
    returning j.id, j.provider_event_row_id, j.lease_token,
              j.attempt_count, j.lease_expires_at
  ), logged as (
    insert into billing.event_processing_attempts (
      job_id, attempt_number, lease_token, claimed_at, worker_version
    )
    select c.id, c.attempt_count, c.lease_token, pg_catalog.now(), p_worker_version
      from claimed c
    returning event_processing_attempts.job_id as attempt_job_id,
              event_processing_attempts.attempt_number as attempt_number,
              event_processing_attempts.lease_token as attempt_lease_token
  )
  select c.id, c.provider_event_row_id, c.lease_token,
         c.attempt_count, c.lease_expires_at
    from claimed c
    join logged l on l.attempt_job_id = c.id and l.attempt_lease_token = c.lease_token;
end;
$function$;

create or replace function billing.finish_event_processing_job_v1(
  p_job_id uuid,
  p_lease_token uuid,
  p_outcome text,
  p_error_code text default null
)
returns text
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
declare
  job_row record;
  attempt_row record;
  next_state text;
begin
  if p_outcome not in ('completed','ignored','retryable_failure','permanent_failure')
     or (p_error_code is not null and p_error_code !~ '^[a-z][a-z0-9_]{1,63}$') then
    raise exception 'invalid processing outcome' using errcode = '22023';
  end if;

  select j.id, j.state, j.lease_token, j.attempt_count, j.max_attempts
    into job_row
    from billing.event_processing_jobs j
   where j.id = p_job_id
   for update;

  if not found or job_row.state <> 'leased'
     or job_row.lease_token is distinct from p_lease_token then
    raise exception 'stale or invalid processing lease' using errcode = '40001';
  end if;

  select a.id into strict attempt_row
    from billing.event_processing_attempts a
   where a.job_id = p_job_id and a.lease_token = p_lease_token;

  if p_outcome = 'completed' then
    next_state := 'completed';
  elsif p_outcome = 'ignored' then
    next_state := 'ignored';
  elsif p_outcome = 'permanent_failure' or job_row.attempt_count >= job_row.max_attempts then
    next_state := 'dead_letter';
  else
    next_state := 'retry_wait';
  end if;

  insert into billing.event_processing_attempt_results (
    attempt_id, outcome, error_code
  ) values (
    attempt_row.id,
    case next_state
      when 'completed' then 'completed'
      when 'ignored' then 'ignored'
      when 'dead_letter' then 'dead_letter'
      else 'retry_scheduled'
    end,
    p_error_code
  );

  update billing.event_processing_jobs
     set state = next_state,
         available_at = case
           when next_state = 'retry_wait'
             then pg_catalog.now() + pg_catalog.make_interval(secs => least(3600, 15 * (2 ^ least(attempt_count, 7))::integer))
           else available_at
         end,
         lease_token = null,
         lease_expires_at = null,
         last_error_code = p_error_code,
         completed_at = case when next_state in ('completed','ignored') then pg_catalog.now() else null end,
         updated_at = pg_catalog.now()
   where id = p_job_id;

  return next_state;
end;
$function$;

-- 5) Durable reconciliation work. Workers enqueue tasks with a deterministic
-- deduplication key; the same logical lookup/finalization cannot fan out.
create table billing.reconciliation_tasks (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  task_type text not null
    check (task_type in ('provider_status_lookup','manual_review','finalize_verified_capture')),
  deduplication_key text not null unique
    check (char_length(deduplication_key) between 16 and 192),
  provider_event_row_id uuid
    references billing.provider_events(id) on delete restrict,
  order_id uuid references billing.orders(id) on delete restrict,
  transaction_id uuid references billing.transactions(id) on delete restrict,
  state text not null default 'queued'
    check (state in ('queued','leased','retry_wait','completed','dead_letter')),
  safe_context jsonb not null default '{}'::jsonb
    check (jsonb_typeof(safe_context) = 'object'),
  available_at timestamptz not null default pg_catalog.now(),
  lease_token uuid,
  lease_expires_at timestamptz,
  attempt_count integer not null default 0 check (attempt_count >= 0),
  max_attempts integer not null default 8 check (max_attempts between 1 and 32),
  last_error_code text
    check (last_error_code is null or last_error_code ~ '^[a-z][a-z0-9_]{1,63}$'),
  created_at timestamptz not null default pg_catalog.now(),
  updated_at timestamptz not null default pg_catalog.now(),
  completed_at timestamptz,
  check (provider_event_row_id is not null or order_id is not null or transaction_id is not null),
  check (
    (state = 'leased' and lease_token is not null and lease_expires_at is not null)
    or
    (state <> 'leased' and lease_token is null and lease_expires_at is null)
  )
);

create index reconciliation_tasks_claim_v1
  on billing.reconciliation_tasks (available_at, created_at)
  where state in ('queued','retry_wait','leased');

create table billing.reconciliation_task_attempts (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  task_id uuid not null references billing.reconciliation_tasks(id) on delete restrict,
  attempt_number integer not null check (attempt_number > 0),
  lease_token uuid not null unique,
  claimed_at timestamptz not null,
  worker_version text not null
    check (char_length(worker_version) between 1 and 64),
  unique (task_id, attempt_number)
);

create table billing.reconciliation_task_attempt_results (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  attempt_id uuid not null unique
    references billing.reconciliation_task_attempts(id) on delete restrict,
  outcome text not null
    check (outcome in ('completed','retry_scheduled','dead_letter','lease_expired')),
  error_code text
    check (error_code is null or error_code ~ '^[a-z][a-z0-9_]{1,63}$'),
  finished_at timestamptz not null default pg_catalog.now()
);

create or replace function billing.enqueue_reconciliation_task_v1(
  p_task_type text,
  p_deduplication_key text,
  p_provider_event_row_id uuid default null,
  p_order_id uuid default null,
  p_transaction_id uuid default null,
  p_safe_context jsonb default '{}'::jsonb
)
returns uuid
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
declare
  task_id_value uuid;
begin
  if p_task_type not in ('provider_status_lookup','manual_review','finalize_verified_capture')
     or p_deduplication_key is null
     or char_length(p_deduplication_key) not between 16 and 192
     or p_safe_context is null
     or pg_catalog.jsonb_typeof(p_safe_context) <> 'object' then
    raise exception 'invalid reconciliation task request' using errcode = '22023';
  end if;

  insert into billing.reconciliation_tasks (
    task_type, deduplication_key, provider_event_row_id,
    order_id, transaction_id, safe_context
  ) values (
    p_task_type, p_deduplication_key, p_provider_event_row_id,
    p_order_id, p_transaction_id, p_safe_context
  )
  on conflict (deduplication_key) do update
    set deduplication_key = excluded.deduplication_key
  returning id into task_id_value;

  return task_id_value;
end;
$function$;

create or replace function billing.claim_reconciliation_tasks_v1(
  p_limit integer,
  p_lease_seconds integer,
  p_worker_version text
)
returns table (
  task_id uuid,
  task_type text,
  lease_token uuid,
  attempt_number integer,
  order_id uuid,
  transaction_id uuid,
  provider_event_row_id uuid,
  safe_context jsonb
)
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
begin
  if p_limit not between 1 and 50
     or p_lease_seconds not between 10 and 900
     or p_worker_version is null
     or char_length(p_worker_version) not between 1 and 64 then
    raise exception 'invalid reconciliation claim parameters' using errcode = '22023';
  end if;

  return query
  with candidates as (
    select t.id
      from billing.reconciliation_tasks t
     where (
       (t.state in ('queued','retry_wait') and t.available_at <= pg_catalog.now())
       or (t.state = 'leased' and t.lease_expires_at <= pg_catalog.now())
     )
     order by t.available_at, t.created_at
     limit p_limit
     for update of t skip locked
  ), claimed as (
    update billing.reconciliation_tasks t
       set state = 'leased',
           lease_token = pg_catalog.gen_random_uuid(),
           lease_expires_at = pg_catalog.now() + pg_catalog.make_interval(secs => p_lease_seconds),
           attempt_count = t.attempt_count + 1,
           updated_at = pg_catalog.now(),
           last_error_code = case when t.state = 'leased' then 'lease_expired' else t.last_error_code end
      from candidates c
     where t.id = c.id
    returning t.id, t.task_type, t.lease_token, t.attempt_count,
              t.order_id, t.transaction_id, t.provider_event_row_id, t.safe_context
  ), logged as (
    insert into billing.reconciliation_task_attempts (
      task_id, attempt_number, lease_token, claimed_at, worker_version
    )
    select c.id, c.attempt_count, c.lease_token, pg_catalog.now(), p_worker_version
      from claimed c
    returning reconciliation_task_attempts.task_id as logged_task_id,
              reconciliation_task_attempts.lease_token as logged_lease_token
  )
  select c.id, c.task_type, c.lease_token, c.attempt_count,
         c.order_id, c.transaction_id, c.provider_event_row_id, c.safe_context
    from claimed c
    join logged l on l.logged_task_id = c.id and l.logged_lease_token = c.lease_token;
end;
$function$;

create or replace function billing.finish_reconciliation_task_v1(
  p_task_id uuid,
  p_lease_token uuid,
  p_outcome text,
  p_error_code text default null
)
returns text
language plpgsql
security definer
set search_path = pg_catalog, billing
as $function$
declare
  task_row record;
  attempt_row record;
  next_state text;
begin
  if p_outcome not in ('completed','retryable_failure','permanent_failure')
     or (p_error_code is not null and p_error_code !~ '^[a-z][a-z0-9_]{1,63}$') then
    raise exception 'invalid reconciliation outcome' using errcode = '22023';
  end if;

  select t.id, t.state, t.lease_token, t.attempt_count, t.max_attempts
    into task_row
    from billing.reconciliation_tasks t
   where t.id = p_task_id
   for update;

  if not found or task_row.state <> 'leased'
     or task_row.lease_token is distinct from p_lease_token then
    raise exception 'stale or invalid reconciliation lease' using errcode = '40001';
  end if;

  select a.id into strict attempt_row
    from billing.reconciliation_task_attempts a
   where a.task_id = p_task_id and a.lease_token = p_lease_token;

  if p_outcome = 'completed' then
    next_state := 'completed';
  elsif p_outcome = 'permanent_failure' or task_row.attempt_count >= task_row.max_attempts then
    next_state := 'dead_letter';
  else
    next_state := 'retry_wait';
  end if;

  insert into billing.reconciliation_task_attempt_results (
    attempt_id, outcome, error_code
  ) values (
    attempt_row.id,
    case next_state when 'completed' then 'completed'
      when 'dead_letter' then 'dead_letter' else 'retry_scheduled' end,
    p_error_code
  );

  update billing.reconciliation_tasks
     set state = next_state,
         available_at = case
           when next_state = 'retry_wait'
             then pg_catalog.now() + pg_catalog.make_interval(secs => least(3600, 15 * (2 ^ least(attempt_count, 7))::integer))
           else available_at
         end,
         lease_token = null,
         lease_expires_at = null,
         last_error_code = p_error_code,
         completed_at = case when next_state = 'completed' then pg_catalog.now() else null end,
         updated_at = pg_catalog.now()
   where id = p_task_id;

  return next_state;
end;
$function$;

-- 6) Evidence and task queues are server-only. SECURITY DEFINER entry points
-- expose narrowly scoped operations; clients receive no table privileges.
alter table billing.event_processing_jobs enable row level security;
alter table billing.event_processing_attempts enable row level security;
alter table billing.event_processing_attempt_results enable row level security;
alter table billing.provider_event_anomalies enable row level security;
alter table billing.reconciliation_tasks enable row level security;
alter table billing.reconciliation_task_attempts enable row level security;
alter table billing.reconciliation_task_attempt_results enable row level security;

revoke all on table billing.event_processing_jobs,
  billing.event_processing_attempts, billing.event_processing_attempt_results,
  billing.provider_event_anomalies, billing.reconciliation_tasks,
  billing.reconciliation_task_attempts, billing.reconciliation_task_attempt_results
from public, anon, authenticated, service_role;

revoke all on function billing.create_event_processing_job_v1() from public, anon, authenticated;
revoke all on function billing.release_event_job_after_verification_v1() from public, anon, authenticated;
revoke all on function billing.record_provider_event_digest_conflict_v1(text,text,text,text,text) from public, anon, authenticated;
revoke all on function billing.claim_event_processing_jobs_v1(integer,integer,text) from public, anon, authenticated;
revoke all on function billing.finish_event_processing_job_v1(uuid,uuid,text,text) from public, anon, authenticated;
revoke all on function billing.enqueue_reconciliation_task_v1(text,text,uuid,uuid,uuid,jsonb) from public, anon, authenticated;
revoke all on function billing.claim_reconciliation_tasks_v1(integer,integer,text) from public, anon, authenticated;
revoke all on function billing.finish_reconciliation_task_v1(uuid,uuid,text,text) from public, anon, authenticated;

grant execute on function billing.record_provider_event_digest_conflict_v1(text,text,text,text,text) to service_role;
grant execute on function billing.claim_event_processing_jobs_v1(integer,integer,text) to service_role;
grant execute on function billing.finish_event_processing_job_v1(uuid,uuid,text,text) to service_role;
grant execute on function billing.enqueue_reconciliation_task_v1(text,text,uuid,uuid,uuid,jsonb) to service_role;
grant execute on function billing.claim_reconciliation_tasks_v1(integer,integer,text) to service_role;
grant execute on function billing.finish_reconciliation_task_v1(uuid,uuid,text,text) to service_role;

commit;

-- Operational boundary:
-- - Ingress verifies provider authentication before inserting the event + receipt.
-- - Worker reads the event/receipt, correlates identities, and performs no client writes.
-- - Provider status lookup is performed only by a provider-specific trusted adapter.
-- - A task named finalize_verified_capture is a queue signal, not authorization.
--   The finalizer must re-read proof, order, capture and state under lock.
-- - Never store secrets, auth headers, raw payment payloads or card data here.
