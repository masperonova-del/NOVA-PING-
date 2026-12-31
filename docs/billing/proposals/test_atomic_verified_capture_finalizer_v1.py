#!/usr/bin/env python3
"""Disposable PostgreSQL independent-connection tests for NOVA PAY finalizer v1.

Synthetic fixtures only. Never point this test at production Supabase.
"""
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
PROVIDER = "test_provider"
ACCOUNT = "merchant_sandbox_01"


def connect():
    return psycopg.connect(DSN)


def fixture_capture(user_id=None):
    user_id = user_id or uuid.uuid4()
    order_id = uuid.uuid4()
    idem = f"finalizer-test-{uuid.uuid4().hex}"
    session_id = uuid.uuid4()
    event_id = uuid.uuid4()
    receipt_id = uuid.uuid4()
    transaction_id = uuid.uuid4()
    capture_id = uuid.uuid4()
    digest = uuid.uuid4().hex * 2
    provider_tx_id = f"provider-tx-{uuid.uuid4().hex}"
    provider_capture_id = f"provider-capture-{uuid.uuid4().hex}"

    with connect() as conn:
        with conn.transaction():
            if not conn.execute(
                "select exists(select 1 from auth.users where id=%s)", (user_id,)
            ).fetchone()[0]:
                conn.execute(
                    """insert into auth.users
                       (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
                       values (%s,'authenticated','authenticated',%s,'',now(),now(),now())""",
                    (user_id, f"{user_id}@finalizer.test"),
                )
            plan_id = conn.execute(
                "select id from billing.plans where code='weekly'"
            ).fetchone()[0]
            conn.execute(
                """insert into billing.orders
                   (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,
                    market_code,currency,amount_minor,status,idempotency_key,
                    provider_code,provider_reference,request_fingerprint_version,
                    request_fingerprint,provider_account_key,provider_environment,
                    created_at,expires_at)
                   values (%s,%s,%s,'weekly',7,'GA','XAF',1000,'pending',%s,
                           %s,%s,1,%s,%s,'sandbox',now(),now()+interval '30 minutes')""",
                (order_id, user_id, plan_id, idem, PROVIDER,
                 f"merchant-ref-{uuid.uuid4().hex}", uuid.uuid4().hex * 2, ACCOUNT),
            )
            provider_session_reference = f"provider-session-{uuid.uuid4().hex}"
            conn.execute(
                """insert into billing.checkout_sessions
                   (id,order_id,provider_code,provider_account_key,provider_environment,
                    attempt_number,provider_idempotency_key,status)
                   values (%s,%s,%s,%s,'sandbox',1,%s,'creating')""",
                (session_id, order_id, PROVIDER, ACCOUNT,
                 f"provider-idem-{uuid.uuid4().hex}"),
            )
            conn.execute(
                """update billing.checkout_sessions
                      set provider_session_reference=%s,status='ready'
                    where id=%s""",
                (provider_session_reference, session_id),
            )
            conn.execute(
                """insert into billing.provider_events
                   (id,provider_code,provider_event_id,order_id,checkout_session_id,
                    provider_account_key,provider_environment,payload_digest,processing_status)
                   values (%s,%s,%s,%s,%s,%s,'sandbox',%s,'received')""",
                (event_id, PROVIDER, f"event-{uuid.uuid4().hex}", order_id,
                 session_id, ACCOUNT, digest),
            )
            conn.execute(
                """insert into billing.provider_event_verifications
                   (id,provider_event_row_id,provider_code,provider_account_key,
                    provider_environment,verifier_name,verifier_version,
                    authentication_scheme,raw_body_sha256,verified_at)
                   values (%s,%s,%s,%s,'sandbox','fixture_verifier','1.0.0',
                           'fixture-only-auth-proof',%s,now())""",
                (receipt_id, event_id, PROVIDER, ACCOUNT, digest),
            )
            conn.execute(
                """insert into billing.transactions
                   (id,order_id,checkout_session_id,provider_code,provider_account_key,
                    provider_environment,provider_transaction_id,amount_minor,currency,status)
                   values (%s,%s,%s,%s,%s,'sandbox',%s,1000,'XAF','pending')""",
                (transaction_id, order_id, session_id, PROVIDER, ACCOUNT, provider_tx_id),
            )
            conn.execute(
                "update billing.transactions set status='succeeded',verified_at=now() where id=%s",
                (transaction_id,),
            )
            conn.execute(
                """insert into billing.payment_capture_evidence
                   (id,order_id,checkout_session_id,provider_event_row_id,
                    verification_receipt_id,transaction_id,provider_code,
                    provider_account_key,provider_environment,provider_transaction_id,
                    provider_capture_id,captured_amount_minor,currency,
                    normalized_capture_status,adapter_name,adapter_version,
                    normalization_rule_version)
                   values (%s,%s,%s,%s,%s,%s,%s,%s,'sandbox',%s,%s,1000,'XAF',
                           'succeeded','fixture_adapter','1.0.0','capture-normalization-v1')""",
                (capture_id, order_id, session_id, event_id, receipt_id,
                 transaction_id, PROVIDER, ACCOUNT, provider_tx_id, provider_capture_id),
            )

    return {
        "user": user_id,
        "order": order_id,
        "session": session_id,
        "event": event_id,
        "receipt": receipt_id,
        "transaction": transaction_id,
        "capture": capture_id,
    }


