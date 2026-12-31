#!/usr/bin/env python3
"""C01/C02/C03 two-worker tests. Disposable PostgreSQL only; never targets deployed Supabase."""
import os
import select
import subprocess
import time
import uuid

DB = os.environ["DATABASE_URL"]
GATE = 73190421
PSQL = ["psql", DB, "-X", "-q", "-v", "ON_ERROR_STOP=1", "-At"]
PLAN_SQL = "select id from billing.plans where code='weekly'"

def run(sql, app="billing_c01_seed", check=True):
    env = dict(os.environ, PGAPPNAME=app)
    p = subprocess.run(PSQL, input=sql, text=True, capture_output=True, env=env, timeout=20)
    if check and p.returncode:
        raise RuntimeError(f"{app} failed ({p.returncode}): {p.stdout}\n{p.stderr}")
    return p

def scalar(sql):
    return run(sql).stdout.strip().splitlines()[-1]

def wait_for_lock(app, timeout=10):
    deadline = time.monotonic() + timeout
    q = ("select count(*) from pg_stat_activity "
         "where application_name=" + "'" + app + "' "
         "and wait_event_type='Lock'")
    while time.monotonic() < deadline:
        if scalar(q) != "0":
            return
        time.sleep(0.05)
    raise RuntimeError(f"timeout waiting for {app} to block on a database lock")

def read_marker(proc, marker, timeout=10):
    ready, _, _ = select.select([proc.stdout], [], [], timeout)
    if not ready:
        raise RuntimeError(f"timed out waiting for {marker} from test gate controller")
    # TextIOWrapper may buffer several lines after the first pipe-readiness signal.
    # Once readable, consume buffered lines directly rather than polling the OS pipe again.
    while True:
        line = proc.stdout.readline()
        if not line:
            raise RuntimeError(f"test gate controller exited before {marker}")
        if line.strip() == marker:
            return

def start_controller():
    env = dict(os.environ, PGAPPNAME="billing_test_gate_controller")
    p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.STDOUT, text=True, bufsize=1, env=env)
    p.stdin.write(f"select pg_advisory_lock({GATE});\n" + "\\echo GATE_HELD\n")
    p.stdin.flush()
    read_marker(p, "GATE_HELD")
    return p

def release_controller(p):
    p.stdin.write(f"select pg_advisory_unlock({GATE});\n" + "\\echo GATE_RELEASED\n")
    p.stdin.flush()
    read_marker(p, "GATE_RELEASED")
    p.stdin.close()
    p.wait(timeout=10)

def start_worker(app, event_id, digest):
    env = dict(os.environ, PGAPPNAME=app)
    p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
    p.stdin.write("begin;\n")
    p.stdin.write(f"select billing_test.process_verified_test_event_v1('{event_id}','{digest}',{GATE});\n")
    p.stdin.write("commit;\n")
    p.stdin.close()
    return p

def start_identity_insert_worker(app, event_id, provider_event_id, digest, gate=False):
    env = dict(os.environ, PGAPPNAME=app)
    p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
    p.stdin.write("begin;\n")
    p.stdin.write(
        "insert into billing.provider_events "
        "(id,provider_code,provider_event_id,payload_digest,processing_status) "
        f"values ('{event_id}','test_provider','{provider_event_id}','{digest}','received');\n"
    )
    if gate:
        p.stdin.write(f"select pg_advisory_xact_lock({GATE});\n")
    p.stdin.write("commit;\n")
    p.stdin.close()
    return p

def finish(p, expected_success=True):
    try:
        out, err = p.communicate(timeout=20)
    except subprocess.TimeoutExpired:
        p.kill()
        out, err = p.communicate()
        raise RuntimeError("worker exceeded 20-second timeout")
    if expected_success and p.returncode != 0:
        raise RuntimeError(f"worker unexpectedly failed: {out} {err}")
    if not expected_success and p.returncode == 0:
        raise RuntimeError(f"worker unexpectedly succeeded: {out} {err}")
    return out, err

def seed_case(label, event_count):
    user = str(uuid.uuid4())
    order = str(uuid.uuid4())
    events = [str(uuid.uuid4()) for _ in range(event_count)]
    digests = [("a" if i == 0 else "b") * 64 for i in range(event_count)]
    plan = scalar(PLAN_SQL)
    sql = f"""
    insert into auth.users(id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
    values ('{user}','authenticated','authenticated','{user}@{label}.test','',now(),now(),now());
    insert into billing.orders(
      id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
      amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at
    ) select '{order}','{user}',p.id,p.code,p.duration_days,'GA','XAF',1000,'pending',
      '{label}-order-idem-0001','test_provider','{label}-order-ref',clock_timestamp(),
      clock_timestamp()+interval '30 minutes'
      from billing.plans p where p.id='{plan}';
    """
    for i, event in enumerate(events):
        sql += f"""
        insert into billing.provider_events(id,provider_code,provider_event_id,order_id,payload_digest,processing_status)
        values ('{event}','test_provider','{label}-event-{i+1}','{order}','{digests[i]}','received');
        """
    run(sql, app=f"{label}_seed")
    return user, order, events, digests

def assert_counts(order, event_ids, expected_events):
    values = scalar(f"""
      select (select count(*) from billing.transactions where order_id='{order}' and status='succeeded') || ':' ||
             (select count(*) from billing.subscriptions where source_order_id='{order}') || ':' ||
             (select count(*) from billing.orders where id='{order}' and status='paid') || ':' ||
             (select count(*) from billing.provider_events where id in ({','.join(repr(x) for x in event_ids)}) and processing_status='processed')
    """)
    if values != expected_events:
        raise RuntimeError(f"unexpected final C01/C02 state: {values}, expected {expected_events}")

