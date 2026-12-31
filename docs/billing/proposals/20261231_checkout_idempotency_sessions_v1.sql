-- PROPOSAL ONLY — NOVA PAY checkout idempotency/session persistence v1.
-- Store under docs/proposals; DO NOT apply this file to a live Supabase project.
-- Preconditions: Billing core + integrity + state transitions + hardening v2.
-- This is an additive draft. It does not call a payment provider or create a payment.

begin;

-- 1) Durable semantic request identity.
-- Nullable for legacy rows and compatibility with pre-checkout fixtures.
-- The checkout order-creation service MUST populate both values for every
-- newly-created checkout order. A later cutover migration may enforce NOT NULL
-- after legacy rows have been classified and all writers have been upgraded.
alter table billing.orders
  add column request_fingerprint_version smallint,
  add column request_fingerprint text,
  add column provider_account_key text,
  add column provider_environment text;

alter table billing.orders
  add constraint orders_request_fingerprint_pair_v1
  check (
    (request_fingerprint_version is null and request_fingerprint is null)
    or
    (request_fingerprint_version is not null
      and request_fingerprint_version between 1 and 32767
      and request_fingerprint is not null
      and request_fingerprint ~ '^[0-9a-f]{64}
  ),
  add constraint orders_provider_account_environment_pair_v1
  check (
    (provider_account_key is null and provider_environment is null)
    or
    (provider_account_key is not null
      and char_length(provider_account_key) between 1 and 128
      and provider_environment is not null
      and provider_environment in ('sandbox', 'production'))
  );

create or replace function billing.guard_order_checkout_identity_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  -- A legacy row may receive its fingerprint exactly once while still unused.
  -- Existing populated fingerprints and provider-account bindings are immutable.
  if old.request_fingerprint_version is not null
     and (new.request_fingerprint_version is distinct from old.request_fingerprint_version
       or new.request_fingerprint is distinct from old.request_fingerprint) then
    raise exception 'order request fingerprint is immutable once assigned'
      using errcode = '23514';
  end if;

  if old.request_fingerprint_version is null
     and (new.request_fingerprint_version is not null or new.request_fingerprint is not null)
     and (old.status <> 'created'
       or exists (select 1 from billing.checkout_sessions s where s.order_id = old.id)) then
    raise exception 'request fingerprint can only be assigned to an unused created order'
      using errcode = '23514';
  end if;

  if old.provider_account_key is not null
     and (new.provider_account_key is distinct from old.provider_account_key
       or new.provider_environment is distinct from old.provider_environment) then
    raise exception 'order provider account/environment binding is immutable once assigned'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger orders_checkout_identity_guard_v1
before update of request_fingerprint_version, request_fingerprint,
  provider_account_key, provider_environment
on billing.orders
for each row execute function billing.guard_order_checkout_identity_v1();

revoke all on function billing.guard_order_checkout_identity_v1()
  from public, anon, authenticated;

-- 2) Provider checkout attempts are separate from orders.provider_reference
-- (merchant/order reference) and transactions.provider_transaction_id
-- (capture identity).
create table billing.checkout_sessions (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  order_id uuid not null references billing.orders(id) on delete restrict,
  provider_code text not null check (provider_code ~ '^[a-z][a-z0-9_]{1,47}$'),
  provider_account_key text not null
    check (char_length(provider_account_key) between 1 and 128),
  provider_environment text not null
    check (provider_environment in ('sandbox', 'production')),
  attempt_number integer not null check (attempt_number > 0),
  provider_idempotency_key text not null
    check (char_length(provider_idempotency_key) between 16 and 128),
  provider_session_reference text,
  status text not null default 'creating'
    check (status in (
      'creating', 'ready', 'pending', 'unknown',
      'expired', 'failed', 'completed', 'superseded'
    )),
  checkout_url_ciphertext bytea,
  url_expires_at timestamptz,
  next_reconcile_at timestamptz,
  last_error_code text
    check (last_error_code is null or char_length(last_error_code) between 1 and 96),
  created_at timestamptz not null default pg_catalog.now(),
  updated_at timestamptz not null default pg_catalog.now(),
  check (url_expires_at is null or url_expires_at > created_at),
  check (checkout_url_ciphertext is null or octet_length(checkout_url_ciphertext) > 0),
  unique (order_id, attempt_number),
  unique (
    provider_code, provider_account_key, provider_environment,
    provider_idempotency_key
  )
);

create unique index checkout_sessions_provider_reference_unique_v1
  on billing.checkout_sessions (
    provider_code, provider_account_key, provider_environment,
    provider_session_reference
  )
  where provider_session_reference is not null;

-- Only one potentially payable or unresolved session can exist for an order.
-- unknown deliberately remains active: a timeout is not proof of failure.
create unique index checkout_sessions_one_active_per_order_v1
  on billing.checkout_sessions(order_id)
  where status in ('creating', 'ready', 'pending', 'unknown');

create index checkout_sessions_reconcile_queue_v1
  on billing.checkout_sessions(next_reconcile_at, created_at)
  where status in ('creating', 'unknown');

create index checkout_sessions_order_history_v1
  on billing.checkout_sessions(order_id, attempt_number desc);

create or replace function billing.set_checkout_session_updated_at_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  new.updated_at := pg_catalog.now();
  return new;
end;
$function$;

