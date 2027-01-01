#!/usr/bin/env python3
"""Two-session RPE-15 competing-refund race for the private webhook RPC.

Runs only against disposable PostgreSQL 17 in GitHub Actions. No deployed
Supabase project or external payment provider is contacted.
"""
import json
import os
import select
import subprocess
import time
import uuid

DB = os.environ["DATABASE_URL"]
PSQL = ["psql", DB, "-X", "-qAt", "-v", "ON_ERROR_STOP=1"]


def run(sql, app):
    env = dict(os.environ, PGAPPNAME=app)
    result = subprocess.run(
        PSQL + ["-c", sql], text=True, capture_output=True, env=env, timeout=20
    )
    if result.returncode:
        raise RuntimeError(f"{app} failed: {result.stdout}\n{result.stderr}")
    return result


def scalar(sql):
    return run(sql, "refund_rpc_rpe15_probe").stdout.strip().splitlines()[-1]


def wait_for_lock(app, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        count = scalar(
            "select count(*) from pg_stat_activity "
            f"where application_name='{app}' and wait_event_type='Lock'"
        )
        if count != "0":
            return
        time.sleep(0.05)
    raise RuntimeError(f"RPE-15: {app} never waited on the order/refund lock")


def seed_case():
    user_id = str(uuid.uuid4())
    account_id = str(uuid.uuid4())
    order_id = str(uuid.uuid4())
    transaction_id = str(uuid.uuid4())
    refund_600 = str(uuid.uuid4())
    refund_400 = str(uuid.uuid4())
    suffix = uuid.uuid4().hex

    run(f"""
      insert into auth.users
        (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values
        ('{user_id}','authenticated','authenticated','{user_id}@rpe15.test','',now(),now(),now());

      insert into billing.provider_accounts
        (id,provider_code,environment,account_key,active)
      values
        ('{account_id}','test_provider','test','rpe15-{suffix}',true);

      insert into billing.orders
        (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
         amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
         created_at,expires_at,paid_at)
      select
        '{order_id}','{user_id}',p.id,p.code,p.duration_days,'GA','XAF',1000,'paid',
        'rpe15-order-key-{suffix[:20]}','test_provider','rpe15-order-ref-{suffix[:16]}',
        '{account_id}',now(),now()+interval '30 minutes',now()
      from billing.plans p where p.code='weekly';

      insert into billing.transactions
        (id,order_id,provider_code,provider_account_id,provider_transaction_id,
         amount_minor,currency,status,verified_at,created_at)
      values
        ('{transaction_id}','{order_id}','test_provider','{account_id}',
         'rpe15-tx-{suffix[:20]}',1000,'XAF','succeeded',now(),now());

      insert into billing.refunds
        (id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
         status,reason_code,idempotency_key)
      values
        ('{refund_600}','{transaction_id}','{account_id}','rpe15-refund-600-{suffix[:10]}',
         600,'XAF','pending','rpe15_concurrency','rpe15-refund-key-a-{suffix[:16]}'),
        ('{refund_400}','{transaction_id}','{account_id}','rpe15-refund-400-{suffix[:10]}',
         400,'XAF','pending','rpe15_concurrency','rpe15-refund-key-b-{suffix[:16]}');
    """, "refund_rpc_rpe15_seed")

    return {
        "account_id": account_id,
        "order_id": order_id,
        "transaction_id": transaction_id,
        "refund_600": refund_600,
        "refund_400": refund_400,
        "provider_refund_600": f"rpe15-refund-600-{suffix[:10]}",
        "provider_refund_400": f"rpe15-refund-400-{suffix[:10]}",
        "event_600": f"rpe15-event-600-{suffix[:10]}",
        "event_400": f"rpe15-event-400-{suffix[:10]}",
        "digest_600": "a" * 64,
        "digest_400": "b" * 64,
    }


def start_first_worker(case):
    app = "refund_rpc_rpe15_worker_a"
    env = dict(os.environ, PGAPPNAME=app)
    proc = subprocess.Popen(
        PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE, text=True, bufsize=1, env=env
    )
    proc.stdin.write(
        "begin;\n"
        "select billing.process_verified_refund_provider_event_v1("
        f"'{case['account_id']}','{case['event_600']}','{case['digest_600']}',"
        f"'{case['provider_refund_600']}','succeeded');\n"
        "\\echo RPE15_A_RPC_DONE\n"
        "select pg_sleep(5);\n"
        "commit;\n"
    )
    proc.stdin.flush()
    proc.stdin.close()

    prefix = []
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        ready, _, _ = select.select([proc.stdout], [], [], 0.25)
        if not ready:
            if proc.poll() is not None:
                out, err = proc.communicate()
                raise RuntimeError(f"RPE-15 first worker exited: {out} {err}")
            continue
        line = proc.stdout.readline()
        if not line:
            raise RuntimeError("RPE-15 first worker closed output before marker")
        if line.strip() == "RPE15_A_RPC_DONE":
            return proc, prefix
        prefix.append(line)
    proc.kill()
    raise RuntimeError("RPE-15 first worker did not reach its held-transaction marker")


def start_second_worker(case):
    app = "refund_rpc_rpe15_worker_b"
    env = dict(os.environ, PGAPPNAME=app)
    proc = subprocess.Popen(
        PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE, text=True, bufsize=1, env=env
    )
    proc.stdin.write(
        "begin;\n"
        "select billing.process_verified_refund_provider_event_v1("
        f"'{case['account_id']}','{case['event_400']}','{case['digest_400']}',"
        f"'{case['provider_refund_400']}','succeeded');\n"
        "commit;\n"
    )
    proc.stdin.flush()
    proc.stdin.close()
    return proc


def finish(proc, prefix=None):
    out, err = proc.communicate(timeout=20)
    if proc.returncode:
        raise RuntimeError(f"RPE-15 worker failed: {out}\n{err}")
    return "".join(prefix or []) + out


def parse_result(output):
    line = next((line.strip() for line in output.splitlines()
                 if line.strip().startswith("{")), "")
    if not line:
        raise RuntimeError(f"RPE-15: missing RPC JSON result: {output!r}")
    return json.loads(line)


def main():
    case = seed_case()
    first, prefix = start_first_worker(case)
    second = start_second_worker(case)
    wait_for_lock("refund_rpc_rpe15_worker_b")

    first_result = parse_result(finish(first, prefix))
    second_result = parse_result(finish(second))
    if first_result.get("status") != "processed" or second_result.get("status") != "processed":
        raise RuntimeError(f"RPE-15: both distinct refund events should process: {first_result} / {second_result}")

    final_state = scalar(f"""
      select
        (select count(*) from billing.provider_events
          where provider_account_id='{case["account_id"]}' and processing_status='processed') || ':' ||
        (select count(*) from billing.refunds
          where transaction_id='{case["transaction_id"]}' and status='succeeded') || ':' ||
        (select coalesce(sum(amount_minor),0) from billing.refunds
          where transaction_id='{case["transaction_id"]}' and status='succeeded') || ':' ||
        (select status from billing.transactions where id='{case["transaction_id"]}') || ':' ||
        (select status from billing.orders where id='{case["order_id"]}')
    """)
    if final_state != "2:2:1000:refunded:refunded":
        raise RuntimeError(f"RPE-15: concurrent refunds left invalid state: {final_state}")

    print("PASS RPE-15: two independent sessions raced 600+400 successful refunds on one 1,000 capture")
    print("PASS RPE-15: order locking serialized both events; final successful total is exactly 1,000")
    print("All RPE-15 workers used the disposable PostgreSQL database.")


if __name__ == "__main__":
    main()
