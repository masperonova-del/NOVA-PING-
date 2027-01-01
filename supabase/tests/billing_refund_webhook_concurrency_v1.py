#!/usr/bin/env python3
"""Two-session RPE-15 race test for the private refund webhook RPC.

Runs only against the disposable PostgreSQL 17 service in GitHub Actions.
No deployed Supabase project or external payment provider is contacted.
"""
import json
import os
import select
import subprocess
import time
import uuid

DB = os.environ["DATABASE_URL"]
PSQL = ["psql", DB, "-X", "-qAt", "-v", "ON_ERROR_STOP=1"]


def run(sql, app, check=True):
    env = dict(os.environ, PGAPPNAME=app)
    result = subprocess.run(
        PSQL + ["-c", sql], text=True, capture_output=True, env=env, timeout=20
    )
    if check and result.returncode:
        raise RuntimeError(f"{app} failed: {result.stdout}\n{result.stderr}")
    if not check and result.returncode == 0:
        raise RuntimeError(f"{app} unexpectedly succeeded")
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
    raise RuntimeError(f"RPE-15: {app} never blocked on the event identity lock")


def start_first_worker(account_id, event_id, digest, refund_id):
    app = "refund_rpc_rpe15_worker_a"
    env = dict(os.environ, PGAPPNAME=app)
    proc = subprocess.Popen(
        PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE, text=True, bufsize=1, env=env
    )
    sql = (
        "begin;\n"
        "select billing.process_verified_refund_provider_event_v1("
        f"'{account_id}','{event_id}','{digest}','{refund_id}','succeeded');\n"
        "\\echo RPE15_A_RPC_DONE\n"
        "select pg_sleep(3);\n"
        "commit;\n"
    )
    proc.stdin.write(sql)
    proc.stdin.flush()
    proc.stdin.close()

    output = []
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        ready, _, _ = select.select([proc.stdout], [], [], 0.25)
        if not ready:
            if proc.poll() is not None:
                raise RuntimeError("RPE-15: first worker exited before completion marker")
            continue
        line = proc.stdout.readline()
        if not line:
            raise RuntimeError("RPE-15: first worker closed output before marker")
        if line.strip() == "RPE15_A_RPC_DONE":
            return proc, output
        output.append(line)
    proc.kill()
    raise RuntimeError("RPE-15: first worker did not reach the held-transaction marker")


def finish(proc, prefix=None):
    out, err = proc.communicate(timeout=20)
    if proc.returncode:
        raise RuntimeError(f"RPE-15 worker failed: {out}\n{err}")
    return "".join(prefix or []) + out, err


def main():
    user_id = str(uuid.uuid4())
    account_id = str(uuid.uuid4())
    order_id = str(uuid.uuid4())
    transaction_id = str(uuid.uuid4())
    refund_id = str(uuid.uuid4())
    provider_refund_id = "rpe15-refund-" + uuid.uuid4().hex
    event_id = "rpe15-event-" + uuid.uuid4().hex
    digest = "f" * 64

    run(f"""
      insert into auth.users
        (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values
        ('{user_id}','authenticated','authenticated','{user_id}@rpe15.test','',now(),now(),now());

      insert into billing.provider_accounts
        (id,provider_code,environment,account_key,active)
      values
        ('{account_id}','test_provider','test','rpe15-{account_id}',true);

      insert into billing.orders
        (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
         amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
         created_at,expires_at,paid_at)
      select
        '{order_id}','{user_id}',p.id,p.code,p.duration_days,'GA','XAF',1000,'paid',
        'rpe15-order-key-{order_id[:16]}','test_provider','rpe15-order-ref-{order_id[:12]}',
        '{account_id}',now(),now()+interval '30 minutes',now()
      from billing.plans p where p.code='weekly';

      insert into billing.transactions
        (id,order_id,provider_code,provider_account_id,provider_transaction_id,
         amount_minor,currency,status,verified_at,created_at)
      values
        ('{transaction_id}','{order_id}','test_provider','{account_id}',
         'rpe15-tx-{transaction_id[:16]}',1000,'XAF','succeeded',now(),now());

      insert into billing.refunds
        (id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
         status,reason_code,idempotency_key)
      values
        ('{refund_id}','{transaction_id}','{account_id}','{provider_refund_id}',1000,'XAF',
         'pending','rpe15_concurrency','rpe15-refund-key-{refund_id[:16]}');
    """, "refund_rpc_rpe15_seed")

    first, first_prefix = start_first_worker(account_id, event_id, digest, provider_refund_id)

    app_b = "refund_rpc_rpe15_worker_b"
    env_b = dict(os.environ, PGAPPNAME=app_b)
    second = subprocess.Popen(
        PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE, text=True, bufsize=1, env=env_b
    )
    second.stdin.write(
        "begin;\n"
        "select billing.process_verified_refund_provider_event_v1("
        f"'{account_id}','{event_id}','{digest}','{provider_refund_id}','succeeded');\n"
        "commit;\n"
    )
    second.stdin.flush()
    second.stdin.close()

    wait_for_lock(app_b)
    first_out, _ = finish(first, first_prefix)
    second_out, _ = finish(second)

    first_json = next((line.strip() for line in first_out.splitlines()
                       if line.strip().startswith("{")), "")
    second_json = next((line.strip() for line in second_out.splitlines()
                        if line.strip().startswith("{")), "")
    if not first_json or not second_json:
        raise RuntimeError(f"RPE-15: missing worker result: {first_out!r} / {second_out!r}")

    first_result = json.loads(first_json)
    second_result = json.loads(second_json)
    if first_result.get("status") != "processed" or second_result.get("status") != "duplicate":
        raise RuntimeError(
            f"RPE-15: expected processed + duplicate, got {first_result} / {second_result}"
        )

    final_state = scalar(f"""
      select
        (select count(*) from billing.provider_events
          where provider_account_id='{account_id}' and provider_event_id='{event_id}') || ':' ||
        (select status from billing.refunds where id='{refund_id}') || ':' ||
        (select status from billing.transactions where id='{transaction_id}') || ':' ||
        (select status from billing.orders where id='{order_id}')
    """)
    if final_state != "1:succeeded:refunded:refunded":
        raise RuntimeError(f"RPE-15: concurrent duplicate delivery left invalid state: {final_state}")

    print("PASS RPE-15: two independent PostgreSQL sessions raced on one event; one processed, one duplicate")
    print("PASS RPE-15: exactly one event/refund effect; transaction and order reached refunded once")
    print("All RPE-15 workers used the disposable PostgreSQL database.")
    

if __name__ == "__main__":
    main()