create trigger checkout_sessions_set_updated_at_v1
before update on billing.checkout_sessions
for each row execute function billing.set_checkout_session_updated_at_v1();

create or replace function billing.guard_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  order_provider text;
  order_account text;
  order_environment text;
begin
  if tg_op = 'INSERT' then
    if new.status <> 'creating' then
      raise exception 'checkout sessions must start in creating state'
        using errcode = '23514';
    end if;

    select o.provider_code, o.provider_account_key, o.provider_environment
      into order_provider, order_account, order_environment
      from billing.orders o
     where o.id = new.order_id
     for update;

    if not found then
      raise exception 'checkout session order not found' using errcode = '23503';
    end if;

    if order_provider is distinct from new.provider_code
       or order_account is distinct from new.provider_account_key
       or order_environment is distinct from new.provider_environment then
      raise exception 'checkout session provider binding does not match order'
        using errcode = '23514';
    end if;

    return new;
  end if;

  if new.id is distinct from old.id
     or new.order_id is distinct from old.order_id
     or new.provider_code is distinct from old.provider_code
     or new.provider_account_key is distinct from old.provider_account_key
     or new.provider_environment is distinct from old.provider_environment
     or new.attempt_number is distinct from old.attempt_number
     or new.provider_idempotency_key is distinct from old.provider_idempotency_key
     or new.created_at is distinct from old.created_at then
    raise exception 'checkout session identity is immutable'
      using errcode = '23514';
  end if;

  if old.provider_session_reference is not null
     and new.provider_session_reference is distinct from old.provider_session_reference then
    raise exception 'provider checkout-session reference is immutable once assigned'
      using errcode = '23514';
  end if;

  if new.status is distinct from old.status and not (
    (old.status = 'creating' and new.status in ('ready', 'unknown', 'failed'))
    or (old.status = 'ready' and new.status in ('pending', 'unknown', 'expired', 'superseded', 'completed'))
    or (old.status = 'pending' and new.status in ('unknown', 'expired', 'superseded', 'completed'))
    or (old.status = 'unknown' and new.status in ('ready', 'pending', 'expired', 'failed', 'superseded', 'completed'))
  ) then
    raise exception 'invalid checkout session transition: % -> %', old.status, new.status
      using errcode = '23514';
  end if;

  if old.status in ('expired', 'failed', 'completed', 'superseded')
     and new.status is distinct from old.status then
    raise exception 'terminal checkout session state is immutable'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger checkout_sessions_guard_v1
before insert or update on billing.checkout_sessions
for each row execute function billing.guard_checkout_session_v1();

create or replace function billing.validate_completed_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.status = 'completed' and not exists (
    select 1
      from billing.orders o
      join billing.transactions t on t.order_id = o.id
     where o.id = new.order_id
       and o.status in ('paid', 'refunded')
       and t.status in ('succeeded', 'refunded')
  ) then
    raise exception 'completed checkout session requires a paid/refunded order and verified capture'
      using errcode = '23514';
  end if;
  return null;
end;
$function$;

create constraint trigger checkout_session_completed_consistency_v1
after insert or update of status on billing.checkout_sessions
deferrable initially deferred
for each row execute function billing.validate_completed_checkout_session_v1();

revoke all on function billing.set_checkout_session_updated_at_v1()
  from public, anon, authenticated;
revoke all on function billing.guard_checkout_session_v1()
  from public, anon, authenticated;
revoke all on function billing.validate_completed_checkout_session_v1()
  from public, anon, authenticated;

-- 3) Bind provider events to the exact session attempt when known.
alter table billing.provider_events
  add column checkout_session_id uuid
  references billing.checkout_sessions(id) on delete restrict;

create index provider_events_checkout_session_id_v1
  on billing.provider_events(checkout_session_id)
  where checkout_session_id is not null;

create or replace function billing.guard_provider_event_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  session_order uuid;
  session_provider text;
begin
  if tg_op = 'UPDATE'
     and old.checkout_session_id is not null
     and new.checkout_session_id is distinct from old.checkout_session_id then
    raise exception 'provider event checkout-session binding is immutable once assigned'
      using errcode = '23514';
  end if;

  if new.checkout_session_id is not null then
    select s.order_id, s.provider_code
      into session_order, session_provider
      from billing.checkout_sessions s
     where s.id = new.checkout_session_id;

    if not found
       or new.order_id is distinct from session_order
       or new.provider_code is distinct from session_provider then
      raise exception 'provider event does not match checkout session order/provider'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create trigger provider_events_checkout_session_guard_v1
before insert or update of checkout_session_id, order_id, provider_code
on billing.provider_events
for each row execute function billing.guard_provider_event_checkout_session_v1();

revoke all on function billing.guard_provider_event_checkout_session_v1()
  from public, anon, authenticated;

-- 4) Internal allocation primitive. The caller must already have authenticated
-- the user and verified the order fingerprint. This function only reserves a
-- durable attempt; it never contacts the provider and never marks payment paid.
create or replace function billing.reserve_checkout_session_attempt_v1(
  p_order_id uuid,
  p_provider_code text,
  p_provider_account_key text,
  p_provider_environment text
)
returns uuid
language plpgsql
security definer
set search_path = pg_catalog
as $function$
declare
  target_order billing.orders%rowtype;
  active_session_id uuid;
  next_attempt integer;
  new_session_id uuid;
