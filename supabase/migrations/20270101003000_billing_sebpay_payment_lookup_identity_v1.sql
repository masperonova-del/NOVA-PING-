-- Persist the trusted SebPay API lookup identity on the local order.
-- This allows the webhook to choose collection vs hosted-checkout lookup from
-- server-owned Billing data rather than guessing from webhook JSON.
-- Legacy orders remain NULL and must fail closed until explicitly backfilled.

alter table billing.orders
  add column provider_payment_kind text,
  add column provider_checkout_session_id text;

alter table billing.orders
  add constraint orders_sebpay_lookup_identity_check
  check (
    (
      provider_payment_kind is null
      and provider_checkout_session_id is null
    )
    or
    (
      provider_code = 'sebpay'
      and provider_account_id is not null
      and provider_payment_kind = 'collection'
      and provider_checkout_session_id is null
    )
    or
    (
      provider_code = 'sebpay'
      and provider_account_id is not null
      and provider_payment_kind = 'checkout'
      and provider_checkout_session_id is not null
      and char_length(provider_checkout_session_id) between 1 and 255
    )
  );

create unique index orders_sebpay_checkout_session_account_unique
  on billing.orders (provider_account_id, provider_checkout_session_id)
  where provider_payment_kind = 'checkout'
    and provider_checkout_session_id is not null;

create or replace function billing.guard_sebpay_lookup_identity_v1()
returns trigger
language plpgsql
set search_path = pg_catalog
as $function$
begin
  if tg_op = 'UPDATE' and old.provider_payment_kind is not null
     and (
       new.provider_payment_kind is distinct from old.provider_payment_kind
       or new.provider_checkout_session_id is distinct from old.provider_checkout_session_id
     ) then
    raise exception 'SebPay payment lookup identity is immutable once assigned'
      using errcode = '23514';
  end if;

  return new;
end;
$function$;

revoke all on function billing.guard_sebpay_lookup_identity_v1()
  from public, anon, authenticated;

create trigger orders_sebpay_lookup_identity_immutable_v1
before update of provider_payment_kind, provider_checkout_session_id
on billing.orders
for each row execute function billing.guard_sebpay_lookup_identity_v1();

comment on column billing.orders.provider_payment_kind is
  'Trusted SebPay API lookup selector: collection or checkout. NULL means legacy/unconfigured and webhook processing must fail closed.';
comment on column billing.orders.provider_checkout_session_id is
  'Persisted SebPay hosted-checkout session identifier; never sourced from webhook JSON during reconciliation.';
