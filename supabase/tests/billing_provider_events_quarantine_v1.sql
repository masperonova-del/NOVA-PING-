-- Provider-event quarantine schema regression tests.
-- Disposable PostgreSQL/Supabase-compatible database only. All changes roll back.
begin;

do $test$
declare
  event_id uuid := gen_random_uuid();
  event_insert_rejected boolean := false;
  transition_rejected boolean := false;
  missing_fields_rejected boolean := false;
  processed_at_rejected boolean := false;
  code_immutable boolean := false;
  timestamp_immutable boolean := false;
  reopen_rejected boolean := false;
begin
  -- QEV-01: a new event cannot be inserted directly in quarantined state.
  begin
    insert into billing.provider_events (
      provider_code, provider_event_id, payload_digest, processing_status,
      quarantined_at, quarantine_code
    ) values (
      'test_provider', 'quarantine-initial-state', repeat('a',64), 'quarantined',
      clock_timestamp(), 'manual_review'
    );
  exception when check_violation then
    event_insert_rejected := true;
  end;
  if not event_insert_rejected then
    raise exception 'TEST FAILURE QEV-01: direct quarantined insert was accepted';
  end if;

  insert into billing.provider_events (
    id, provider_code, provider_event_id, payload_digest, processing_status
  ) values (
    event_id, 'test_provider', 'quarantine-transition', repeat('b',64), 'received'
  );

  -- QEV-02: received -> quarantined is forbidden.
  begin
    update billing.provider_events
       set processing_status = 'quarantined',
           quarantined_at = clock_timestamp(),
           quarantine_code = 'manual_review'
     where id = event_id;
  exception when check_violation then
    transition_rejected := true;
  end;
  if not transition_rejected then
    raise exception 'TEST FAILURE QEV-02: received -> quarantined was accepted';
  end if;

  update billing.provider_events
     set processing_status = 'processing'
   where id = event_id;

  -- QEV-04: processing -> quarantined requires both quarantine fields.
  begin
    update billing.provider_events
       set processing_status = 'quarantined',
           quarantine_code = 'manual_review'
     where id = event_id;
  exception when check_violation then
    missing_fields_rejected := true;
  end;
  if not missing_fields_rejected then
    raise exception 'TEST FAILURE QEV-04: quarantine without timestamp was accepted';
  end if;

  -- QEV-05: processed_at is forbidden for quarantined events.
  begin
    update billing.provider_events
       set processing_status = 'quarantined',
           quarantined_at = clock_timestamp(),
           quarantine_code = 'manual_review',
           processed_at = clock_timestamp()
     where id = event_id;
  exception when check_violation then
    processed_at_rejected := true;
  end;
  if not processed_at_rejected then
    raise exception 'TEST FAILURE QEV-05: quarantined event accepted processed_at';
  end if;

  -- QEV-03: valid processing -> quarantined transition is accepted.
  update billing.provider_events
     set processing_status = 'quarantined',
         quarantined_at = clock_timestamp(),
         quarantine_code = 'manual_review'
   where id = event_id;

  if not exists (
    select 1 from billing.provider_events
     where id = event_id
       and processing_status = 'quarantined'
       and quarantined_at is not null
       and quarantine_code = 'manual_review'
       and processed_at is null
  ) then
    raise exception 'TEST FAILURE QEV-03: valid quarantine state was not persisted';
  end if;

  -- QEV-12: execute the deferred terminal-state trigger against the final row.
  set constraints provider_events_terminal_state_v2 immediate;

  -- QEV-06: quarantine timestamp and reason are immutable once assigned.
  begin
    update billing.provider_events
       set quarantine_code = 'other_reason'
     where id = event_id;
  exception when check_violation then
    code_immutable := true;
  end;
  if not code_immutable then
    raise exception 'TEST FAILURE QEV-06: quarantine code was mutable';
  end if;

  begin
    update billing.provider_events
       set quarantined_at = quarantined_at + interval '1 second'
     where id = event_id;
  exception when check_violation then
    timestamp_immutable := true;
  end;
  if not timestamp_immutable then
    raise exception 'TEST FAILURE QEV-06: quarantine timestamp was mutable';
  end if;

  -- QEV-09: quarantined -> processing is forbidden.
  begin
    update billing.provider_events
       set processing_status = 'processing'
     where id = event_id;
  exception when check_violation then
    reopen_rejected := true;
  end;
  if not reopen_rejected then
    raise exception 'TEST FAILURE QEV-09: quarantined event was reopened';
  end if;

  -- QEV-10/11: client roles have no table access; service_role cannot delete ledger rows.
  if has_table_privilege('anon', 'billing.provider_events', 'SELECT')
     or has_table_privilege('anon', 'billing.provider_events', 'INSERT')
     or has_table_privilege('anon', 'billing.provider_events', 'UPDATE')
     or has_table_privilege('authenticated', 'billing.provider_events', 'SELECT')
     or has_table_privilege('authenticated', 'billing.provider_events', 'INSERT')
     or has_table_privilege('authenticated', 'billing.provider_events', 'UPDATE')
     or has_table_privilege('service_role', 'billing.provider_events', 'DELETE') then
    raise exception 'TEST FAILURE QEV-10/11: Billing provider-event privileges were broadened';
  end if;

  raise notice 'PASS QEV-01/02/03/04/05/06/09/10/11/12: provider-event quarantine schema invariants';
end;
$test$;

rollback;