begin
  select *
    into target_order
    from billing.orders
   where id = p_order_id
   for update;

  if not found then
    raise exception 'billing order not found' using errcode = 'P0002';
  end if;

  if target_order.status not in ('created', 'pending') then
    raise exception 'checkout cannot be started for terminal order state'
      using errcode = '23514';
  end if;

  if p_provider_code is null
     or p_provider_code !~ '^[a-z][a-z0-9_]{1,47}
    raise exception 'invalid provider binding' using errcode = '22023';
  end if;

  if target_order.request_fingerprint_version is null
     or target_order.request_fingerprint is null then
    raise exception 'order is missing durable checkout request fingerprint'
      using errcode = '23514';
  end if;

  if target_order.provider_code is not null
     and target_order.provider_code is distinct from p_provider_code then
    raise exception 'order provider cannot be changed'
      using errcode = '23514';
  end if;

  if target_order.provider_account_key is not null
     and (target_order.provider_account_key is distinct from p_provider_account_key
       or target_order.provider_environment is distinct from p_provider_environment) then
    raise exception 'order provider account/environment cannot be changed'
      using errcode = '23514';
  end if;

  -- First assignment is serialized by the order row lock. The existing v2
  -- immutability trigger permits this initial binding but blocks later rewrites.
  if target_order.provider_code is null
     or target_order.provider_account_key is null then
    update billing.orders
       set provider_code = p_provider_code,
           provider_account_key = p_provider_account_key,
           provider_environment = p_provider_environment
     where id = p_order_id;
  end if;

  select s.id
    into active_session_id
    from billing.checkout_sessions s
   where s.order_id = p_order_id
     and s.status in ('creating', 'ready', 'pending', 'unknown')
   for update;

  if active_session_id is not null then
    return active_session_id;
  end if;

  select coalesce(max(s.attempt_number), 0) + 1
    into next_attempt
    from billing.checkout_sessions s
   where s.order_id = p_order_id;

  new_session_id := pg_catalog.gen_random_uuid();

  insert into billing.checkout_sessions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    attempt_number, provider_idempotency_key, status
  ) values (
    new_session_id, p_order_id, p_provider_code, p_provider_account_key,
    p_provider_environment, next_attempt, pg_catalog.gen_random_uuid()::text, 'creating'
  );

  return new_session_id;
end;
$function$;

revoke all on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) from public, anon, authenticated;
grant execute on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) to service_role;

-- 5) Access controls. Client roles get no direct access. service_role may perform
-- server-side transitions but cannot delete or truncate this audit trail.
alter table billing.checkout_sessions enable row level security;

revoke all on table billing.checkout_sessions from public, anon, authenticated;
grant all on table billing.checkout_sessions to service_role;
revoke delete, truncate on table billing.checkout_sessions from service_role;

-- The new order fields remain covered by the existing order RLS/table grants.
-- The provider event session FK does not grant client access to provider events.

create or replace function billing.prevent_checkout_session_delete_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  raise exception 'checkout session history cannot be deleted'
    using errcode = '23514';
end;
$function$;

create trigger checkout_sessions_no_delete_v1
before delete on billing.checkout_sessions
for each row execute function billing.prevent_checkout_session_delete_v1();

revoke all on function billing.prevent_checkout_session_delete_v1()
  from public, anon, authenticated;

commit;
)
  ),
  add constraint orders_provider_account_environment_pair_v1
  check (
    (provider_account_key is null and provider_environment is null)
    or
    (provider_account_key is not null
      and char_length(provider_account_key) between 1 and 128
      and provider_environment in ('sandbox', 'production'))
  );

create or replace function billing.guard_order_checkout_identity_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  -- A legacy row may receive its fingerprint exactly once while still unused.
  -- Existing populated fingerprints and provider-account bindings are immutable.
  if old.request_fingerprint_version is not null
     and (new.request_fingerprint_version is distinct from old.request_fingerprint_version
       or new.request_fingerprint is distinct from old.request_fingerprint) then
    raise exception 'order request fingerprint is immutable once assigned'
      using errcode = '23514';
  end if;

  if old.request_fingerprint_version is null
     and (new.request_fingerprint_version is not null or new.request_fingerprint is not null)
     and (old.status <> 'created'
       or exists (select 1 from billing.checkout_sessions s where s.order_id = old.id)) then
    raise exception 'request fingerprint can only be assigned to an unused created order'
      using errcode = '23514';
  end if;

  if old.provider_account_key is not null
     and (new.provider_account_key is distinct from old.provider_account_key
       or new.provider_environment is distinct from old.provider_environment) then
    raise exception 'order provider account/environment binding is immutable once assigned'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger orders_checkout_identity_guard_v1
before update of request_fingerprint_version, request_fingerprint,
  provider_account_key, provider_environment
on billing.orders
for each row execute function billing.guard_order_checkout_identity_v1();

revoke all on function billing.guard_order_checkout_identity_v1()
  from public, anon, authenticated;

