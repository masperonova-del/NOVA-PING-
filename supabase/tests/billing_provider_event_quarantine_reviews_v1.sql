-- Provider-event quarantine review ledger regression tests.
-- Disposable PostgreSQL/Supabase-compatible database only. All changes roll back.
begin;

do $test$
declare
  event_id uuid := gen_random_uuid();
  unreviewed_event_id uuid := gen_random_uuid();
  primary_id uuid;
  same_reviewer_rejected boolean := false;
  missing_primary_rejected boolean := false;
  non_quarantined_rejected boolean := false;
  update_rejected boolean := false;
  delete_rejected boolean := false;
  truncate_rejected boolean := false;
  duplicate_primary_rejected boolean := false;
begin
  insert into billing.provider_events (
    id, provider_code, provider_event_id, payload_digest, processing_status
  ) values (
    event_id, 'test_provider', 'review-ledger-event-' || event_id::text,
    repeat('c',64), 'received'
  );

  update billing.provider_events
     set processing_status = 'processing'
   where id = event_id;

  update billing.provider_events
     set processing_status = 'quarantined',
         quarantined_at = clock_timestamp(),
         quarantine_code = 'refund_already_failed'
   where id = event_id;

  set constraints all immediate;

  -- QRL-01: primary review may be appended for a quarantined event.
  insert into billing.provider_event_quarantine_reviews (
    provider_event_id, case_reference, review_stage, outcome_code,
    rationale, evidence_references, reviewer_subject, reviewer_role
  ) values (
    event_id, 'CASE-' || event_id::text, 'primary',
    'provider_confirms_success_conflict', 'Provider evidence conflicts with local terminal refund state.',
    array['provider_case:TEST-100'], 'reviewer-A', 'billing_reviewer'
  ) returning id into primary_id;

  -- QRL-02: second review must be distinct from the primary reviewer.
  begin
    insert into billing.provider_event_quarantine_reviews (
      provider_event_id, case_reference, review_stage, outcome_code,
      rationale, reviewer_subject, reviewer_role
    ) values (
      event_id, 'CASE-' || event_id::text, 'second_review',
      'provider_confirms_success_conflict', 'Independent approval check.',
      'reviewer-A', 'billing_approver'
    );
  exception when check_violation then
    same_reviewer_rejected := true;
  end;
  if not same_reviewer_rejected then
    raise exception 'TEST FAILURE QRL-02: self-approval was accepted';
  end if;

  -- QRL-03: a real quarantined event with no primary review rejects a second review.
  insert into billing.provider_events (
    id, provider_code, provider_event_id, payload_digest, processing_status
  ) values (
    unreviewed_event_id, 'test_provider',
    'review-ledger-no-primary-' || unreviewed_event_id::text,
    repeat('e',64), 'received'
  );
  update billing.provider_events
     set processing_status = 'processing'
   where id = unreviewed_event_id;
  update billing.provider_events
     set processing_status = 'quarantined',
         quarantined_at = clock_timestamp(),
         quarantine_code = 'refund_already_failed'
   where id = unreviewed_event_id;
  set constraints all immediate;

  begin
    insert into billing.provider_event_quarantine_reviews (
      provider_event_id, case_reference, review_stage, outcome_code,
      rationale, reviewer_subject, reviewer_role
    ) values (
      unreviewed_event_id, 'CASE-NO-PRIMARY', 'second_review',
      'insufficient_evidence', 'No primary review exists.',
      'reviewer-B', 'billing_approver'
    );
  exception when check_violation then
    missing_primary_rejected := true;
  end;
  if not missing_primary_rejected then
    raise exception 'TEST FAILURE QRL-03: second review without primary was accepted';
  end if;

  -- QRL-04: a distinct approver may record the second review.
  insert into billing.provider_event_quarantine_reviews (
    provider_event_id, case_reference, review_stage, outcome_code,
    rationale, reviewer_subject, reviewer_role
  ) values (
    event_id, 'CASE-' || event_id::text, 'second_review',
    'provider_confirms_success_conflict', 'Independent evidence review completed.',
    'reviewer-B', 'billing_approver'
  );

  -- QRL-05: a second primary review is forbidden.
  begin
    insert into billing.provider_event_quarantine_reviews (
      provider_event_id, case_reference, review_stage, outcome_code,
      rationale, reviewer_subject, reviewer_role
    ) values (
      event_id, 'CASE-' || event_id::text, 'primary',
      'insufficient_evidence', 'Duplicate primary attempt.',
      'reviewer-C', 'billing_reviewer'
    );
  exception when unique_violation then
    duplicate_primary_rejected := true;
  end;
  if not duplicate_primary_rejected then
    raise exception 'TEST FAILURE QRL-05: duplicate primary review was accepted';
  end if;

  -- QRL-06: rows cannot be updated or deleted, even by a privileged DB session.
  begin
    update billing.provider_event_quarantine_reviews
       set rationale = 'rewritten'
     where id = primary_id;
  exception when check_violation then
    update_rejected := true;
  end;
  if not update_rejected then
    raise exception 'TEST FAILURE QRL-06: review row update was accepted';
  end if;

  begin
    delete from billing.provider_event_quarantine_reviews where id = primary_id;
  exception when check_violation then
    delete_rejected := true;
  end;
  if not delete_rejected then
    raise exception 'TEST FAILURE QRL-06: review row delete was accepted';
  end if;

  -- QRL-06b: even a privileged session cannot truncate the append-only ledger.
  begin
    execute 'truncate table billing.provider_event_quarantine_reviews';
  exception when check_violation then
    truncate_rejected := true;
  end;
  if not truncate_rejected then
    raise exception 'TEST FAILURE QRL-06b: review ledger truncate was accepted';
  end if;

  -- QRL-07: application client roles receive no table privileges.
  if has_table_privilege('anon', 'billing.provider_event_quarantine_reviews', 'SELECT')
     or has_table_privilege('anon', 'billing.provider_event_quarantine_reviews', 'INSERT')
     or has_table_privilege('authenticated', 'billing.provider_event_quarantine_reviews', 'SELECT')
     or has_table_privilege('authenticated', 'billing.provider_event_quarantine_reviews', 'INSERT')
     or has_table_privilege('service_role', 'billing.provider_event_quarantine_reviews', 'UPDATE')
     or has_table_privilege('service_role', 'billing.provider_event_quarantine_reviews', 'DELETE')
     or has_table_privilege('service_role', 'billing.provider_event_quarantine_reviews', 'TRUNCATE') then
    raise exception 'TEST FAILURE QRL-07: review ledger privileges are too broad';
  end if;

  -- QRL-08: the review insert guard refuses a non-quarantined parent.
  begin
    insert into billing.provider_events (
      provider_code, provider_event_id, payload_digest, processing_status
    ) values (
      'test_provider', 'review-ledger-non-quarantine-' || event_id::text,
      repeat('d',64), 'received'
    ) returning id into primary_id;

    insert into billing.provider_event_quarantine_reviews (
      provider_event_id, case_reference, review_stage, outcome_code,
      rationale, reviewer_subject, reviewer_role
    ) values (
      primary_id, 'CASE-NON-QUARANTINED', 'primary',
      'insufficient_evidence', 'Must not be accepted for a non-quarantined event.',
      'reviewer-D', 'billing_reviewer'
    );
  exception when check_violation then
    non_quarantined_rejected := true;
  end;
  if not non_quarantined_rejected then
    raise exception 'TEST FAILURE QRL-08: non-quarantined event received a review record';
  end if;

  if (select count(*) from billing.provider_event_quarantine_reviews
       where provider_event_id = event_id) <> 2 then
    raise exception 'TEST FAILURE QRL-09: expected two immutable review records';
  end if;

  raise notice 'PASS QRL-01/02/03/04/05/06/06b/07/08/09: quarantine review ledger invariants';
end;
$test$;

rollback;