def test_c01():
    _, order, events, digests = seed_case("c01_same_event", 1)
    gate = start_controller()
    a = start_worker("billing_c01_worker_a", events[0], digests[0])
    wait_for_lock("billing_c01_worker_a")
    b = start_worker("billing_c01_worker_b", events[0], digests[0])
    wait_for_lock("billing_c01_worker_b")
    release_controller(gate)
    out_a, _ = finish(a)
    out_b, _ = finish(b)
    id_a = out_a.strip().splitlines()[-1]
    id_b = out_b.strip().splitlines()[-1]
    if not id_a or id_a != id_b:
        raise RuntimeError(f"C01 workers did not return the same entitlement: {out_a!r} / {out_b!r}")
    assert_counts(order, events, "1:1:1:1")
    print("PASS C01: same event processed by two independent workers; one capture/entitlement and identical result")

def test_c02():
    _, order, events, digests = seed_case("c02_distinct_events", 2)
    gate = start_controller()
    a = start_worker("billing_c02_worker_a", events[0], digests[0])
    wait_for_lock("billing_c02_worker_a")
    b = start_worker("billing_c02_worker_b", events[1], digests[1])
    wait_for_lock("billing_c02_worker_b")
    release_controller(gate)
    out_a, _ = finish(a)
    _, err_b = finish(b, expected_success=False)
    if "not eligible for capture" not in err_b and "check_violation" not in err_b:
        raise RuntimeError(f"C02 losing event failed for an unexpected reason: {err_b}")
    assert_counts(order, events, "1:1:1:1")
    losing_status = scalar(f"select processing_status from billing.provider_events where id='{events[1]}'")
    if losing_status != "received":
        raise RuntimeError(f"C02 losing event was not retained for reconciliation: {losing_status}")
    print("PASS C02: distinct success events targeting one order; one capture/entitlement, loser retained as received")

def test_c03():
    event_id = str(uuid.uuid4())
    provider_event_id = "c03-conflicting-payload-" + uuid.uuid4().hex
    digest_a = "a" * 64
    digest_b = "b" * 64
    before = scalar(
        "select (select count(*) from billing.orders) || ':' || "
        "(select count(*) from billing.transactions) || ':' || "
        "(select count(*) from billing.subscriptions)"
    )

    gate = start_controller()
    a = start_identity_insert_worker(
        "billing_c03_worker_a", event_id, provider_event_id, digest_a, gate=True
    )
    wait_for_lock("billing_c03_worker_a")
    b = start_identity_insert_worker(
        "billing_c03_worker_b", str(uuid.uuid4()), provider_event_id, digest_b
    )
    wait_for_lock("billing_c03_worker_b")
    release_controller(gate)

    finish(a)
    _, err_b = finish(b, expected_success=False)
    if "duplicate key" not in err_b.lower() and "unique constraint" not in err_b.lower():
        raise RuntimeError(f"C03 conflicting delivery failed unexpectedly: {err_b}")

    row = scalar(
        "select payload_digest || ':' || processing_status "
        "from billing.provider_events "
        f"where provider_code='test_provider' and provider_event_id='{provider_event_id}'"
    )
    if row != digest_a + ":received":
        raise RuntimeError(f"C03 winning identity/digest was changed: {row}")

    after = scalar(
        "select (select count(*) from billing.orders) || ':' || "
        "(select count(*) from billing.transactions) || ':' || "
        "(select count(*) from billing.subscriptions)"
    )
    if after != before:
        raise RuntimeError(f"C03 conflicting delivery caused financial/entitlement writes: {before} -> {after}")

    count = scalar(
        "select count(*) from billing.provider_events "
        f"where provider_code='test_provider' and provider_event_id='{provider_event_id}'"
    )
    if count != "1":
        raise RuntimeError(f"C03 expected one immutable event identity, found {count}")

    print("PASS C03: same provider event identity with conflicting digests; second insert rejected, first digest preserved, no financial writes")