def finalize(ids):
    with connect() as conn:
        with conn.transaction():
            row = conn.execute(
                """select finalization_id,outcome
                     from billing.finalize_verified_capture_v1(%s,%s,%s,%s,%s,%s)""",
                (ids["order"], ids["session"], ids["event"], ids["receipt"],
                 ids["transaction"], ids["capture"]),
            ).fetchone()
            return row


def counts(order_id):
    with connect() as conn:
        return conn.execute(
            """select
                 (select count(*) from billing.payment_finalizations where order_id=%s),
                 (select count(*) from billing.subscriptions where source_order_id=%s),
                 (select status from billing.orders where id=%s),
                 (select status from billing.checkout_sessions where order_id=%s)""",
            (order_id, order_id, order_id, order_id),
        ).fetchone()


def test_fin01_exact_success_and_fin02_retry():
    ids = fixture_capture()
    first = finalize(ids)
    second = finalize(ids)
    assert first[0] == second[0], (first, second)
    assert first[1] == "finalized", first
    assert second[1] == "already_finalized", second
    finalizations, entitlements, order_state, session_state = counts(ids["order"])
    assert (finalizations, entitlements, order_state, session_state) == (
        1, 1, "paid", "completed"
    )
    print("PASS FIN-01 exact evidence finalizes atomically")
    print("PASS FIN-02 exact retry returns same finalization without duplicate entitlement")


def test_fin03_two_independent_workers():
    ids = fixture_capture()
    barrier = threading.Barrier(2)

    def worker():
        barrier.wait(timeout=10)
        return finalize(ids)

    with ThreadPoolExecutor(max_workers=2) as pool:
        left = pool.submit(worker)
        right = pool.submit(worker)
        results = [left.result(timeout=30), right.result(timeout=30)]

    assert results[0][0] == results[1][0], results
    assert sorted(result[1] for result in results) == [
        "already_finalized", "finalized"
    ], results
    assert counts(ids["order"]) == (1, 1, "paid", "completed")
    print("PASS FIN-03 two independent connections produce one finalization and one entitlement")


def test_fin04_wrong_capture_fails_closed():
    ids = fixture_capture()
    bad = dict(ids)
    bad["capture"] = uuid.uuid4()
    try:
        finalize(bad)
    except psycopg.Error as exc:
        assert exc.sqlstate == "23503", (exc.sqlstate, str(exc))
    else:
        raise AssertionError("wrong capture evidence unexpectedly finalized")
    assert counts(ids["order"]) == (0, 0, "pending", "ready")
    print("PASS FIN-04 missing/wrong capture identity fails without partial writes")


