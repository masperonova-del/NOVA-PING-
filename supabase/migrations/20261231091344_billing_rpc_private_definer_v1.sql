-- Keep privileged billing reads in the private schema.
-- Public PostgREST RPCs become SECURITY INVOKER wrappers only.

create or replace function billing.rpc_list_plans_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog
as $function$
declare
  result jsonb;
begin
  if auth.uid() is null then
    raise exception 'authentication required' using errcode = '42501';
  end if;

  select coalesce(
    jsonb_agg(
      jsonb_build_object(
        'code', p.code,
        'duration_days', p.duration_days,
        'amount_minor', pp.amount_minor,
        'currency', pp.currency
      )
      order by p.duration_days
    ),
    '[]'::jsonb
  )
  into result
  from billing.plans p
  join billing.plan_prices pp on pp.plan_id = p.id
  where p.active is true
    and pp.active is true
    and pp.market_code = 'GA'
    and pp.currency = 'XAF'
    and pp.valid_from <= now()
    and (pp.valid_until is null or pp.valid_until > now());

  return result;
end;
$function$;

create or replace function billing.rpc_get_subscription_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog
as $function$
declare
  result jsonb;
begin
  if auth.uid() is null then
    raise exception 'authentication required' using errcode = '42501';
  end if;

  select jsonb_build_object(
    'status',
      case
        when s.status = 'revoked' then 'revoked'
        when s.ends_at <= now() then 'expired'
        when s.starts_at > now() then 'scheduled'
        else 'active'
      end,
    'starts_at', s.starts_at,
    'ends_at', s.ends_at,
    'plan', jsonb_build_object(
      'code', p.code,
      'duration_days', p.duration_days
    )
  )
  into result
  from billing.subscriptions s
  join billing.plans p on p.id = s.plan_id
  where s.user_id = auth.uid()
  order by s.ends_at desc
  limit 1;

  return result;
end;
$function$;

create or replace function billing.rpc_get_history_v1(p_limit integer default 20)
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog
as $function$
declare
  result jsonb;
  safe_limit integer;
begin
  if auth.uid() is null then
    raise exception 'authentication required' using errcode = '42501';
  end if;

  safe_limit := least(greatest(coalesce(p_limit, 20), 1), 50);

  select coalesce(
    jsonb_agg(
      jsonb_build_object(
        'id', o.id,
        'plan', jsonb_build_object(
          'code', o.plan_code_snapshot,
          'duration_days', o.duration_days_snapshot
        ),
        'market_code', o.market_code,
        'currency', o.currency,
        'amount_minor', o.amount_minor,
        'status', o.status,
        'created_at', o.created_at,
        'expires_at', o.expires_at,
        'paid_at', o.paid_at,
        'transactions', coalesce(
          (
            select jsonb_agg(
              jsonb_build_object(
                'amount_minor', t.amount_minor,
                'currency', t.currency,
                'status', t.status,
                'verified_at', t.verified_at,
                'created_at', t.created_at
              )
              order by t.created_at desc
            )
            from billing.transactions t
            where t.order_id = o.id
          ),
          '[]'::jsonb
        )
      )
      order by o.created_at desc
    ),
    '[]'::jsonb
  )
  into result
  from (
    select
      id,
      plan_code_snapshot,
      duration_days_snapshot,
      market_code,
      currency,
      amount_minor,
      status,
      created_at,
      expires_at,
      paid_at
    from billing.orders
    where user_id = auth.uid()
    order by created_at desc
    limit safe_limit
  ) o;

  return result;
end;
$function$;

revoke all on function billing.rpc_list_plans_v1() from public, anon;
revoke all on function billing.rpc_get_subscription_v1() from public, anon;
revoke all on function billing.rpc_get_history_v1(integer) from public, anon;

grant usage on schema billing to authenticated;
grant execute on function billing.rpc_list_plans_v1() to authenticated;
grant execute on function billing.rpc_get_subscription_v1() to authenticated;
grant execute on function billing.rpc_get_history_v1(integer) to authenticated;

create or replace function public.billing_list_plans_v1()
returns jsonb
language sql
stable
security invoker
set search_path = pg_catalog
as $function$
  select billing.rpc_list_plans_v1();
$function$;

create or replace function public.billing_get_subscription_v1()
returns jsonb
language sql
stable
security invoker
set search_path = pg_catalog
as $function$
  select billing.rpc_get_subscription_v1();
$function$;

create or replace function public.billing_get_history_v1(p_limit integer default 20)
returns jsonb
language sql
stable
security invoker
set search_path = pg_catalog
as $function$
  select billing.rpc_get_history_v1(p_limit);
$function$;

revoke all on function public.billing_list_plans_v1() from public, anon;
revoke all on function public.billing_get_subscription_v1() from public, anon;
revoke all on function public.billing_get_history_v1(integer) from public, anon;

grant execute on function public.billing_list_plans_v1() to authenticated;
grant execute on function public.billing_get_subscription_v1() to authenticated;
grant execute on function public.billing_get_history_v1(integer) to authenticated;
