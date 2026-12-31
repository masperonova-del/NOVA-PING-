#!/usr/bin/env python3
"""Two-session subscription-extension race test for disposable PostgreSQL only."""
import os
import select
import subprocess

DB = os.environ["DATABASE_URL"]
PSQL = ["psql", DB, "-X", "-v", "ON_ERROR_STOP=1", "-qAt"]

USER = "b1000000-0000-4000-8000-000000000001"
ORDER_A = "b2000000-0000-4000-8000-000000000001"
ORDER_B = "b2000000-0000-4000-8000-000000000002"
TX_A = "b3000000-0000-4000-8000-000000000001"
TX_B = "b3000000-0000-4000-8000-000000000002"


def run(sql):
    result = subprocess.run(PSQL + ["-c", sql], text=True, capture_output=True)
    if result.returncode != 0:
        raise RuntimeError("psql failed: " + result.stderr + result.stdout)
    return result.stdout.strip()


def scalar(sql):
    return run(sql)


def seed():
    run(f"""
      insert into auth.users
        (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values
        ('{USER}','authenticated','authenticated',
         'subscription-race-user@billing.test','',now(),now(),now());

      insert into billing.orders
        (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,
         currency,amount_minor,status,idempotency_key,provider_code,provider_reference,
         created_at,expires_at)
      select '{ORDER_A}','{USER}',p.id,p.code,p.duration_days,
             'GA','XAF',1000,'pending','subscription-race-key-session-a',
             'test_provider','subscription-race-ref-a',
             now(),now()+interval '30 minutes'
        from billing.plans p where p.code='weekly';

      insert into billing.orders
        (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,
         currency,amount_minor,status,idempotency_key,provider_code,provider_reference,
         created_at,expires_at)
      select '{ORDER_B}','{USER}',p.id,p.code,p.duration_days,
             'GA','XAF',1000,'pending','subscription-race-key-session-b',
             'test_provider','subscription-race-ref-b',
             now(),now()+interval '30 minutes'
        from billing.plans p where p.code='weekly';

      insert into billing.transactions
        (id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at)
      values
        ('{TX_A}','{ORDER_A}','test_provider','subscription-race-capture-a',1000,'XAF','pending',now()),
        ('{TX_B}','{ORDER_B}','test_provider','subscription-race-capture-b',1000,'XAF','pending',now());

      update billing.transactions
         set status='succeeded', verified_at=clock_timestamp()
       where id in ('{TX_A}','{TX_B}');

      update billing.orders
         set status='paid', paid_at=clock_timestamp()
       where id in ('{ORDER_A}','{ORDER_B}');
    """)


def grant_sql(order_id):
    return f"""
      DO $grant$
      DECLARE
        order_row record;
        active_row record;
        grant_now timestamptz;
        grant_start timestamptz;
      BEGIN
        SELECT id,user_id,plan_id,duration_days_snapshot,status
          INTO STRICT order_row
          FROM billing.orders WHERE id='{order_id}';

        IF order_row.status <> 'paid' THEN
          RAISE EXCEPTION 'test grant requires paid order';
        END IF;

        -- Test-only per-user serialization, matching the documented lock contract.
        PERFORM pg_advisory_xact_lock(hashtextextended(order_row.user_id::text,0));
        grant_now := clock_timestamp();

        IF EXISTS (
          SELECT 1 FROM billing.subscriptions s
           WHERE s.user_id=order_row.user_id
             AND s.status='active'
             AND s.starts_at <= grant_now
             AND grant_now < s.ends_at
             AND s.plan_id <> order_row.plan_id
        ) THEN
          RAISE EXCEPTION 'different plan blocked' USING ERRCODE='23514';
        END IF;

        SELECT s.plan_id,s.ends_at
          INTO active_row
          FROM billing.subscriptions s
         WHERE s.user_id=order_row.user_id
           AND s.status='active'
           AND s.starts_at <= grant_now
           AND grant_now < s.ends_at
         ORDER BY s.ends_at DESC
         LIMIT 1
         FOR UPDATE;

        IF FOUND THEN
          grant_start := active_row.ends_at;
        ELSE
          grant_start := grant_now;
        END IF;

        INSERT INTO billing.subscriptions
          (user_id,plan_id,source_order_id,status,starts_at,ends_at)
        VALUES
          (order_row.user_id,order_row.plan_id,order_row.id,'active',
           grant_start,
           grant_start + make_interval(days => order_row.duration_days_snapshot::integer));
      END
      $grant$;
    """


def concurrent_success(sql_a, sql_b):
    a_sql = "BEGIN;\n" + sql_a + "\n\\\\echo LOCK_HELD\nSELECT pg_sleep(1.5);\nCOMMIT;\n"
    a = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.STDOUT, text=True, bufsize=1)
    a.stdin.write(a_sql)
    a.stdin.flush()

    ready, _, _ = select.select([a.stdout], [], [], 10)
    if not ready:
        a.kill()
        raise RuntimeError("session A did not reach its post-grant marker")

    marker = a.stdout.readline().strip()
    if marker != "LOCK_HELD":
        a.kill()
        raise RuntimeError("unexpected session A output: " + marker)

    # B must wait for A's advisory transaction lock, then extend A's committed period.
    run("BEGIN;\n" + sql_b + "\nCOMMIT;")
    a.stdin.close()
    a.wait(timeout=10)
    output = a.stdout.read()
    if a.returncode != 0:
        raise RuntimeError("session A failed: " + output)


def main():
    seed()
    concurrent_success(grant_sql(ORDER_A), grant_sql(ORDER_B))

    count = scalar(
        f"select count(*) from billing.subscriptions where user_id='{USER}'"
    )
    if count != "2":
        raise RuntimeError("expected exactly two entitlement periods, got " + count)

    adjacency = scalar(f"""
      select count(*) from (
        select ends_at,
               lead(starts_at) over (order by starts_at) as next_start
          from billing.subscriptions
         where user_id='{USER}'
      ) periods
      where next_start is not null and ends_at = next_start
    """)
    if adjacency != "1":
        raise RuntimeError("concurrent extensions are not adjacent and non-overlapping")

    total_duration = scalar(f"""
      select extract(epoch from (max(ends_at)-min(starts_at)))::bigint
        from billing.subscriptions where user_id='{USER}'
    """)
    if total_duration != "1209600":
        raise RuntimeError("expected combined duration of 14 days, got " + total_duration)

    print("PASS: two concurrent same-plan paid orders serialized through a per-user lock")
    print("PASS: the second period starts exactly at the first exclusive ends_at")
    print("PASS: combined entitlement duration is exactly 14 days with no overlap")
    print("All subscription race checks used the disposable PostgreSQL database.")


if __name__ == "__main__":
    main()