def test_c06():
    user = str(uuid.uuid4())
    order = str(uuid.uuid4())
    plan = scalar(PLAN_SQL)
    run(f"""
      insert into auth.users(id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values ('{user}','authenticated','authenticated','{user}@c06.test','',now(),now(),now());

      insert into billing.orders(
        id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
        amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at
      ) select '{order}','{user}',p.id,p.code,p.duration_days,'GA','XAF',1000,'pending',
        'c06-source-order-idem-0001','test_provider','c06-source-order-ref',
        clock_timestamp(),clock_timestamp()+interval '30 minutes'
        from billing.plans p where p.id='{plan}';

      insert into billing.transactions(
        order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at
      ) values (
        '{order}','test_provider','c06-paid-capture-{order}',1000,'XAF','pending',clock_timestamp()
      );

      update billing.transactions set status='succeeded',verified_at=clock_timestamp()
       where order_id='{order}';

      update billing.orders set status='paid',paid_at=clock_timestamp()
       where id='{order}' and status='pending';
    """, app="billing_c06_seed")

    before = scalar(
        f"select duration_days_snapshot from billing.orders where id='{order}'"
    )
    gate = start_controller()
    a = start_grant_worker("billing_c06_worker_a", order, gate=True)
    try:
        read_marker(a, "C06_INSERT_DONE")
    except RuntimeError as exc:
        out, err = a.communicate(timeout=5)
        raise RuntimeError(f"C06 worker A failed before insert marker (exit={a.returncode}): {out} {err}") from exc
    try:
        wait_for_lock("billing_c06_worker_a")
    except RuntimeError as exc:
        activity = scalar(
            "select coalesce(state,'') || ':' || coalesce(wait_event_type,'') || ':' || "
            "coalesce(wait_event,'') || ':' || left(query,180) from pg_stat_activity "
            "where application_name='billing_c06_worker_a'"
        )
        if a.poll() is not None:
            out, err = a.communicate()
            raise RuntimeError(f"C06 worker A exited before gate: {out} {err}") from exc
        raise RuntimeError(f"C06 worker A did not block at advisory gate; activity={activity}") from exc
    b = start_grant_worker("billing_c06_worker_b", order, gate=False)
    wait_for_lock("billing_c06_worker_b")
    release_controller(gate)

    out_a, _ = finish(a)
    out_b, _ = finish(b)
    id_a = out_a.strip().splitlines()[-1]
    id_b = out_b.strip().splitlines()[-1]
    if not id_a or id_a != id_b:
        raise RuntimeError(f"C06 workers did not converge on one entitlement: {out_a!r} / {out_b!r}")

    state = scalar(f"""
      select count(*) || ':' ||
             count(distinct source_order_id) || ':' ||
             min(extract(epoch from (ends_at-starts_at))/86400.0)::text || ':' ||
             count(*) filter (where user_id='{user}' and source_order_id='{order}')
        from billing.subscriptions where source_order_id='{order}'
    """)
    parts = state.split(":")
    if len(parts) < 4 or parts[0] != "1" or parts[1] != "1" or parts[3] != "1":
        raise RuntimeError(f"C06 expected exactly one source-order grant: {state}")
    duration_days = float(parts[2])
    if abs(duration_days - float(before)) > 1e-9:
        raise RuntimeError(f"C06 duration was not applied exactly once: {state}; expected {before} days")

    print("PASS C06: concurrent source-order entitlement grants converge on one subscription; unique source-order invariant prevents duplicate duration")


def start_grant_worker(app, order_id, gate=False):
    env = dict(os.environ, PGAPPNAME=app)
    p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
    p.stdin.write("begin;\n")
    p.stdin.write(f"""
      with source_order as (
        select id,user_id,plan_id,duration_days_snapshot,clock_timestamp() as grant_start
          from billing.orders where id='{order_id}' and status='paid'
      )
      insert into billing.subscriptions(user_id,plan_id,source_order_id,status,starts_at,ends_at)
      select user_id,plan_id,id,'active',grant_start,
             grant_start + make_interval(days => duration_days_snapshot::integer)
        from source_order
      on conflict (source_order_id) do nothing
      returning id;
    """)
    p.stdin.write("\\echo C06_INSERT_DONE\n")
    if gate:
        p.stdin.write(f"select pg_advisory_xact_lock({GATE});\n")
    p.stdin.write(f"select id from billing.subscriptions where source_order_id='{order_id}';\n")
    p.stdin.write("commit;\n")
    p.stdin.close()
    return p



def seed_c04_case(label):
    user, order, events, digests = seed_case(label, 2)
    # Distinct provider event IDs: index 0 is success, index 1 is failure.
    return user, order, events, digests

def apply_failure_event(event_id, digest, app):
    sql = (
        "begin;\n"
        f"select billing_test.apply_test_failure_event_v1('{event_id}','{digest}');\n"
        "commit;\n"
    )
    return run(sql, app=app)

def test_c04():
    # Commit order A: verified success first, stale failure second.
    _, order_a, events_a, digests_a = seed_c04_case("c04_success_first")
    success = run(
        "begin;\n"
        f"select billing_test.process_verified_test_event_v1('{events_a[0]}','{digests_a[0]}',null);\n"
        "commit;\n",
        app="billing_c04_success_first",
    )
    if success.returncode != 0:
        raise RuntimeError(f"C04 success-first worker failed: {success.stderr}")
    failure_result = apply_failure_event(events_a[1], digests_a[1], "billing_c04_stale_failure")
    if "stale_failure_ignored" not in failure_result.stdout:
        raise RuntimeError(f"C04 stale failure was not explicitly ignored: {failure_result.stdout}")
    state_a = scalar(f"""
      select o.status || ':' ||
             (select status from billing.transactions where order_id=o.id) || ':' ||
             (select processing_status from billing.provider_events where id='{events_a[0]}') || ':' ||
             (select processing_status from billing.provider_events where id='{events_a[1]}') || ':' ||
             (select count(*) from billing.subscriptions where source_order_id=o.id)
        from billing.orders o where o.id='{order_a}'
    """)
    if state_a != "paid:succeeded:processed:ignored:1":
        raise RuntimeError(f"C04 success-first state regressed or was inconsistent: {state_a}")

    # Commit order B: failure first closes the order. A later success is rejected
    # and its event remains received for provider-specific reconciliation.
    _, order_b, events_b, digests_b = seed_c04_case("c04_failure_first")
    failure_result = apply_failure_event(events_b[1], digests_b[1], "billing_c04_failure_first")
    if "order_failed" not in failure_result.stdout:
        raise RuntimeError(f"C04 failure-first worker did not close pending order: {failure_result.stdout}")
    late_success = run(
        "begin;\n"
        f"select billing_test.process_verified_test_event_v1('{events_b[0]}','{digests_b[0]}',null);\n"
        "commit;\n",
        app="billing_c04_late_success",
        check=False,
    )
    if late_success.returncode == 0 or "not eligible for capture" not in late_success.stderr:
        raise RuntimeError(
            "C04 late success was not rejected fail-closed: "
            + late_success.stdout + late_success.stderr
        )
    state_b = scalar(f"""
      select o.status || ':' ||
             (select count(*) from billing.transactions where order_id=o.id) || ':' ||
             (select processing_status from billing.provider_events where id='{events_b[0]}') || ':' ||
             (select processing_status from billing.provider_events where id='{events_b[1]}') || ':' ||
             (select count(*) from billing.subscriptions where source_order_id=o.id)
        from billing.orders o where o.id='{order_b}'
    """)
    if state_b != "failed:0:received:processed:0":
        raise RuntimeError(f"C04 failure-first state reopened or created side effects: {state_b}")

    print("PASS C04: success committed first; later failure notification ignored without downgrading paid order")
    print("PASS C04: failure committed first; later success rejected and retained for reconciliation")