-- 2) Provider checkout attempts are separate from orders.provider_reference
-- (merchant/order reference) and transactions.provider_transaction_id
-- (capture identity).
create table billing.checkout_sessions (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  order_id uuid not null references billing.orders(id) on delete restrict,
  provider_code text not null check (provider_code ~ '^[a-z][a-z0-9_]{1,47}$'),
  provider_account_key text not null
    check (char_length(provider_account_key) between 1 and 128),
  provider_environment text not null
    check (provider_environment in ('sandbox', 'production')),
  attempt_number integer not null check (attempt_number > 0),
  provider_idempotency_key text not null
    check (char_length(provider_idempotency_key) between 16 and 128),
  provider_session_reference text,
  status text not null default 'creating'
    check (status in (
      'creating', 'ready', 'pending', 'unknown',
      'expired', 'failed', 'completed', 'superseded'
    )),
  checkout_url_ciphertext bytea,
  url_expires_at timestamptz,
  next_reconcile_at timestamptz,
  last_error_code text
    check (last_error_code is null or char_length(last_error_code) between 1 and 96),
  created_at timestamptz not null default pg_catalog.now(),
  updated_at timestamptz not null default pg_catalog.now(),
  check (url_expires_at is null or url_expires_at > created_at),
  check (checkout_url_ciphertext is null or octet_length(checkout_url_ciphertext) > 0),
  unique (order_id, attempt_number),
  unique (
    provider_code, provider_account_key, provider_environment,
    provider_idempotency_key
  )
);

create unique index checkout_sessions_provider_reference_unique_v1
  on billing.checkout_sessions (
    provider_code, provider_account_key, provider_environment,
    provider_session_reference
  )
  where provider_session_reference is not null;

-- Only one potentially payable or unresolved session can exist for an order.
-- unknown deliberately remains active: a timeout is not proof of failure.
create unique index checkout_sessions_one_active_per_order_v1
  on billing.checkout_sessions(order_id)
  where status in ('creating', 'ready', 'pending', 'unknown');

create index checkout_sessions_reconcile_queue_v1
  on billing.checkout_sessions(next_reconcile_at, created_at)
  where status in ('creating', 'unknown');

create index checkout_sessions_order_history_v1
  on billing.checkout_sessions(order_id, attempt_number desc);

create or replace function billing.set_checkout_session_updated_at_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  new.updated_at := pg_catalog.now();
  return new;
end;
$function$;

create trigger checkout_sessions_set_updated_at_v1
before update on billing.checkout_sessions
for each row execute function billing.set_checkout_session_updated_at_v1();

create or replace function billing.guard_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  order_provider text;
  order_account text;
  order_environment text;
begin
  if tg_op = 'INSERT' then
    if new.status <> 'creating' then
      raise exception 'checkout sessions must start in creating state'
        using errcode = '23514';
    end if;

    select o.provider_code, o.provider_account_key, o.provider_environment
      into order_provider, order_account, order_environment
      from billing.orders o
     where o.id = new.order_id
     for update;

    if not found then
      raise exception 'checkout session order not found' using errcode = '23503';
    end if;

    if order_provider is distinct from new.provider_code
       or order_account is distinct from new.provider_account_key
       or order_environment is distinct from new.provider_environment then
      raise exception 'checkout session provider binding does not match order'
        using errcode = '23514';
    end if;

    return new;
  end if;

  if new.id is distinct from old.id
     or new.order_id is distinct from old.order_id
     or new.provider_code is distinct from old.provider_code
     or new.provider_account_key is distinct from old.provider_account_key
     or new.provider_environment is distinct from old.provider_environment
     or new.attempt_number is distinct from old.attempt_number
     or new.provider_idempotency_key is distinct from old.provider_idempotency_key
     or new.created_at is distinct from old.created_at then
    raise exception 'checkout session identity is immutable'
      using errcode = '23514';
  end if;

  if old.provider_session_reference is not null
     and new.provider_session_reference is distinct from old.provider_session_reference then
    raise exception 'provider checkout-session reference is immutable once assigned'
      using errcode = '23514';
  end if;

  if new.status is distinct from old.status and not (
    (old.status = 'creating' and new.status in ('ready', 'unknown', 'failed'))
    or (old.status = 'ready' and new.status in ('pending', 'unknown', 'expired', 'superseded', 'completed'))
    or (old.status = 'pending' and new.status in ('unknown', 'expired', 'superseded', 'completed'))
    or (old.status = 'unknown' and new.status in ('ready', 'pending', 'expired', 'failed', 'superseded', 'completed'))
  ) then
    raise exception 'invalid checkout session transition: % -> %', old.status, new.status
      using errcode = '23514';
  end if;

  if old.status in ('expired', 'failed', 'completed', 'superseded')
     and new.status is distinct from old.status then
    raise exception 'terminal checkout session state is immutable'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger checkout_sessions_guard_v1
before insert or update on billing.checkout_sessions
for each row execute function billing.guard_checkout_session_v1();

create or replace function billing.validate_completed_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.status = 'completed' and not exists (
    select 1
      from billing.orders o
      join billing.transactions t on t.order_id = o.id
     where o.id = new.order_id
       and o.status in ('paid', 'refunded')
       and t.status in ('succeeded', 'refunded')
  ) then
    raise exception 'completed checkout session requires a paid/refunded order and verified capture'
      using errcode = '23514';
  end if;
  return null;
end;
$function$;

create constraint trigger checkout_session_completed_consistency_v1
after insert or update of status on billing.checkout_sessions
deferrable initially deferred
for each row execute function billing.validate_completed_checkout_session_v1();

revoke all on function billing.set_checkout_session_updated_at_v1()
  from public, anon, authenticated;
revoke all on function billing.guard_checkout_session_v1()
  from public, anon, authenticated;
