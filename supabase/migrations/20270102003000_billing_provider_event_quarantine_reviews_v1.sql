-- Append-only quarantine review ledger v1.
-- Internal metadata only: this migration does not resolve provider events or mutate financial rows.
-- Deploy only after PRs #151, #153 and #155 are reviewed in dependency order.

create table billing.provider_event_quarantine_reviews (
  id uuid primary key default gen_random_uuid(),
  provider_event_id uuid not null
    references billing.provider_events(id) on delete restrict,
  case_reference text not null
    check (char_length(case_reference) between 1 and 128),
  review_stage text not null
    check (review_stage in ('primary', 'second_review', 'note')),
  outcome_code text not null
    check (outcome_code in (
      'provider_confirms_failure',
      'provider_confirms_success_conflict',
      'provider_state_unknown',
      'identity_mismatch',
      'duplicate_or_replayed_evidence',
      'insufficient_evidence'
    )),
  rationale text not null
    check (char_length(rationale) between 1 and 1000),
  evidence_references text[] not null default '{}'
    check (cardinality(evidence_references) <= 20),
  reviewer_subject text not null
    check (char_length(reviewer_subject) between 1 and 255),
  reviewer_role text not null
    check (reviewer_role in ('billing_reviewer', 'billing_approver')),
  recorded_at timestamptz not null default clock_timestamp(),
  constraint provider_event_quarantine_review_stage_role_check check (
    (review_stage = 'primary' and reviewer_role = 'billing_reviewer')
    or (review_stage = 'second_review' and reviewer_role = 'billing_approver')
    or review_stage = 'note'
  )
);

create unique index provider_event_quarantine_one_primary_review_idx
  on billing.provider_event_quarantine_reviews(provider_event_id)
  where review_stage = 'primary';

create unique index provider_event_quarantine_one_second_review_idx
  on billing.provider_event_quarantine_reviews(provider_event_id)
  where review_stage = 'second_review';

create index provider_event_quarantine_reviews_case_idx
  on billing.provider_event_quarantine_reviews(case_reference, recorded_at);

create function billing.guard_provider_event_quarantine_review_insert_v1()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog
as $function$
declare
  event_status text;
  primary_reviewer text;
begin
  -- Serialize review-stage decisions for this event. This is a metadata lock only.
  select e.processing_status
    into event_status
    from billing.provider_events e
   where e.id = new.provider_event_id
   for update;

  if not found or event_status <> 'quarantined' then
    raise exception 'review records require an existing quarantined provider event'
      using errcode = '23514';
  end if;

  if new.review_stage = 'second_review' then
    select r.reviewer_subject
      into primary_reviewer
      from billing.provider_event_quarantine_reviews r
     where r.provider_event_id = new.provider_event_id
       and r.review_stage = 'primary';

    if not found then
      raise exception 'second review requires a primary review'
        using errcode = '23514';
    end if;

    if primary_reviewer = new.reviewer_subject then
      raise exception 'primary reviewer cannot approve their own review'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create trigger provider_event_quarantine_review_insert_guard_v1
before insert on billing.provider_event_quarantine_reviews
for each row execute function billing.guard_provider_event_quarantine_review_insert_v1();

create function billing.reject_provider_event_quarantine_review_mutation_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  raise exception 'provider-event quarantine review records are append-only'
    using errcode = '23514';
end;
$function$;

create trigger provider_event_quarantine_reviews_no_update_delete_v1
before update or delete on billing.provider_event_quarantine_reviews
for each row execute function billing.reject_provider_event_quarantine_review_mutation_v1();

create trigger provider_event_quarantine_reviews_no_truncate_v1
before truncate on billing.provider_event_quarantine_reviews
for each statement execute function billing.reject_provider_event_quarantine_review_mutation_v1();

alter table billing.provider_event_quarantine_reviews enable row level security;

revoke all on table billing.provider_event_quarantine_reviews
  from public, anon, authenticated, service_role;
grant select, insert on table billing.provider_event_quarantine_reviews to service_role;

revoke all on function billing.guard_provider_event_quarantine_review_insert_v1()
  from public, anon, authenticated;
revoke all on function billing.reject_provider_event_quarantine_review_mutation_v1()
  from public, anon, authenticated;

comment on table billing.provider_event_quarantine_reviews is
  'Append-only internal review metadata for quarantined provider events. Does not resolve events or authorize financial corrections.';
comment on column billing.provider_event_quarantine_reviews.evidence_references is
  'References to separately stored, access-controlled evidence; never raw payloads, signatures, secrets, or payment data.';