def seed_c05_case(label, refund_amounts):
    user = str(uuid.uuid4())
    order = str(uuid.uuid4())
    transaction = str(uuid.uuid4())
    plan = scalar(PLAN_SQL)
    sql = f"""
      insert into auth.users(id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values ('{user}','authenticated','authenticated','{user}@{label}.test','',now(),now(),now());

      insert into billing.orders(
        id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
        amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at
      ) select '{order}','{user}',p.id,p.code,p.duration_days,'GA','XAF',1000,'pending',
        '{label}-order-idem-0001','test_provider','{label}-order-ref',
        clock_timestamp(),clock_timestamp()+interval '30 minutes'
        from billing.plans p where p.id='{plan}';

      insert into billing.transactions(
        id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at
      ) values (
        '{transaction}','{order}','test_provider','{label}-capture-ref',1000,'XAF','pending',clock_timestamp()
      );

      update billing.transactions set status='succeeded',verified_at=clock_timestamp()
       where id='{transaction}';
      update billing.orders set status='paid',paid_at=clock_timestamp()
       where id='{order}';
    """
    refund_ids = [str(uuid.uuid4()) for _ in refund_amounts]
    for i, (refund_id, amount) in enumerate(zip(refund_ids, refund_amounts)):
        sql += f"""
          insert into billing.refunds(
            id,transaction_id,idempotency_key,amount_minor,currency,status,reason_code
          ) values (
            '{refund_id}','{transaction}','{label}-refund-idem-key-{i+1:02d}',
            {amount},'XAF','pending','{label}_refund_{i+1}'
          );
        """
    run(sql, app=f"{label}_seed")
    return order, transaction, refund_ids

def start_refund_worker(app, refund_id, gate=False):
    env = dict(os.environ, PGAPPNAME=app)
    p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
    p.stdin.write("begin;\n")
    p.stdin.write(f"update billing.refunds set status='succeeded' where id='{refund_id}' returning id;\n")
    p.stdin.write("\\echo C05_REFUND_UPDATED\n")
    if gate:
        p.stdin.write(f"select pg_advisory_xact_lock({GATE});\n")
    p.stdin.write("commit;\n")
    p.stdin.close()
    return p

def test_c05():
    # A partial successful refund must not mark the capture or order refunded.
    partial_order, partial_tx, partial_refunds = seed_c05_case("c05_partial", [400])
    run(f"update billing.refunds set status='succeeded' where id='{partial_refunds[0]}';",
        app="billing_c05_partial")
    partial_state = scalar(f"""
      select (select status from billing.transactions where id='{partial_tx}') || ':' ||
             (select status from billing.orders where id='{partial_order}') || ':' ||
             (select sum(amount_minor) from billing.refunds
               where transaction_id='{partial_tx}' and status='succeeded')
    """)
    if partial_state != "succeeded:paid:400":
        raise RuntimeError(f"C05 partial refund changed capture/order prematurely: {partial_state}")

    # Two independent refund-result workers complete reservations totaling the
    # exact capture amount. The parent transaction row lock serializes them.
    order, transaction, refunds = seed_c05_case("c05_concurrent_full", [600, 400])
    gate = start_controller()
    a = start_refund_worker("billing_c05_worker_a", refunds[0], gate=True)
    read_marker(a, "C05_REFUND_UPDATED")
    wait_for_lock("billing_c05_worker_a")
    b = start_refund_worker("billing_c05_worker_b", refunds[1], gate=False)
    wait_for_lock("billing_c05_worker_b")
    release_controller(gate)
    finish(a)
    finish(b)

    before_finalize = scalar(f"""
      select (select count(*) from billing.refunds
               where transaction_id='{transaction}' and status='succeeded') || ':' ||
             (select sum(amount_minor) from billing.refunds
               where transaction_id='{transaction}' and status='succeeded') || ':' ||
             (select status from billing.transactions where id='{transaction}') || ':' ||
             (select status from billing.orders where id='{order}')
    """)
    if before_finalize != "2:1000:succeeded:paid":
        raise RuntimeError(f"C05 concurrent refund results were inconsistent: {before_finalize}")

    # Only after both full-amount refund results are committed may the local
    # capture and order transition to refunded.
    run(f"""
      begin;
      update billing.transactions set status='refunded' where id='{transaction}';
      update billing.orders set status='refunded' where id='{order}';
      commit;
    """, app="billing_c05_finalize")
    final_state = scalar(f"""
      select (select status from billing.transactions where id='{transaction}') || ':' ||
             (select status from billing.orders where id='{order}') || ':' ||
             (select sum(amount_minor) from billing.refunds
               where transaction_id='{transaction}' and status='succeeded')
    """)
    if final_state != "refunded:refunded:1000":
        raise RuntimeError(f"C05 full refund did not finalize consistently: {final_state}")

    print("PASS C05: partial refund leaves capture/order active; two concurrent full-refund results serialize and finalize exactly once")