revoke all on function billing.validate_completed_checkout_session_v1()
  from public, anon, authenticated;

-- 3) Bind provider events to the exact session attempt when known.
alter table billing.provider_events
  add column checkout_session_id uuid
  references billing.checkout_sessions(id) on delete restrict;

create index provider_events_checkout_session_id_v1
  on billing.provider_events(checkout_session_id)
  where checkout_session_id is not null;

create or replace function billing.guard_provider_event_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  session_order uuid;
  session_provider text;
begin
  if old.checkout_session_id is not null
     and new.checkout_session_id is distinct from old.checkout_session_id then
    raise exception 'provider event checkout-session binding is immutable once assigned'
      using errcode = '23514';
  end if;

  if new.checkout_session_id is not null then
    select s.order_id, s.provider_code
      into session_order, session_provider
      from billing.checkout_sessions s
     where s.id = new.checkout_session_id;

    if not found
       or new.order_id is distinct from session_order
       or new.provider_code is distinct from session_provider then
      raise exception 'provider event does not match checkout session order/provider'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create trigger provider_events_checkout_session_guard_v1
before insert or update of checkout_session_id, order_id, provider_code
on billing.provider_events
for each row execute function billing.guard_provider_event_checkout_session_v1();

revoke all on function billing.guard_provider_event_checkout_session_v1()
  from public, anon, authenticated;

-- 4) Internal allocation primitive. The caller must already have authenticated
-- the user and verified the order fingerprint. This function only reserves a
-- durable attempt; it never contacts the provider and never marks payment paid.
create or replace function billing.reserve_checkout_session_attempt_v1(
  p_order_id uuid,
  p_provider_code text,
  p_provider_account_key text,
  p_provider_environment text
)
returns uuid
language plpgsql
security definer
set search_path = pg_catalog
as $function$
declare
  target_order billing.orders%rowtype;
  active_session_id uuid;
  next_attempt integer;
  new_session_id uuid;
begin
  select *
    into target_order
    from billing.orders
   where id = p_order_id
   for update;

  if not found then
    raise exception 'billing order not found' using errcode = 'P0002';
  end if;

  if target_order.status not in ('created', 'pending') then
    raise exception 'checkout cannot be started for terminal order state'
      using errcode = '23514';
  end if;

  if p_provider_code !~ '^[a-z][a-z0-9_]{1,47}$'
     or p_provider_account_key is null
     or char_length(p_provider_account_key) not between 1 and 128
     or p_provider_environment not in ('sandbox', 'production') then
    raise exception 'invalid provider binding' using errcode = '22023';
  end if;

  if target_order.request_fingerprint_version is null
     or target_order.request_fingerprint is null then
    raise exception 'order is missing durable checkout request fingerprint'
      using errcode = '23514';
  end if;

  if target_order.provider_code is not null
     and target_order.provider_code is distinct from p_provider_code then
    raise exception 'order provider cannot be changed'
      using errcode = '23514';
  end if;

  if target_order.provider_account_key is not null
     and (target_order.provider_account_key is distinct from p_provider_account_key
       or target_order.provider_environment is distinct from p_provider_environment) then
    raise exception 'order provider account/environment cannot be changed'
      using errcode = '23514';
  end if;

  -- First assignment is serialized by the order row lock. The existing v2
  -- immutability trigger permits this initial binding but blocks later rewrites.
  if target_order.provider_code is null
     or target_order.provider_account_key is null then
    update billing.orders
       set provider_code = p_provider_code,
           provider_account_key = p_provider_account_key,
           provider_environment = p_provider_environment
     where id = p_order_id;
  end if;

  select s.id
    into active_session_id
    from billing.checkout_sessions s
   where s.order_id = p_order_id
     and s.status in ('creating', 'ready', 'pending', 'unknown')
   for update;

  if active_session_id is not null then
    return active_session_id;
  end if;

  select coalesce(max(s.attempt_number), 0) + 1
    into next_attempt
    from billing.checkout_sessions s
   where s.order_id = p_order_id;

  new_session_id := pg_catalog.gen_random_uuid();

  insert into billing.checkout_sessions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    attempt_number, provider_idempotency_key, status
  ) values (
    new_session_id, p_order_id, p_provider_code, p_provider_account_key,
    p_provider_environment, next_attempt, pg_catalog.gen_random_uuid()::text, 'creating'
  );

  return new_session_id;
end;
$function$;

revoke all on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) from public, anon, authenticated;
grant execute on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) to service_role;

-- 5) Access controls. Client roles get no direct access. service_role may perform
-- server-side transitions but cannot delete or truncate this audit trail.
alter table billing.checkout_sessions enable row level security;

revoke all on table billing.checkout_sessions from public, anon, authenticated;
grant all on table billing.checkout_sessions to service_role;
revoke delete, truncate on table billing.checkout_sessions from service_role;

-- The new order fields remain covered by the existing order RLS/table grants.
-- The provider event session FK does not grant client access to provider events.

create or replace function billing.prevent_checkout_session_delete_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  raise exception 'checkout session history cannot be deleted'
    using errcode = '23514';
end;
$function$;

create trigger checkout_sessions_no_delete_v1
before delete on billing.checkout_sessions
for each row execute function billing.prevent_checkout_session_delete_v1();

revoke all on function billing.prevent_checkout_session_delete_v1()
  from public, anon, authenticated;