# FIN-14 rollback fault injection runs in the same disposable PostgreSQL transaction boundary.
def test_fin14_failure_rolls_back_every_write():
    ids = fixture_capture()
    trigger_name = f"test_fail_finalizer_{uuid.uuid4().hex}"

    with connect() as conn:
        with conn.transaction():
            conn.execute(
                """
                create or replace function billing.test_reject_finalizer_insert_v1()
                returns trigger
                language plpgsql
                as $fin14$
                begin
                    if new.finalizer_name = 'verified_capture_finalizer' then
                        raise exception 'injected finalization failure'
                            using errcode = 'P0001';
                    end if;
                    return new;
                end;
                $fin14$
                """
            )
            conn.execute(
                f"create trigger {trigger_name} before insert "
                "on billing.payment_finalizations "
                "for each row execute function billing.test_reject_finalizer_insert_v1()"
            )

    try:
        try:
            finalize(ids)
        except psycopg.Error as exc:
            assert exc.sqlstate == "P0001", (exc.sqlstate, str(exc))
        else:
            raise AssertionError("injected finalization failure did not abort finalizer")
    finally:
        with connect() as conn:
            with conn.transaction():
                conn.execute(
                    f"drop trigger if exists {trigger_name} on billing.payment_finalizations"
                )
                conn.execute(
                    "drop function if exists billing.test_reject_finalizer_insert_v1()"
                )

    state = counts(ids["order"])
    assert state == (0, 0, "pending", "ready"), state
    print("PASS FIN-14 injected failure rolls back order, entitlement, finalization and session")


def test_fin15_two_orders_same_user_serialize_entitlements():
    first_ids = fixture_capture()
    second_ids = fixture_capture(user_id=first_ids["user"])
    barrier = threading.Barrier(2)

    def worker(ids):
        barrier.wait(timeout=10)
        return finalize(ids)

    with ThreadPoolExecutor(max_workers=2) as pool:
        left = pool.submit(worker, first_ids)
        right = pool.submit(worker, second_ids)
        results = [left.result(timeout=30), right.result(timeout=30)]

    assert sorted(result[1] for result in results) == ["finalized", "finalized"], results
    assert counts(first_ids["order"]) == (1, 1, "paid", "completed")
    assert counts(second_ids["order"]) == (1, 1, "paid", "completed")

    with connect() as conn:
        rows = conn.execute(
            """select starts_at, ends_at
                 from billing.subscriptions
                where user_id=%s
                order by starts_at, ends_at""",
            (first_ids["user"],),
        ).fetchall()

    assert len(rows) == 2, rows
    assert rows[0][1] <= rows[1][0], rows
    assert rows[0][0] < rows[0][1] and rows[1][0] < rows[1][1], rows
    print("PASS FIN-15 two concurrent orders for one user serialize into non-overlapping same-plan grants")


def test_fin13_client_roles_cannot_execute():
    with connect() as conn:
        privileges = conn.execute(
            """select
                 has_function_privilege('anon',
                   'billing.finalize_verified_capture_v1(uuid,uuid,uuid,uuid,uuid,uuid)','EXECUTE'),
                 has_function_privilege('authenticated',
                   'billing.finalize_verified_capture_v1(uuid,uuid,uuid,uuid,uuid,uuid)','EXECUTE'),
                 has_function_privilege('service_role',
                   'billing.finalize_verified_capture_v1(uuid,uuid,uuid,uuid,uuid,uuid)','EXECUTE')"""
        ).fetchone()
    assert privileges == (False, False, True), privileges
    print("PASS FIN-13 finalizer execution is service_role-only")

def test_fin16_service_role_cannot_insert_finalization_directly():
    with connect() as conn:
        privileges = conn.execute(
            """select
                 has_table_privilege('anon','billing.payment_finalizations','INSERT'),
                 has_table_privilege('authenticated','billing.payment_finalizations','INSERT'),
                 has_table_privilege('service_role','billing.payment_finalizations','INSERT'),
                 has_table_privilege('service_role','billing.payment_finalizations','SELECT')"""
        ).fetchone()
    assert privileges == (False, False, False, True), privileges
    print("PASS FIN-16 service_role can read but cannot bypass the atomic finalizer with direct INSERT")


if __name__ == "__main__":
    test_fin01_exact_success_and_fin02_retry()
    test_fin03_two_independent_workers()
    test_fin04_wrong_capture_fails_closed()
    test_fin14_failure_rolls_back_every_write()
    test_fin15_two_orders_same_user_serialize_entitlements()
    test_fin13_client_roles_cannot_execute()
    test_fin16_service_role_cannot_insert_finalization_directly()
    print("PASS: finalizer proposal test set completed on disposable PostgreSQL")