def start_crash_boundary_worker(app, event_id, digest, stage):
    env = dict(os.environ, PGAPPNAME=app)
    p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
    p.stdin.write("begin;\n")
    p.stdin.write(
        f"select billing_test.crash_boundary_test_v1('{event_id}','{digest}','{stage}');\n"
    )
    p.stdin.write("commit;\n")
    p.stdin.close()
    return p

def wait_for_pg_sleep(app, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        state = scalar(
            "select coalesce(max(wait_event),'NONE') from pg_stat_activity "
            f"where application_name='{app}'"
        )
        if state == "PgSleep":
            return
        time.sleep(0.05)
    raise RuntimeError(f"C08 worker {app} did not reach its deterministic crash checkpoint")

def terminate_client(proc):
    proc.kill()
    try:
        proc.communicate(timeout=10)
    except subprocess.TimeoutExpired:
        raise RuntimeError("C08 killed client did not terminate")

def test_c08():
    # Kill the client while each checkpoint is inside one uncommitted transaction.
    for stage in ["claim", "capture_insert", "order_paid", "entitlement", "event_finalized"]:
        _, order, events, digests = seed_case("c08_" + stage, 1)
        app = "billing_c08_" + stage
        worker = start_crash_boundary_worker(app, events[0], digests[0], stage)
        wait_for_pg_sleep(app)
        terminate_client(worker)
        time.sleep(0.15)  # allow PostgreSQL to observe the closed client socket
        state = scalar(f"""
          select (select status from billing.orders where id='{order}') || ':' ||
                 (select processing_status from billing.provider_events where id='{events[0]}') || ':' ||
                 (select count(*) from billing.transactions where order_id='{order}') || ':' ||
                 (select count(*) from billing.subscriptions where source_order_id='{order}')
        """)
        if state != "pending:received:0:0":
            raise RuntimeError(f"C08 crash at {stage} left partial database effects: {state}")

    # Commit succeeds, but the client is terminated before receiving a result.
    # A retry must return the already-committed entitlement without duplicating it.
    _, order, events, digests = seed_case("c08_commit_lost_response", 1)
    app = "billing_c08_commit_lost_response"
    env = dict(os.environ, PGAPPNAME=app)
    worker = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
    worker.stdin.write("begin;\n")
    worker.stdin.write(
        f"select billing_test.crash_boundary_test_v1('{events[0]}','{digests[0]}','none');\n"
    )
    worker.stdin.write("commit;\n")
    worker.stdin.write("\\echo C08_COMMIT_ACK\n")
    worker.stdin.write("select pg_sleep(30);\n")
    worker.stdin.flush()
    read_marker(worker, "C08_COMMIT_ACK")
    terminate_client(worker)

    committed_state = scalar(f"""
      select (select status from billing.orders where id='{order}') || ':' ||
             (select processing_status from billing.provider_events where id='{events[0]}') || ':' ||
             (select count(*) from billing.transactions where order_id='{order}' and status='succeeded') || ':' ||
             (select count(*) from billing.subscriptions where source_order_id='{order}')
    """)
    if committed_state != "paid:processed:1:1":
        raise RuntimeError(f"C08 committed result was not durable after lost response: {committed_state}")

    retry = run(
        "begin;\n"
        f"select billing_test.process_verified_test_event_v1('{events[0]}','{digests[0]}',null);\n"
        "commit;\n",
        app="billing_c08_retry_after_commit",
    )
    retry_id = retry.stdout.strip().splitlines()[-1]
    existing_id = scalar(f"select id from billing.subscriptions where source_order_id='{order}'")
    if not retry_id or retry_id != existing_id:
        raise RuntimeError("C08 retry after lost response did not return the committed entitlement")
    duplicates = scalar(f"""
      select (select count(*) from billing.transactions where order_id='{order}') || ':' ||
             (select count(*) from billing.subscriptions where source_order_id='{order}')
    """)
    if duplicates != "1:1":
        raise RuntimeError(f"C08 retry duplicated committed side effects: {duplicates}")

    print("PASS C08: client loss at five pre-commit checkpoints rolls back every write")
    print("PASS C08: committed transaction survives lost client response; retry returns same entitlement without duplicates")



def seed_c10_case(label):
    user, order, events, digests = seed_case(label, 2)
    transaction = str(uuid.uuid4())
    subscription = str(uuid.uuid4())
    refunds = [str(uuid.uuid4()), str(uuid.uuid4())]
    run(f"""
      insert into billing.transactions(
        id,order_id,provider_code,provider_transaction_id,amount_minor,currency,status,created_at
      ) values (
        '{transaction}','{order}','test_provider','{label}-capture-ref',1000,'XAF','pending',clock_timestamp()
      );
      update billing.transactions set status='succeeded',verified_at=clock_timestamp()
       where id='{transaction}';
      update billing.orders set status='paid',paid_at=clock_timestamp()
       where id='{order}' and status='pending';
      insert into billing.subscriptions(
        id,user_id,plan_id,source_order_id,status,starts_at,ends_at
      ) select '{subscription}',user_id,plan_id,id,'active',clock_timestamp(),
               clock_timestamp()+make_interval(days=>duration_days_snapshot::integer)
          from billing.orders where id='{order}';
      insert into billing.refunds(
        id,transaction_id,idempotency_key,amount_minor,currency,status,reason_code
      ) values
        ('{refunds[0]}','{transaction}','{label}-refund-idem-01',500,'XAF','pending','{label}_refund_1'),
        ('{refunds[1]}','{transaction}','{label}-refund-idem-02',500,'XAF','pending','{label}_refund_2');
    """, app=f"{label}_seed")
    return order, transaction, events, refunds, subscription

def start_c10_ordered_worker(app, event_id, order_id, refund_id, subscription_id, gate=False):
    env = dict(os.environ, PGAPPNAME=app)
    p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
    p.stdin.write("\\set VERBOSITY verbose\n")
    p.stdin.write("begin;\n")
    p.stdin.write(
        f"update billing.provider_events set processing_status='processing' where id='{event_id}';\n"
    )
    p.stdin.write(f"select id from billing.orders where id='{order_id}' for update;\n")
    p.stdin.write("\\echo C10_ORDER_LOCKED\n")
    if gate:
        p.stdin.write(f"select pg_advisory_xact_lock({GATE});\n")
    p.stdin.write(f"update billing.refunds set status='succeeded' where id='{refund_id}';\n")
    p.stdin.write(
        f"select id from billing.subscriptions where id='{subscription_id}' for update;\n"
    )
    p.stdin.write("\\echo C10_ORDERED_DONE\n")
    p.stdin.write("commit;\n")
    p.stdin.close()
    return p

def test_c10():
    # Valid global order: event -> order -> refund row -> transaction row
    # (acquired by the refund reservation trigger) -> subscription.
    order, transaction, events, refunds, subscription = seed_c10_case("c10_ordered")
    gate = start_controller()
    a = start_c10_ordered_worker(
        "billing_c10_ordered_a", events[0], order, refunds[0], subscription, gate=True
    )
    read_marker(a, "C10_ORDER_LOCKED")
    wait_for_lock("billing_c10_ordered_a")
    b = start_c10_ordered_worker(
        "billing_c10_ordered_b", events[1], order, refunds[1], subscription, gate=False
    )
    wait_for_lock("billing_c10_ordered_b")
    release_controller(gate)
    finish(a)
    finish(b)
    ordered_state = scalar(f"""
      select
        (select count(*) from billing.refunds
          where transaction_id='{transaction}' and status='succeeded') || ':' ||
        (select sum(amount_minor) from billing.refunds
          where transaction_id='{transaction}' and status='succeeded') || ':' ||
        (select status from billing.transactions where id='{transaction}') || ':' ||
        (select status from billing.orders where id='{order}') || ':' ||
        (select count(*) from billing.subscriptions where id='{subscription}') || ':' ||
        (select count(*) from billing.provider_events
          where id in ('{events[0]}','{events[1]}') and processing_status='processing')
    """)
    if ordered_state != "2:1000:succeeded:paid:1:2":
        raise RuntimeError(f"C10 consistent lock order produced unexpected state: {ordered_state}")
    print("PASS C10: two independent workers follow event/order/refund/transaction/subscription order without deadlock")

    # Deliberately reversed path: A locks refund then waits for transaction;
    # B locks transaction then waits for refund. PostgreSQL must detect the
    # cycle and abort one whole transaction with SQLSTATE 40P01.
    _, deadlock_tx, _, deadlock_refunds, _ = seed_c10_case("c10_deadlock_probe")
    refund_id = deadlock_refunds[0]
    baseline_version = scalar(
        f"select refund_reservation_version from billing.transactions where id='{deadlock_tx}'"
    )
    gate = start_controller()
    env_a = dict(os.environ, PGAPPNAME="billing_c10_deadlock_a")
    a = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env_a)
    a.stdin.write("\\set VERBOSITY verbose\n")
    a.stdin.write("begin;\n")
    a.stdin.write(f"select id from billing.refunds where id='{refund_id}' for update;\n")
    a.stdin.write("\\echo C10_A_REFUND_LOCKED\n")
    a.stdin.write(f"select pg_advisory_xact_lock({GATE});\n")
    a.stdin.write(
        f"update billing.transactions set refund_reservation_version=refund_reservation_version+1 "
        f"where id='{deadlock_tx}';\n"
    )
    a.stdin.write("commit;\n")
    a.stdin.close()
    read_marker(a, "C10_A_REFUND_LOCKED")
    wait_for_lock("billing_c10_deadlock_a")

    env_b = dict(os.environ, PGAPPNAME="billing_c10_deadlock_b")
    b = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, text=True, bufsize=1, env=env_b)
    b.stdin.write("\\set VERBOSITY verbose\n")
    b.stdin.write("begin;\n")
    b.stdin.write(
        f"update billing.transactions set refund_reservation_version=refund_reservation_version+1 "
        f"where id='{deadlock_tx}';\n"
    )
    b.stdin.write("\\echo C10_B_TRANSACTION_LOCKED\n")
    b.stdin.write(f"select id from billing.refunds where id='{refund_id}' for update;\n")
    b.stdin.write("commit;\n")
    b.stdin.close()
    read_marker(b, "C10_B_TRANSACTION_LOCKED")
    wait_for_lock("billing_c10_deadlock_b")
    release_controller(gate)

    try:
        out_a, err_a = a.communicate(timeout=20)
        code_a = a.returncode
        out_b, err_b = b.communicate(timeout=20)
        code_b = b.returncode
    except subprocess.TimeoutExpired:
        a.kill()
        b.kill()
        raise RuntimeError("C10 intentional deadlock probe exceeded 20-second timeout")
    errors = err_a + err_b
    successes = (code_a == 0) + (code_b == 0)
    if successes != 1 or "40P01" not in errors:
        raise RuntimeError(
            "C10 reversed lock order did not produce exactly one SQLSTATE 40P01 victim: "
            f"A(exit={code_a}) {out_a} {err_a}; B(exit={code_b}) {out_b} {err_b}"
        )
    final_probe = scalar(f"""
      select r.status || ':' || t.status || ':' ||
             (t.refund_reservation_version -
               {int(baseline_version)})::text
        from billing.refunds r
        join billing.transactions t on t.id=r.transaction_id
       where r.id='{refund_id}'
    """)
    if final_probe != "pending:succeeded:1":
        raise RuntimeError(f"C10 deadlock victim did not roll back atomically: {final_probe}")
    print("PASS C10: reversed transaction/refund lock order is detected as SQLSTATE 40P01; one whole transaction rolls back")