commit;

     or p_provider_account_key is null
     or char_length(p_provider_account_key) not between 1 and 128
     or p_provider_environment is null
     or p_provider_environment not in ('sandbox', 'production') then
    raise exception 'invalid provider binding' using errcode = '22023';
  end if;

  if target_order.request_fingerprint_version is null
     or target_order.request_fingerprint is null then
    raise exception 'order is missing durable checkout request fingerprint'
      using errcode = '23514';
  end if;

  if target_order.provider_code is not null
     and target_order.provider_code is distinct from p_provider_code then
    raise exception 'order provider cannot be changed'
      using errcode = '23514';
  end if;

  if target_order.provider_account_key is not null
     and (target_order.provider_account_key is distinct from p_provider_account_key
       or target_order.provider_environment is distinct from p_provider_environment) then
    raise exception 'order provider account/environment cannot be changed'
      using errcode = '23514';
  end if;

  -- First assignment is serialized by the order row lock. The existing v2
  -- immutability trigger permits this initial binding but blocks later rewrites.
  if target_order.provider_code is null
     or target_order.provider_account_key is null then
    update billing.orders
       set provider_code = p_provider_code,
           provider_account_key = p_provider_account_key,
           provider_environment = p_provider_environment
     where id = p_order_id;
  end if;

  select s.id
    into active_session_id
    from billing.checkout_sessions s
   where s.order_id = p_order_id
     and s.status in ('creating', 'ready', 'pending', 'unknown')
   for update;

  if active_session_id is not null then
    return active_session_id;
  end if;

  select coalesce(max(s.attempt_number), 0) + 1
    into next_attempt
    from billing.checkout_sessions s
   where s.order_id = p_order_id;

  new_session_id := pg_catalog.gen_random_uuid();

  insert into billing.checkout_sessions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    attempt_number, provider_idempotency_key, status
  ) values (
    new_session_id, p_order_id, p_provider_code, p_provider_account_key,
    p_provider_environment, next_attempt, pg_catalog.gen_random_uuid()::text, 'creating'
  );

  return new_session_id;
end;
$function$;

revoke all on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) from public, anon, authenticated;
grant execute on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) to service_role;

-- 5) Access controls. Client roles get no direct access. service_role may perform
-- server-side transitions but cannot delete or truncate this audit trail.
alter table billing.checkout_sessions enable row level security;

revoke all on table billing.checkout_sessions from public, anon, authenticated;
grant all on table billing.checkout_sessions to service_role;
revoke delete, truncate on table billing.checkout_sessions from service_role;

-- The new order fields remain covered by the existing order RLS/table grants.
-- The provider event session FK does not grant client access to provider events.

create or replace function billing.prevent_checkout_session_delete_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  raise exception 'checkout session history cannot be deleted'
    using errcode = '23514';
end;
$function$;

create trigger checkout_sessions_no_delete_v1
before delete on billing.checkout_sessions
for each row execute function billing.prevent_checkout_session_delete_v1();

revoke all on function billing.prevent_checkout_session_delete_v1()
  from public, anon, authenticated;

commit;
)
  ),
  add constraint orders_provider_account_environment_pair_v1
  check (
    (provider_account_key is null and provider_environment is null)
    or
    (provider_account_key is not null
      and char_length(provider_account_key) between 1 and 128
      and provider_environment in ('sandbox', 'production'))
  );

create or replace function billing.guard_order_checkout_identity_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  -- A legacy row may receive its fingerprint exactly once while still unused.
  -- Existing populated fingerprints and provider-account bindings are immutable.
  if old.request_fingerprint_version is not null
     and (new.request_fingerprint_version is distinct from old.request_fingerprint_version
       or new.request_fingerprint is distinct from old.request_fingerprint) then
    raise exception 'order request fingerprint is immutable once assigned'
      using errcode = '23514';
  end if;

  if old.request_fingerprint_version is null
     and (new.request_fingerprint_version is not null or new.request_fingerprint is not null)
     and (old.status <> 'created'
       or exists (select 1 from billing.checkout_sessions s where s.order_id = old.id)) then
    raise exception 'request fingerprint can only be assigned to an unused created order'
      using errcode = '23514';
  end if;

  if old.provider_account_key is not null
     and (new.provider_account_key is distinct from old.provider_account_key
       or new.provider_environment is distinct from old.provider_environment) then
    raise exception 'order provider account/environment binding is immutable once assigned'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger orders_checkout_identity_guard_v1
before update of request_fingerprint_version, request_fingerprint,
  provider_account_key, provider_environment
on billing.orders
for each row execute function billing.guard_order_checkout_identity_v1();

revoke all on function billing.guard_order_checkout_identity_v1()
  from public, anon, authenticated;

