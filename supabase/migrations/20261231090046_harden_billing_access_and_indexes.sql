-- Explicit client-deny policies and foreign-key indexes for Billing v1.
create policy billing_plans_deny_client_access
  on billing.plans for all to anon, authenticated
  using (false) with check (false);

create policy billing_plan_prices_deny_client_access
  on billing.plan_prices for all to anon, authenticated
  using (false) with check (false);

create policy billing_transactions_deny_client_access
  on billing.transactions for all to anon, authenticated
  using (false) with check (false);

create policy billing_provider_events_deny_client_access
  on billing.provider_events for all to anon, authenticated
  using (false) with check (false);

create policy billing_refunds_deny_client_access
  on billing.refunds for all to anon, authenticated
  using (false) with check (false);

create index orders_plan_id_idx on billing.orders (plan_id);
create index subscriptions_plan_id_idx on billing.subscriptions (plan_id);