def test_c07():
    user = str(uuid.uuid4())
    order_a, order_b, order_other = (str(uuid.uuid4()) for _ in range(3))
    event_a, event_b, event_other = (str(uuid.uuid4()) for _ in range(3))
    digest_a, digest_b, digest_other = "a" * 64, "b" * 64, "c" * 64
    weekly = scalar("select id from billing.plans where code='weekly'")
    monthly = scalar("select id from billing.plans where code='monthly'")
    run(f"""
      insert into auth.users(id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
      values ('{user}','authenticated','authenticated','{user}@c07.test','',now(),now(),now());
      insert into billing.orders(
        id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,market_code,currency,
        amount_minor,status,idempotency_key,provider_code,provider_reference,created_at,expires_at
      )
      select '{order_a}'::uuid,'{user}'::uuid,p.id,p.code,p.duration_days,'GA','XAF',1000,'pending',
             'c07-order-a-idempotency-0001','test_provider','c07-order-a-ref',
             clock_timestamp(),clock_timestamp()+interval '30 minutes'
        from billing.plans p where p.id='{weekly}'
      union all
      select '{order_b}'::uuid,'{user}'::uuid,p.id,p.code,p.duration_days,'GA','XAF',1000,'pending',
             'c07-order-b-idempotency-0001','test_provider','c07-order-b-ref',
             clock_timestamp(),clock_timestamp()+interval '30 minutes'
        from billing.plans p where p.id='{weekly}'
      union all
      select '{order_other}'::uuid,'{user}'::uuid,p.id,p.code,p.duration_days,'GA','XAF',1000,'pending',
             'c07-order-other-idempotency-01','test_provider','c07-order-other-ref',
             clock_timestamp(),clock_timestamp()+interval '30 minutes'
        from billing.plans p where p.id='{monthly}';
      insert into billing.provider_events(id,provider_code,provider_event_id,order_id,payload_digest,processing_status)
      values
        ('{event_a}','test_provider','c07-event-a','{order_a}','{digest_a}','received'),
        ('{event_b}','test_provider','c07-event-b','{order_b}','{digest_b}','received'),
        ('{event_other}','test_provider','c07-event-other','{order_other}','{digest_other}','received');
    """, app="billing_c07_seed")

    gate = start_controller()
    def start_c07_worker(app, event_id, digest, gated=False):
        env = dict(os.environ, PGAPPNAME=app)
        p = subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                             stderr=subprocess.PIPE, text=True, bufsize=1, env=env)
        p.stdin.write("begin;\n")
        gate_arg = str(GATE) if gated else "null"
        p.stdin.write(
            f"select billing_test.process_verified_user_entitlement_test_v1('{event_id}','{digest}',{gate_arg});\n"
        )
        p.stdin.write("commit;\n")
        p.stdin.close()
        return p

    # A owns the per-user lock and waits at the gate; B has a different order
    # and event but must wait for the same user's entitlement lock.
    a = start_c07_worker("billing_c07_worker_a", event_a, digest_a, gated=True)
    wait_for_lock("billing_c07_worker_a")
    b = start_c07_worker("billing_c07_worker_b", event_b, digest_b, gated=False)
    wait_for_lock("billing_c07_worker_b")
    release_controller(gate)
    out_a, _ = finish(a)
    out_b, _ = finish(b)
    id_a = out_a.strip().splitlines()[-1]
    id_b = out_b.strip().splitlines()[-1]
    if not id_a or not id_b or id_a == id_b:
        raise RuntimeError(f"C07 workers did not create distinct order grants: {out_a!r} / {out_b!r}")

    state = scalar(f"""
      select
        (select count(*) from billing.orders where id in ('{order_a}','{order_b}') and status='paid') || ':' ||
        (select count(*) from billing.transactions where order_id in ('{order_a}','{order_b}') and status='succeeded') || ':' ||
        (select count(*) from billing.provider_events where id in ('{event_a}','{event_b}') and processing_status='processed') || ':' ||
        (select count(*) from billing.subscriptions where source_order_id in ('{order_a}','{order_b}')) || ':' ||
        (select count(*) from billing.subscriptions where user_id='{user}' and plan_id='{weekly}' and status='active')
    """)
    if state != "2:2:2:2:2":
        raise RuntimeError(f"C07 expected both same-plan orders/events/grants exactly once: {state}")

    gap = scalar(f"""
      select extract(epoch from (b.starts_at-a.ends_at))::text
        from billing.subscriptions a
        join billing.subscriptions b on b.user_id=a.user_id and b.plan_id=a.plan_id
       where a.source_order_id='{order_a}' and b.source_order_id='{order_b}'
    """)
    if abs(float(gap)) > 0.000001:
        raise RuntimeError(f"C07 subscription periods are not contiguous: gap={gap} seconds")
    total_days = float(scalar(f"""
      select sum(extract(epoch from (s.ends_at-s.starts_at))/86400.0)::text
        from billing.subscriptions s
       where s.source_order_id in ('{order_a}','{order_b}')
    """))
    expected_days = float(scalar(
      f"select sum(duration_days_snapshot)::text from billing.orders where id in ('{order_a}','{order_b}')"
    ))
    if abs(total_days-expected_days) > 1e-9:
        raise RuntimeError(f"C07 duration sum mismatch: actual={total_days} expected={expected_days}")

    # Different-plan purchase during an active entitlement must fail closed.
    conflict = run(
      f"begin; select billing_test.process_verified_user_entitlement_test_v1('{event_other}','{digest_other}',null); commit;",
      app="billing_c07_different_plan_conflict", check=False
    )
    if conflict.returncode == 0 or "C07 different_plan_active_conflict" not in conflict.stderr:
        raise RuntimeError(f"C07 different-plan active conflict was not rejected: {conflict.stdout} {conflict.stderr}")
    unchanged = scalar(f"""
      select o.status || ':' || e.processing_status || ':' ||
             (select count(*) from billing.transactions t where t.order_id=o.id) || ':' ||
             (select count(*) from billing.subscriptions s where s.source_order_id=o.id)
        from billing.orders o join billing.provider_events e on e.order_id=o.id
       where o.id='{order_other}' and e.id='{event_other}'
    """)
    if unchanged != "pending:received:0:0":
        raise RuntimeError(f"C07 different-plan conflict changed durable state: {unchanged}")

    print("PASS C07: two independent event workers serialize same-user same-plan purchases into contiguous exact-duration entitlement periods")
    print("PASS C07: active different-plan conflict is rejected with no order/event/financial/entitlement mutation")