-- 2) Provider checkout attempts are separate from orders.provider_reference
-- (merchant/order reference) and transactions.provider_transaction_id
-- (capture identity).
create table billing.checkout_sessions (
  id uuid primary key default pg_catalog.gen_random_uuid(),
  order_id uuid not null references billing.orders(id) on delete restrict,
  provider_code text not null check (provider_code ~ '^[a-z][a-z0-9_]{1,47}$'),
  provider_account_key text not null
    check (char_length(provider_account_key) between 1 and 128),
  provider_environment text not null
    check (provider_environment in ('sandbox', 'production')),
  attempt_number integer not null check (attempt_number > 0),
  provider_idempotency_key text not null
    check (char_length(provider_idempotency_key) between 16 and 128),
  provider_session_reference text,
  status text not null default 'creating'
    check (status in (
      'creating', 'ready', 'pending', 'unknown',
      'expired', 'failed', 'completed', 'superseded'
    )),
  checkout_url_ciphertext bytea,
  url_expires_at timestamptz,
  next_reconcile_at timestamptz,
  last_error_code text
    check (last_error_code is null or char_length(last_error_code) between 1 and 96),
  created_at timestamptz not null default pg_catalog.now(),
  updated_at timestamptz not null default pg_catalog.now(),
  check (url_expires_at is null or url_expires_at > created_at),
  check (checkout_url_ciphertext is null or octet_length(checkout_url_ciphertext) > 0),
  unique (order_id, attempt_number),
  unique (
    provider_code, provider_account_key, provider_environment,
    provider_idempotency_key
  )
);

create unique index checkout_sessions_provider_reference_unique_v1
  on billing.checkout_sessions (
    provider_code, provider_account_key, provider_environment,
    provider_session_reference
  )
  where provider_session_reference is not null;

-- Only one potentially payable or unresolved session can exist for an order.
-- unknown deliberately remains active: a timeout is not proof of failure.
create unique index checkout_sessions_one_active_per_order_v1
  on billing.checkout_sessions(order_id)
  where status in ('creating', 'ready', 'pending', 'unknown');

create index checkout_sessions_reconcile_queue_v1
  on billing.checkout_sessions(next_reconcile_at, created_at)
  where status in ('creating', 'unknown');

create index checkout_sessions_order_history_v1
  on billing.checkout_sessions(order_id, attempt_number desc);

create or replace function billing.set_checkout_session_updated_at_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  new.updated_at := pg_catalog.now();
  return new;
end;
$function$;

create trigger checkout_sessions_set_updated_at_v1
before update on billing.checkout_sessions
for each row execute function billing.set_checkout_session_updated_at_v1();

create or replace function billing.guard_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  order_provider text;
  order_account text;
  order_environment text;
begin
  if tg_op = 'INSERT' then
    if new.status <> 'creating' then
      raise exception 'checkout sessions must start in creating state'
        using errcode = '23514';
    end if;

    select o.provider_code, o.provider_account_key, o.provider_environment
      into order_provider, order_account, order_environment
      from billing.orders o
     where o.id = new.order_id
     for update;

    if not found then
      raise exception 'checkout session order not found' using errcode = '23503';
    end if;

    if order_provider is distinct from new.provider_code
       or order_account is distinct from new.provider_account_key
       or order_environment is distinct from new.provider_environment then
      raise exception 'checkout session provider binding does not match order'
        using errcode = '23514';
    end if;

    return new;
  end if;

  if new.id is distinct from old.id
     or new.order_id is distinct from old.order_id
     or new.provider_code is distinct from old.provider_code
     or new.provider_account_key is distinct from old.provider_account_key
     or new.provider_environment is distinct from old.provider_environment
     or new.attempt_number is distinct from old.attempt_number
     or new.provider_idempotency_key is distinct from old.provider_idempotency_key
     or new.created_at is distinct from old.created_at then
    raise exception 'checkout session identity is immutable'
      using errcode = '23514';
  end if;

  if old.provider_session_reference is not null
     and new.provider_session_reference is distinct from old.provider_session_reference then
    raise exception 'provider checkout-session reference is immutable once assigned'
      using errcode = '23514';
  end if;

  if new.status is distinct from old.status and not (
    (old.status = 'creating' and new.status in ('ready', 'unknown', 'failed'))
    or (old.status = 'ready' and new.status in ('pending', 'unknown', 'expired', 'superseded', 'completed'))
    or (old.status = 'pending' and new.status in ('unknown', 'expired', 'superseded', 'completed'))
    or (old.status = 'unknown' and new.status in ('ready', 'pending', 'expired', 'failed', 'superseded', 'completed'))
  ) then
    raise exception 'invalid checkout session transition: % -> %', old.status, new.status
      using errcode = '23514';
  end if;

  if old.status in ('expired', 'failed', 'completed', 'superseded')
     and new.status is distinct from old.status then
    raise exception 'terminal checkout session state is immutable'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

create trigger checkout_sessions_guard_v1
before insert or update on billing.checkout_sessions
for each row execute function billing.guard_checkout_session_v1();

create or replace function billing.validate_completed_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if new.status = 'completed' and not exists (
    select 1
      from billing.orders o
      join billing.transactions t on t.order_id = o.id
     where o.id = new.order_id
       and o.status in ('paid', 'refunded')
       and t.status in ('succeeded', 'refunded')
  ) then
    raise exception 'completed checkout session requires a paid/refunded order and verified capture'
      using errcode = '23514';
  end if;
  return null;
end;
$function$;

create constraint trigger checkout_session_completed_consistency_v1
after insert or update of status on billing.checkout_sessions
deferrable initially deferred
for each row execute function billing.validate_completed_checkout_session_v1();

revoke all on function billing.set_checkout_session_updated_at_v1()
  from public, anon, authenticated;
revoke all on function billing.guard_checkout_session_v1()
  from public, anon, authenticated;
revoke all on function billing.validate_completed_checkout_session_v1()
  from public, anon, authenticated;

-- 3) Bind provider events to the exact session attempt when known.
alter table billing.provider_events
  add column checkout_session_id uuid
  references billing.checkout_sessions(id) on delete restrict;

