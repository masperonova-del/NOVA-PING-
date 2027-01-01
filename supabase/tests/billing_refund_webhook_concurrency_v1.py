#!/usr/bin/env python3
"""Two-session RPE-15 races for the private refund webhook RPC.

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
GATE = 73190421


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


def wait_for_lock(app, proc=None, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        count = scalar(
            "select count(*) from pg_stat_activity "
            f"where application_name='{app}' and wait_event_type='Lock'"
        )
        if count != "0":
            return
        if proc is not None and proc.poll() is not None:
            out, err = proc.communicate()
            raise RuntimeError(f"RPE-15: {app} exited before lock wait: {out} {err}")
        time.sleep(0.05)
    details = scalar(
        "select coalesce(state,'') || ':' || coalesce(wait_event_type,'') || ':' || "
        "coalesce(wait_event,'') || ':' || left(query,180) "
        f"from pg_stat_activity where application_name='{app}'"
    )
    controller_locks = scalar(
        "select count(*) from pg_locks l join pg_stat_activity a on a.pid=l.pid "
        "where a.application_name='refund_rpc_rpe15_gate_controller' "
        "and l.locktype='advisory' and l.granted"
    )
    raise RuntimeError(
        f"RPE-15: {app} never blocked; activity={details!r}; controller_locks={controller_locks}"
    )


def seed_case(label, refund_amounts):
    user_id = str(uuid.uuid4())
    account_id = str(uuid.uuid4())
    order_id = str(uuid.uuid4())
    transaction_id = str(uuid.uuid4())
    account_key = f"{label}-{uuid.uuid4().hex}"
    provider_order = f"{label}-order-{uuid.uuid4().hex[:12]}"
    provider_tx = f"{label}-tx-{uuid.uuid4().hex[:12]}"
    refunds = []
    for amount in refund_amounts:
        refunds.append({
            "id": str(uuid.uuid4()),
            "provider_refund_id": f"{label}-refund-{uuid.uuid4().hex}",
            "amount": amount,
            "event_id": f"{label}-event-{uuid.uuid4().hex}",
            "digest": uuid.uuid4().hex * 2,
        })

    sql = f"""
      insert into auth.users
        (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values
        ('{user_id}','authenticated','authenticated','{user_id}@rpe15.test','',now(),now(),now());

      insert into billing.provider_accounts
        (id,provider_code,environment,account_key,active)
      values
        ('{account_id}','test_provider','test','{account_key}',true);

      insert into billing.orders
        (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
         amount_minor,status,idempotency_key,provider_code,provider_reference,provider_account_id,
         created_at,expires_at,paid_at)
      select
        '{order_id}','{user_id}',p.id,p.code,p.duration_days,'GA','XAF',
        {sum(refund_amounts)},'paid','{label}-order-key-{uuid.uuid4().hex[:18]}',
        'test_provider','{provider_order}','{account_id}',
        now(),now()+interval '30 minutes',now()
      from billing.plans p where p.code='weekly';

      insert into billing.transactions
        (id,order_id,provider_code,provider_account_id,provider_transaction_id,
         amount_minor,currency,status,verified_at,created_at)
      values
        ('{transaction_id}','{order_id}','test_provider','{account_id}',
         '{provider_tx}',{sum(refund_amounts)},'XAF','succeeded',now(),now());
    """
    for index, refund in enumerate(refunds):
        sql += f"""
        insert into billing.refunds
          (id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,
           status,reason_code,idempotency_key)
        values
          ('{refund["id"]}','{transaction_id}','{account_id}','{refund["provider_refund_id"]}',
           {refund["amount"]},'XAF','pending','rpe15_concurrency',
           '{label}-refund-key-{index}-{uuid.uuid4().hex[:18]}');
        """
    run(sql, f"{label}_seed")
    return {
        "account_id": account_id,
        "order_id": order_id,
        "transaction_id": transaction_id,
        "refunds": refunds,
    }


def read_marker(proc, marker, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        ready, _, _ = select.select([proc.stdout], [], [], 0.25)
        if not ready:
            if proc.poll() is not None:
                raise RuntimeError(f"controller exited before {marker}")
            continue
        line = proc.stdout.readline()
        if not line:
            raise RuntimeError(f"controller closed output before {marker}")
        if line.strip() == marker:
            return
    raise RuntimeError(f"timeout waiting for {marker}")


def start_controller():
    env = dict(os.environ, PGAPPNAME="refund_rpc_rpe15_gate_controller")
    proc = subprocess.Popen(
        PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT, text=True, bufsize=1, env=env
    )
    proc.stdin.write(f"select pg_advisory_lock({GATE});\n\\echo RPE15_GATE_HELD\n")
    proc.stdin.flush()
    read_marker(proc, "RPE15_GATE_HELD")
    held = scalar(
        "select count(*) from pg_locks l join pg_stat_activity a on a.pid=l.pid "
        "where a.application_name='refund_rpc_rpe15_gate_controller' "
        "and l.locktype='advisory' and l.granted"
    )
    if held != "1":
        raise RuntimeError(f"RPE-15: controller did not retain its advisory gate: {held}")
    return proc


def release_controller(proc):
    proc.stdin.write(f"select pg_advisory_unlock({GATE});\n\\echo RPE15_GATE_RELEASED\n")
    proc.stdin.flush()
    read_marker(proc, "RPE15_GATE_RELEASED")
    proc.stdin.close()
    proc.wait(timeout=10)


def start_first_worker(app, account_id, event_id, digest, provider_refund_id):
    env = dict(os.environ, PGAPPNAME=app)
    proc = subprocess.Popen(
        PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE, text=True, bufsize=1, env=env
    )
    sql = (
        "begin;\\n"
        "select billing.process_verified_refund_provider_event_v1("
        f"'{account_id}','{event_id}','{digest}','{provider_refund_id}','succeeded');\\n"
        f"select pg_advisory_xact_lock({GATE});\\n"
        "commit;\\n"
    )
    proc.stdin.write(sql)
    proc.stdin.flush()
    proc.stdin.close()
    return proc


def start_second_worker(app, account_id, event_id, digest, provider_refund_id):
    env = dict(os.environ, PGAPPNAME=app)
    proc = subprocess.Popen(
        PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE, text=True, bufsize=1, env=env
    )
    proc.stdin.write(
        "begin;\n"
        "select billing.process_verified_refund_provider_event_v1("
        f"'{account_id}','{event_id}','{digest}','{provider_refund_id}','succeeded');\n"
        "commit;\n"
    )
    proc.stdin.flush()
    proc.stdin.close()
    return proc


def finish(proc, prefix=None):
    out, err = proc.communicate(timeout=20)
    if proc.returncode:
        raise RuntimeError(f"RPE-15 worker failed: {out}\n{err}")
    return "".join(prefix or []) + out, err


def result_json(output):
    line = next((line.strip() for line in output.splitlines()
                 if line.strip().startswith("{")), "")
    if not line:
        raise RuntimeError(f"RPE-15: missing JSON RPC result in {output!r}")
    return json.loads(line)


def race_pair(label, case, first_refund, second_refund, same_event):
    first_event = first_refund["event_id"]
    first_digest = first_refund["digest"]
    second_event = first_event if same_event else second_refund["event_id"]
    second_digest = first_digest if same_event else second_refund["digest"]

    gate = start_controller()
    first = start_first_worker(
        f"{label}_worker_a", case["account_id"], first_event, first_digest,
        first_refund["provider_refund_id"]
    )
    wait_for_lock(f"{label}_worker_a", first)
    second = start_second_worker(
        f"{label}_worker_b", case["account_id"], second_event, second_digest,
        first_refund["provider_refund_id"] if same_event else second_refund["provider_refund_id"]
    )

    wait_for_lock(f"{label}_worker_b", second)
    release_controller(gate)
    first_out, _ = finish(first)
    second_out, _ = finish(second)
    return result_json(first_out), result_json(second_out)


def main():
    # Distinct concurrent refund events for the same capture. The reservation
    # trigger admits 600+400 exactly; the order lock serializes both workers.
    competing = seed_case("rpe15_competing", [600, 400])
    first, second = race_pair(
        "rpe15_competing", competing,
        competing["refunds"][0], competing["refunds"][1], False
    )
    if first.get("status") != "processed" or second.get("status") != "processed":
        raise RuntimeError(f"RPE-15 competing events did not both process: {first} / {second}")

    state = scalar(f"""
      select
        (select count(*) from billing.provider_events
          where provider_account_id='{competing["account_id"]}'
            and processing_status='processed') || ':' ||
        (select count(*) from billing.refunds
          where transaction_id='{competing["transaction_id"]}' and status='succeeded') || ':' ||
        (select coalesce(sum(amount_minor),0) from billing.refunds
          where transaction_id='{competing["transaction_id"]}' and status='succeeded') || ':' ||
        (select status from billing.transactions where id='{competing["transaction_id"]}') || ':' ||
        (select status from billing.orders where id='{competing["order_id"]}')
    """)
    if state != "2:2:1000:refunded:refunded":
        raise RuntimeError(f"RPE-15 competing refund race left invalid state: {state}")

    # Same event identity delivered concurrently: one worker processes it, the
    # other waits on the account/event unique identity and returns duplicate.
    duplicate_case = seed_case("rpe15_duplicate", [500])
    first, second = race_pair(
        "rpe15_duplicate", duplicate_case,
        duplicate_case["refunds"][0], duplicate_case["refunds"][0], True
    )
    if first.get("status") != "processed" or second.get("status") != "duplicate":
        raise RuntimeError(f"RPE-15 duplicate event race was not idempotent: {first} / {second}")

    duplicate_state = scalar(f"""
      select
        (select count(*) from billing.provider_events
          where provider_account_id='{duplicate_case["account_id"]}'
            and provider_event_id='{duplicate_case["refunds"][0]["event_id"]}') || ':' ||
        (select status from billing.refunds where id='{duplicate_case["refunds"][0]["id"]}') || ':' ||
        (select status from billing.transactions where id='{duplicate_case["transaction_id"]}') || ':' ||
        (select status from billing.orders where id='{duplicate_case["order_id"]}')
    """)
    if duplicate_state != "1:succeeded:refunded:refunded":
        raise RuntimeError(f"RPE-15 duplicate event race left invalid state: {duplicate_state}")

    print("PASS RPE-15: two independent sessions processed concurrent 600+400 refunds; final total exactly 1,000")
    print("PASS RPE-15: concurrent duplicate delivery returned processed + duplicate with one financial effect")
    print("All RPE-15 workers used the disposable PostgreSQL database.")


if __name__ == "__main__":
    main()
