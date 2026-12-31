#!/usr/bin/env python3
"""Two-session race regression tests for NOVA PING Billing.

Runs only against the disposable PostgreSQL service created by GitHub Actions.
No external provider, live payment endpoint, or deployed Supabase project is used.
"""
import os
import select
import subprocess
import sys
import time

DB = os.environ["DATABASE_URL"]
PSQL = ["psql", DB, "-X", "-v", "ON_ERROR_STOP=1", "-qAt"]

def run(sql, expected=0):
    result = subprocess.run(PSQL + ["-c", sql], text=True, capture_output=True)
    if expected == 0 and result.returncode != 0:
        raise RuntimeError("psql failed: " + result.stderr + result.stdout)
    if expected != 0 and result.returncode == 0:
        raise RuntimeError("statement unexpectedly succeeded: " + sql)
    return result

def seed():
    run("""
      insert into auth.users
        (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values
        ('a1000000-0000-4000-8000-000000000001','authenticated','authenticated',
         'race-test-user@billing.test','',now(),now(),now());
      insert into billing.orders
        (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,
         currency,amount_minor,status,idempotency_key,provider_code,provider_reference,
         created_at,expires_at,paid_at)
      select 'a2000000-0000-4000-8000-000000000001',
             'a1000000-0000-4000-8000-000000000001',p.id,p.code,p.duration_days,
             'GA','XAF',1000,'paid','race-order-refund-000001',
             'test_provider','race-refund-order-ref',
             now(),now()+interval '30 minutes',now()
        from billing.plans p where p.code='weekly';
      insert into billing.transactions
        (id,order_id,provider_code,provider_transaction_id,amount_minor,currency,
         status,verified_at,created_at)
      values
        ('a3000000-0000-4000-8000-000000000001',
         'a2000000-0000-4000-8000-000000000001','test_provider',
         'race-refund-capture',1000,'XAF','succeeded',now(),now());
      insert into billing.orders
        (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,
         currency,amount_minor,status,idempotency_key,provider_code,provider_reference,
         created_at,expires_at)
      select 'a2000000-0000-4000-8000-000000000002',
             'a1000000-0000-4000-8000-000000000001',p.id,p.code,p.duration_days,
             'GA','XAF',1000,'pending','race-order-capture-000001',
             'test_provider','race-capture-order-ref',
             now(),now()+interval '30 minutes'
        from billing.plans p where p.code='weekly';
    """)

def race(label, first_insert, second_insert):
    # Session A performs the real trigger/index operation, then holds its
    # transaction open. The marker proves the insert has completed before B starts.
    a_sql = "BEGIN;\n" + first_insert + "\n\\echo LOCK_HELD\nSELECT pg_sleep(1.5);\nCOMMIT;\n"
    a = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.STDOUT, text=True, bufsize=1)
    a.stdin.write(a_sql)
    a.stdin.flush()
    ready, _, _ = select.select([a.stdout], [], [], 10)
    if not ready:
        a.kill()
        raise RuntimeError(label + ": session A did not reach the lock-held marker")
    marker = a.stdout.readline().strip()
    if marker != "LOCK_HELD":
        a.kill()
        raise RuntimeError(label + ": unexpected session A output: " + marker)

    b = run("BEGIN;\n" + second_insert + "\nCOMMIT;", expected=1)
    a.stdin.close()
    a.wait(timeout=10)
    a_out = a.stdout.read()
    if a.returncode != 0:
        raise RuntimeError(label + ": session A failed: " + str(a_out))
    return b.stderr + b.stdout

def scalar(sql):
    result = run(sql)
    return result.stdout.strip()

def main():
    seed()

    # Two individually valid 600-unit refund reservations race for a 1,000-unit capture.
    refund_a = """
      insert into billing.refunds
        (transaction_id,idempotency_key,amount_minor,currency,status,reason_code)
      values ('a3000000-0000-4000-8000-000000000001',
              'race-refund-key-session-a',600,'XAF','requested','race_a');
    """
    refund_b = """
      insert into billing.refunds
        (transaction_id,idempotency_key,amount_minor,currency,status,reason_code)
      values ('a3000000-0000-4000-8000-000000000001',
              'race-refund-key-session-b',600,'XAF','requested','race_b');
    """
    refund_error = race("refund reservation", refund_a, refund_b)
    if "refund reservations exceed" not in refund_error:
        raise RuntimeError("refund race failed for an unexpected reason: " + refund_error)
    if scalar("select count(*) from billing.refunds where transaction_id='a3000000-0000-4000-8000-000000000001'") != "1":
        raise RuntimeError("refund race did not leave exactly one reservation")

    # Duplicate delivery of one provider event must be rejected by the unique identity.
    event_a = """
      insert into billing.provider_events
        (provider_code,provider_event_id,payload_digest)
      values ('test_provider','race-event-duplicate',repeat('a',64));
    """
    event_b = """
      insert into billing.provider_events
        (provider_code,provider_event_id,payload_digest)
      values ('test_provider','race-event-duplicate',repeat('a',64));
    """
    event_error = race("provider event identity", event_a, event_b)
    if "duplicate key" not in event_error.lower():
        raise RuntimeError("provider-event race failed for an unexpected reason: " + event_error)
    if scalar("select count(*) from billing.provider_events where provider_code='test_provider' and provider_event_id='race-event-duplicate'") != "1":
        raise RuntimeError("provider-event race did not leave exactly one event")

    # Two successful captures for one order must collide on the partial unique index.
    capture_a = """
      insert into billing.transactions
        (order_id,provider_code,provider_transaction_id,amount_minor,currency,status,verified_at,created_at)
      values ('a2000000-0000-4000-8000-000000000002','test_provider',
              'race-capture-session-a',1000,'XAF','succeeded',now(),now());
      update billing.orders set status='paid', paid_at=now()
       where id='a2000000-0000-4000-8000-000000000002';
    """
    capture_b = """
      insert into billing.transactions
        (order_id,provider_code,provider_transaction_id,amount_minor,currency,status,verified_at,created_at)
      values ('a2000000-0000-4000-8000-000000000002','test_provider',
              'race-capture-session-b',1000,'XAF','succeeded',now(),now());
      update billing.orders set status='paid', paid_at=now()
       where id='a2000000-0000-4000-8000-000000000002';
    """
    capture_error = race("one-capture-per-order", capture_a, capture_b)
    if "duplicate key" not in capture_error.lower():
        raise RuntimeError("capture race failed for an unexpected reason: " + capture_error)
    if scalar("select count(*) from billing.transactions where order_id='a2000000-0000-4000-8000-000000000002' and status in ('succeeded','refunded')") != "1":
        raise RuntimeError("capture race did not leave exactly one successful capture")

    print("PASS: two-session refund reservation race (only one 600/1000 reservation committed)")
    print("PASS: two-session duplicate provider-event race (one event identity committed)")
    print("PASS: two-session successful-capture race (one capture per order)")
    print("All race tests used the disposable PostgreSQL database.")
    
if __name__ == "__main__":
    main()