create index provider_events_checkout_session_id_v1
  on billing.provider_events(checkout_session_id)
  where checkout_session_id is not null;

create or replace function billing.guard_provider_event_checkout_session_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
declare
  session_order uuid;
  session_provider text;
begin
  if old.checkout_session_id is not null
     and new.checkout_session_id is distinct from old.checkout_session_id then
    raise exception 'provider event checkout-session binding is immutable once assigned'
      using errcode = '23514';
  end if;

  if new.checkout_session_id is not null then
    select s.order_id, s.provider_code
      into session_order, session_provider
      from billing.checkout_sessions s
     where s.id = new.checkout_session_id;

    if not found
       or new.order_id is distinct from session_order
       or new.provider_code is distinct from session_provider then
      raise exception 'provider event does not match checkout session order/provider'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$function$;

create trigger provider_events_checkout_session_guard_v1
before insert or update of checkout_session_id, order_id, provider_code
on billing.provider_events
for each row execute function billing.guard_provider_event_checkout_session_v1();

revoke all on function billing.guard_provider_event_checkout_session_v1()
  from public, anon, authenticated;

-- 4) Internal allocation primitive. The caller must already have authenticated
-- the user and verified the order fingerprint. This function only reserves a
-- durable attempt; it never contacts the provider and never marks payment paid.
create or replace function billing.reserve_checkout_session_attempt_v1(
  p_order_id uuid,
  p_provider_code text,
  p_provider_account_key text,
  p_provider_environment text
)
returns uuid
language plpgsql
security definer
set search_path = pg_catalog
as $function$
declare
  target_order billing.orders%rowtype;
  active_session_id uuid;
  next_attempt integer;
  new_session_id uuid;
begin
  select *
    into target_order
    from billing.orders
   where id = p_order_id
   for update;

  if not found then
    raise exception 'billing order not found' using errcode = 'P0002';
  end if;

  if target_order.status not in ('created', 'pending') then
    raise exception 'checkout cannot be started for terminal order state'
      using errcode = '23514';
  end if;

  if p_provider_code !~ '^[a-z][a-z0-9_]{1,47}$'
     or p_provider_account_key is null
     or char_length(p_provider_account_key) not between 1 and 128
     or p_provider_environment not in ('sandbox', 'production') then
    raise exception 'invalid provider binding' using errcode = '22023';
  end if;

  if target_order.request_fingerprint_version is null
     or target_order.request_fingerprint is null then
    raise exception 'order is missing durable checkout request fingerprint'
      using errcode = '23514';
  end if;

  if target_order.provider_code is not null
     and target_order.provider_code is distinct from p_provider_code then
    raise exception 'order provider cannot be changed'
      using errcode = '23514';
  end if;

  if target_order.provider_account_key is not null
     and (target_order.provider_account_key is distinct from p_provider_account_key
       or target_order.provider_environment is distinct from p_provider_environment) then
    raise exception 'order provider account/environment cannot be changed'
      using errcode = '23514';
  end if;

  -- First assignment is serialized by the order row lock. The existing v2
  -- immutability trigger permits this initial binding but blocks later rewrites.
  if target_order.provider_code is null
     or target_order.provider_account_key is null then
    update billing.orders
       set provider_code = p_provider_code,
           provider_account_key = p_provider_account_key,
           provider_environment = p_provider_environment
     where id = p_order_id;
  end if;

  select s.id
    into active_session_id
    from billing.checkout_sessions s
   where s.order_id = p_order_id
     and s.status in ('creating', 'ready', 'pending', 'unknown')
   for update;

  if active_session_id is not null then
    return active_session_id;
  end if;

  select coalesce(max(s.attempt_number), 0) + 1
    into next_attempt
    from billing.checkout_sessions s
   where s.order_id = p_order_id;

  new_session_id := pg_catalog.gen_random_uuid();

  insert into billing.checkout_sessions (
    id, order_id, provider_code, provider_account_key, provider_environment,
    attempt_number, provider_idempotency_key, status
  ) values (
    new_session_id, p_order_id, p_provider_code, p_provider_account_key,
    p_provider_environment, next_attempt, pg_catalog.gen_random_uuid()::text, 'creating'
  );

  return new_session_id;
end;
$function$;

revoke all on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) from public, anon, authenticated;
grant execute on function billing.reserve_checkout_session_attempt_v1(
  uuid, text, text, text
) to service_role;

-- 5) Access controls. Client roles get no direct access. service_role may perform
-- server-side transitions but cannot delete or truncate this audit trail.
alter table billing.checkout_sessions enable row level security;

revoke all on table billing.checkout_sessions from public, anon, authenticated;
grant all on table billing.checkout_sessions to service_role;
revoke delete, truncate on table billing.checkout_sessions from service_role;

-- The new order fields remain covered by the existing order RLS/table grants.
-- The provider event session FK does not grant client access to provider events.

create or replace function billing.prevent_checkout_session_delete_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  raise exception 'checkout session history cannot be deleted'
    using errcode = '23514';
end;
$function$;

create trigger checkout_sessions_no_delete_v1
before delete on billing.checkout_sessions
for each row execute function billing.prevent_checkout_session_delete_v1();

revoke all on function billing.prevent_checkout_session_delete_v1()
  from public, anon, authenticated;

commit;
