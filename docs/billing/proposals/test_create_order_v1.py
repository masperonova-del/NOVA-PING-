#!/usr/bin/env python3
"""W-01 create-order acceptance tests for disposable PostgreSQL only.

Prerequisites: apply the Billing core, hardening and checkout-session proposal
SQL to a disposable database, then apply
docs/billing/proposals/20270101_create_order_v1.sql.

Never point this suite at production Supabase. It creates synthetic auth users,
catalogue rows and orders. No provider calls or real payments are performed.
"""
import hashlib
import os
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor

import psycopg


DSN = (
    f"host={os.environ.get('PGHOST', 'localhost')} "
    f"port={os.environ.get('PGPORT', '5432')} "
    f"dbname={os.environ.get('PGDATABASE', 'nova_pay_test')} "
    f"user={os.environ.get('PGUSER', 'postgres')} "
    f"password={os.environ.get('PGPASSWORD', 'postgres')}"
)


def connect():
    return psycopg.connect(DSN)


def fingerprint(plan_code):
    # Canonical W-01 v1 bytes: UTF-8, LF separators, fixed field order,
    # lowercase plan code, and a final LF. This is request identity only;
    # it is not an authentication proof.
    canonical = (
        f"nova-pay-order:v1\n"
        f"plan_code={plan_code}\n"
        f"market_code=GA\n"
        f"currency=XAF\n"
    ).encode("utf-8")
    return hashlib.sha256(canonical).hexdigest()


def create_user(conn=None):
    user_id = uuid.uuid4()
    owns_connection = conn is None
    conn = conn or connect()
    try:
        conn.execute(
            """insert into auth.users
               (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
               values (%s,'authenticated','authenticated',%s,'',now(),now(),now())""",
            (user_id, f"{user_id}@w01.test"),
        )
        if owns_connection:
            conn.commit()
    finally:
        if owns_connection:
            conn.close()
    return user_id


def create_catalogue(active=True, add_xof=False, price=True):
    plan_code = f"w01_{uuid.uuid4().hex[:16]}"
    with connect() as conn:
        plan_id = conn.execute(
            """insert into billing.plans(code,duration_days,active)
               values (%s,7,%s) returning id""",
            (plan_code, active),
        ).fetchone()[0]
        if price:
            conn.execute(
                """insert into billing.plan_prices
                   (plan_id,market_code,currency,amount_minor,active,
                    valid_from,valid_until)
                   values (%s,'GA','XAF',1250,true,now()-interval '1 day',null)""",
                (plan_id,),
            )
        if add_xof:
            conn.execute(
                """insert into billing.plan_prices
                   (plan_id,market_code,currency,amount_minor,active,
                    valid_from,valid_until)
                   values (%s,'GA','XOF',999,true,now()-interval '1 day',null)""",
                (plan_id,),
            )
    return plan_code, plan_id


def call_create(user_id, plan_code, idem, digest=None):
    digest = digest or fingerprint(plan_code)
    with connect() as conn:
        return conn.execute(
            """select * from billing.create_order_v1(
                 %s,%s,%s,1::smallint,%s
               )""",
            (user_id, plan_code, idem, digest),
        ).fetchone()


def expect_sqlstate(sqlstate, callback):
    try:
        callback()
    except psycopg.Error as exc:
        assert exc.sqlstate == sqlstate, (
            f"expected SQLSTATE {sqlstate}, got {exc.sqlstate}: {exc}"
        )
    else:
        raise AssertionError(f"expected SQLSTATE {sqlstate}")


def test_new_order_uses_database_snapshot_and_ga_xaf_only():
    user_id = create_user()
    plan_code, _ = create_catalogue(add_xof=True)
    row = call_create(user_id, plan_code, f"w01-create-{uuid.uuid4().hex}")
    order_id, status, market, currency, amount, expires_at, replayed = row
    assert status == "created"
    assert market.strip() == "GA"
    assert currency.strip() == "XAF"
    assert amount == 1250
    assert replayed is False
    assert expires_at is not None
    with connect() as conn:
        stored = conn.execute(
            """select plan_code_snapshot,duration_days_snapshot,market_code,
                      currency,amount_minor,status,request_fingerprint_version,
                      request_fingerprint
                 from billing.orders where id=%s""",
            (order_id,),
        ).fetchone()
    assert stored == (
        plan_code, 7, "GA", "XAF", 1250, "created", 1, fingerprint(plan_code)
    )
    print("PASS W01-01: database-owned plan/price snapshot is GA/XAF and non-terminal")


def test_exact_retry_returns_same_order_after_catalogue_deactivation():
    user_id = create_user()
    plan_code, plan_id = create_catalogue()
    idem = f"w01-retry-{uuid.uuid4().hex}"
    first = call_create(user_id, plan_code, idem)
    with connect() as conn:
        conn.execute("update billing.plans set active=false where id=%s", (plan_id,))
        conn.execute(
            "update billing.plan_prices set active=false where plan_id=%s", (plan_id,)
        )
    second = call_create(user_id, plan_code, idem)
    assert first[0] == second[0]
    assert second[1] == "created"
    assert second[4] == 1250
    assert second[6] is True
    print("PASS W01-02: exact retry replays persisted order and price without catalogue re-resolution")