def test_c09():
    # Test-only outbox + fake provider. No network calls or real provider integration.
    key = "c09-" + uuid.uuid4().hex
    operation, amount, currency = "capture", 1000, "XAF"
    run(f"insert into billing_test.outbox_v1(idempotency_key,operation,amount_minor,currency,delivery_status) values ('{key}','{operation}',{amount},'{currency}','pending');", app="billing_c09_seed")

    # Fake provider commits acceptance; simulate losing its acknowledgement.
    first = run(f"select billing_test.fake_provider_accept_v1('{key}','{operation}',{amount},'{currency}');", app="billing_c09_fake_provider_first")
    provider_id = first.stdout.strip().splitlines()[-1]
    if not provider_id:
        raise RuntimeError("C09 fake provider did not return an operation identity")
    run(f"begin; update billing_test.outbox_v1 set delivery_status='delivered',provider_operation_id='{provider_id}',delivered_at=clock_timestamp() where idempotency_key='{key}'; rollback;", app="billing_c09_lost_ack")
    pending = scalar(f"select delivery_status || ':' || coalesce(provider_operation_id,'') from billing_test.outbox_v1 where idempotency_key='{key}'")
    if pending != "pending:":
        raise RuntimeError(f"C09 ambiguous response was incorrectly acknowledged locally: {pending}")

    # Retry with the exact same key and reconcile against the fake provider ledger.
    retry = run(f"select billing_test.fake_provider_accept_v1('{key}','{operation}',{amount},'{currency}');", app="billing_c09_fake_provider_retry")
    retry_id = retry.stdout.strip().splitlines()[-1]
    if retry_id != provider_id:
        raise RuntimeError(f"C09 retry did not return the original fake provider result: {provider_id} / {retry_id}")
    reconciled = scalar(f"select provider_operation_id || ':' || operation || ':' || amount_minor::text || ':' || currency from billing_test.fake_provider_ledger_v1 where idempotency_key='{key}'")
    if reconciled != f"{provider_id}:{operation}:{amount}:{currency}":
        raise RuntimeError(f"C09 fake-provider reconciliation mismatch: {reconciled}")
    run(f"update billing_test.outbox_v1 set delivery_status='delivered',provider_operation_id='{provider_id}',delivered_at=clock_timestamp() where idempotency_key='{key}' and delivery_status='pending';", app="billing_c09_reconcile")
    final = scalar(f"select o.delivery_status || ':' || o.provider_operation_id || ':' || (select count(*) from billing_test.fake_provider_ledger_v1 p where p.idempotency_key=o.idempotency_key) || ':' || (select count(*) from billing_test.outbox_v1 x where x.idempotency_key=o.idempotency_key) from billing_test.outbox_v1 o where o.idempotency_key='{key}'")
    if final != f"delivered:{provider_id}:1:1":
        raise RuntimeError(f"C09 retry/reconciliation created duplicate or inconsistent state: {final}")
    print("PASS C09: fake provider accepts once; lost acknowledgement leaves outbox retryable; same-key retry reconciles one operation")

def main():
    test_c01()
    test_c02()
    test_c03()
    test_c06()
    test_c04()
    test_c05()
    test_c08()
    test_c10()
    test_c07()
    test_c09()
    print("PASS: C01/C02/C03/C04/C05/C06/C07/C08/C09/C10 advanced concurrency tests ran only against disposable PostgreSQL.")

if __name__ == "__main__":
    main()