def test_same_key_different_fingerprint_is_conflict():
    user_id = create_user()
    plan_code, _ = create_catalogue()
    idem = f"w01-conflict-{uuid.uuid4().hex}"
    call_create(user_id, plan_code, idem)
    altered = "0" * 64 if fingerprint(plan_code) != "0" * 64 else "1" * 64
    expect_sqlstate(
        "P1004",
        lambda: call_create(user_id, plan_code, idem, altered),
    )
    print("PASS W01-03: same idempotency key with different semantic fingerprint is rejected")


def test_same_key_different_plan_is_conflict():
    user_id = create_user()
    first_plan, _ = create_catalogue()
    second_plan, _ = create_catalogue()
    idem = f"w01-plan-conflict-{uuid.uuid4().hex}"
    call_create(user_id, first_plan, idem)
    expect_sqlstate(
        "P1004",
        lambda: call_create(user_id, second_plan, idem),
    )
    print("PASS W01-04: idempotency key cannot be reused for another plan")


def test_inactive_plan_and_missing_eligible_price_fail_closed():
    user_id = create_user()
    inactive_plan, _ = create_catalogue(active=False)
    no_price_plan, _ = create_catalogue(price=False)
    expect_sqlstate(
        "P1002",
        lambda: call_create(user_id, inactive_plan, f"w01-inactive-{uuid.uuid4().hex}"),
    )
    expect_sqlstate(
        "P1002",
        lambda: call_create(user_id, no_price_plan, f"w01-no-price-{uuid.uuid4().hex}"),
    )
    print("PASS W01-05: inactive plans and absent eligible GA/XAF prices fail closed")


def test_inactive_and_expired_prices_fail_closed():
    user_id = create_user()
    inactive_plan, inactive_plan_id = create_catalogue(price=False)
    expired_plan, expired_plan_id = create_catalogue(price=False)
    with connect() as conn:
        conn.execute(
            """insert into billing.plan_prices
               (plan_id,market_code,currency,amount_minor,active,valid_from)
               values (%s,'GA','XAF',1250,false,now()-interval '1 day')""",
            (inactive_plan_id,),
        )
        conn.execute(
            """insert into billing.plan_prices
               (plan_id,market_code,currency,amount_minor,active,valid_from,valid_until)
               values (%s,'GA','XAF',1250,true,now()-interval '2 days',now()-interval '1 day')""",
            (expired_plan_id,),
        )
    expect_sqlstate(
        "P1002",
        lambda: call_create(user_id, inactive_plan, f"w01-inactive-price-{uuid.uuid4().hex}"),
    )
    expect_sqlstate(
        "P1002",
        lambda: call_create(user_id, expired_plan, f"w01-expired-price-{uuid.uuid4().hex}"),
    )
    print("PASS W01-06: inactive and expired prices fail closed")


def test_order_creation_has_no_payment_or_entitlement_side_effects():
    user_id = create_user()
    plan_code, _ = create_catalogue()
    idem = f"w01-side-effects-{uuid.uuid4().hex}"
    with connect() as conn:
        before = conn.execute(
            """select
                 (select count(*) from billing.transactions),
                 (select count(*) from billing.provider_events),
                 (select count(*) from billing.subscriptions),
                 (select count(*) from billing.checkout_sessions)"""
        ).fetchone()
    created = call_create(user_id, plan_code, idem)
    with connect() as conn:
        after = conn.execute(
            """select
                 (select count(*) from billing.transactions),
                 (select count(*) from billing.provider_events),
                 (select count(*) from billing.subscriptions),
                 (select count(*) from billing.checkout_sessions)"""
        ).fetchone()
    assert before == after
    assert created[1] == "created"
    print("PASS W01-07: order creation does not create payment, event, subscription or checkout rows")


def test_future_price_is_not_eligible():
    user_id = create_user()
    plan_code, plan_id = create_catalogue(price=False)
    with connect() as conn:
        conn.execute(
            """insert into billing.plan_prices
               (plan_id,market_code,currency,amount_minor,active,valid_from)
               values (%s,'GA','XAF',1250,true,now()+interval '1 day')""",
            (plan_id,),
        )
    expect_sqlstate(
        "P1002",
        lambda: call_create(user_id, plan_code, f"w01-future-{uuid.uuid4().hex}"),
    )
    print("PASS W01-06: future-dated price is not selected")


def test_expired_existing_order_is_replayed_not_replaced():
    user_id = create_user()
    plan_code, plan_id = create_catalogue()
    idem = f"w01-expired-{uuid.uuid4().hex}"
    digest = fingerprint(plan_code)
    with connect() as conn:
        old_id = conn.execute(
            """insert into billing.orders
               (user_id,plan_id,plan_code_snapshot,duration_days_snapshot,
                market_code,currency,amount_minor,status,idempotency_key,
                request_fingerprint_version,request_fingerprint,created_at,expires_at)
               values (%s,%s,%s,7,'GA','XAF',1250,'created',%s,1,%s,
                       now()-interval '2 hours',now()-interval '1 hour')
               returning id""",
            (user_id, plan_id, plan_code, idem, digest),
        ).fetchone()[0]
    replay = call_create(user_id, plan_code, idem)
    assert replay[0] == old_id
    assert replay[1] == "created"
    assert replay[6] is True
    with connect() as conn:
        count = conn.execute(
            "select count(*) from billing.orders where user_id=%s and idempotency_key=%s",
            (user_id, idem),
        ).fetchone()[0]
    assert count == 1
    print("PASS W01-07: expired exact retry returns original order; no replacement is created")


def test_same_idempotency_key_is_scoped_to_user():
    user_a, user_b = create_user(), create_user()
    plan_code, _ = create_catalogue()
    idem = f"w01-users-{uuid.uuid4().hex}"
    first = call_create(user_a, plan_code, idem)
    second = call_create(user_b, plan_code, idem)
    assert first[0] != second[0]
    print("PASS W01-08: idempotency uniqueness is scoped to the authenticated user")


def test_concurrent_exact_retries_create_one_order():
    user_id = create_user()
    plan_code, _ = create_catalogue()
    idem = f"w01-race-{uuid.uuid4().hex}"
    barrier = threading.Barrier(2)

    def worker():
        barrier.wait()
        return call_create(user_id, plan_code, idem)

    with ThreadPoolExecutor(max_workers=2) as pool:
        rows = list(pool.map(lambda _: worker(), range(2)))
    assert rows[0][0] == rows[1][0]
    assert sorted([rows[0][6], rows[1][6]]) == [False, True]
    with connect() as conn:
        count = conn.execute(
            "select count(*) from billing.orders where user_id=%s and idempotency_key=%s",
            (user_id, idem),
        ).fetchone()[0]
    assert count == 1
    print("PASS W01-09: concurrent same-key requests produce one persisted order")


def test_invalid_fingerprint_is_rejected():
    user_id = create_user()
    plan_code, _ = create_catalogue()
    expect_sqlstate(
        "22023",
        lambda: call_create(user_id, plan_code, f"w01-invalid-{uuid.uuid4().hex}", "NOT-A-SHA256"),
    )
    print("PASS W01-10: malformed fingerprint is rejected")


def test_public_rpc_bridge_is_service_role_only_and_callable():
    signature = "public.billing_create_order_v1(uuid,text,text,smallint,text)"
    with connect() as conn:
        privileges = conn.execute(
            """select
                 has_function_privilege('anon', %s, 'EXECUTE'),
                 has_function_privilege('authenticated', %s, 'EXECUTE'),
                 has_function_privilege('service_role', %s, 'EXECUTE')""",
            (signature, signature, signature),
        ).fetchone()
    assert privileges == (False, False, True), privileges

    user_id = create_user()
    plan_code, _ = create_catalogue()
    idem = f"w01-rpc-bridge-{uuid.uuid4().hex}"
    with connect() as conn:
        with conn.transaction():
            conn.execute("set local role service_role")
            row = conn.execute(
                """select * from public.billing_create_order_v1(
                     %s,%s,%s,1::smallint,%s
                   )""",
                (user_id, plan_code, idem, fingerprint(plan_code)),
            ).fetchone()
    assert row[1] == "created"
    assert row[2].strip() == "GA"
    assert row[3].strip() == "XAF"
    assert row[6] is False
    print("PASS W01-12: public RPC bridge is service_role-only and calls the inner routine")


def test_function_is_service_role_only():
    signature = "billing.create_order_v1(uuid,text,text,smallint,text)"
    with connect() as conn:
        privileges = conn.execute(
            """select
                 has_function_privilege('anon', %s, 'EXECUTE'),
                 has_function_privilege('authenticated', %s, 'EXECUTE'),
                 has_function_privilege('service_role', %s, 'EXECUTE')""",
            (signature, signature, signature),
        ).fetchone()
    assert privileges == (False, False, True), privileges
    print("PASS W01-11: create_order_v1 execution is service_role-only")


if __name__ == "__main__":
    tests = (
        test_new_order_uses_database_snapshot_and_ga_xaf_only,
        test_exact_retry_returns_same_order_after_catalogue_deactivation,
        test_same_key_different_fingerprint_is_conflict,
        test_same_key_different_plan_is_conflict,
        test_inactive_plan_and_missing_eligible_price_fail_closed,
        test_future_price_is_not_eligible,
        test_inactive_and_expired_prices_fail_closed,
        test_order_creation_has_no_payment_or_entitlement_side_effects,
        test_expired_existing_order_is_replayed_not_replaced,
        test_same_idempotency_key_is_scoped_to_user,
        test_concurrent_exact_retries_create_one_order,
        test_invalid_fingerprint_is_rejected,
        test_function_is_service_role_only,
        test_public_rpc_bridge_is_service_role_only_and_callable,
    )
    for test in tests:
        test()
    print(f"PASS: all {len(tests)} W-01 create-order acceptance tests")
