#!/usr/bin/env python3
"""Disposable PostgreSQL multi-connection tests for NOVA PAY checkout proposal.

No provider calls, credentials, live Supabase access, or real payments.
"""
import os
import threading
import time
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


def fixture_order(status="created", idem=None, expires_seconds=1800):
    user_id = uuid.uuid4()
    order_id = uuid.uuid4()
    idem = idem or f"checkout-concurrency-{uuid.uuid4().hex}"
    with connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                """insert into auth.users
                   (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
                   values (%s,'authenticated','authenticated',%s,'',now(),now(),now())""",
                (user_id, f"{user_id}@concurrency.test"),
            )
            cur.execute("select id from billing.plans where code='weekly'")
            plan_id = cur.fetchone()[0]
            cur.execute(
                """insert into billing.provider_accounts
                   (provider_code,environment,account_key,active)
                   values (%s,'test',%s,true)
                   on conflict (provider_code,environment,account_key)
                   do update set active=true
                   returning id""",
                (PROVIDER, ACCOUNT),
            )
            provider_account_id = cur.fetchone()[0]
            cur.execute(
                """insert into billing.orders
                   (id,user_id,plan_id,plan_code_snapshot,duration_days_snapshot,
                    market_code,currency,amount_minor,status,idempotency_key,
                    request_fingerprint_version,request_fingerprint,
                    provider_code,provider_account_key,provider_environment,
                    provider_account_id,created_at,expires_at)
                   values (%s,%s,%s,'weekly',7,'GA','XAF',1000,%s,%s,1,%s,%s,%s,%s,%s,
                           now() + (case when %s < 0 then (%s - 1) else 0 end) * interval '1 second',
                           now() + (%s * interval '1 second'))""",
                (order_id, user_id, plan_id, status, idem, uuid.uuid4().hex * 2,
                 PROVIDER, ACCOUNT, 'sandbox', provider_account_id,
                 expires_seconds, expires_seconds, expires_seconds),
            )
    return user_id, order_id, idem


def reserve(order_id, account=ACCOUNT, environment="sandbox"):
    with connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                "select billing.reserve_checkout_session_attempt_v1(%s,%s,%s,%s)",
                (order_id, PROVIDER, account, environment),
            )
            session_id = cur.fetchone()[0]
            # Hold the order lock briefly so the second independent connection
            # overlaps with the first reservation rather than running afterward.
            time.sleep(0.15)
        return session_id


def race_reserve(order_id, account=ACCOUNT, environment="sandbox"):
    gate = threading.Barrier(2)

    def worker():
        gate.wait(timeout=10)
        return reserve(order_id, account, environment)

    with ThreadPoolExecutor(max_workers=2) as pool:
        a = pool.submit(worker)
        b = pool.submit(worker)
        return a.result(timeout=20), b.result(timeout=20)


def count_sessions(order_id):
    with connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                "select count(*), coalesce(max(attempt_number),0) from billing.checkout_sessions where order_id=%s",
                (order_id,),
            )
            return cur.fetchone()


def expect_check_violation(fn, label):
    try:
        fn()
    except psycopg.Error as exc:
        if exc.sqlstate == "23514":
            return
        raise AssertionError(f"{label}: expected SQLSTATE 23514, got {exc.sqlstate}") from exc
    raise AssertionError(f"{label}: operation unexpectedly succeeded")


def expect_sqlstate(fn, sqlstate, label):
    try:
        fn()
    except psycopg.Error as exc:
        if exc.sqlstate == sqlstate:
            return
        raise AssertionError(f"{label}: expected SQLSTATE {sqlstate}, got {exc.sqlstate}") from exc
    raise AssertionError(f"{label}: operation unexpectedly succeeded")


def test_cks01():
    _, order_id, _ = fixture_order()
    a, b = race_reserve(order_id)
    assert a == b, (a, b)
    assert count_sessions(order_id) == (1, 1)
    print("PASS CKS-01: concurrent identical reservations return one attempt")


def test_cks02():
    _, order_id, _ = fixture_order()
    session_id = reserve(order_id)
    with connect() as conn:
        conn.execute("update billing.checkout_sessions set status='unknown' where id=%s", (session_id,))
    a, b = race_reserve(order_id)
    assert a == b == session_id, (a, b, session_id)
    assert count_sessions(order_id) == (1, 1)
    print("PASS CKS-02: concurrent retries preserve unresolved unknown attempt")


def test_cks03():
    _, order_id, _ = fixture_order()
    first = reserve(order_id)
    with connect() as conn:
        conn.execute("update billing.checkout_sessions set status='ready' where id=%s", (first,))
        conn.execute("update billing.checkout_sessions set status='expired' where id=%s", (first,))
    a, b = race_reserve(order_id)
    assert a == b and a != first, (a, b, first)
    assert count_sessions(order_id) == (2, 2)
    print("PASS CKS-03: concurrent replacement after expiry creates exactly attempt 2")


def test_cks04():
    _, order_id, _ = fixture_order()
    reserve(order_id)

    def wrong_binding():
        with connect() as conn:
            conn.execute(
                "select billing.reserve_checkout_session_attempt_v1(%s,%s,%s,%s)",
                (order_id, PROVIDER, "merchant_production_02", "production"),
            )

    expect_check_violation(wrong_binding, "provider/account/environment switch")
    assert count_sessions(order_id) == (1, 1)
    print("PASS CKS-04: provider account/environment switch rejected without extra session")


def test_cks05():
    # Create only an auth identity; immutable ledger rows are never deleted.
    user_id = uuid.uuid4()
    idem = f"checkout-fingerprint-{uuid.uuid4().hex}"
    with connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                """insert into auth.users
                   (id,aud,role,email,encrypted_password,email_confirmed_at,created_at,updated_at)
                   values (%s,'authenticated','authenticated',%s,'',now(),now(),now())""",
                (user_id, f"{user_id}@fingerprint.test"),
            )
            cur.execute("select id from billing.plans where code='weekly'")
            plan_id = cur.fetchone()[0]
    gate = threading.Barrier(2)

    def insert_with_fingerprint(fp):
        with connect() as conn:
            gate.wait(timeout=10)
            with conn.cursor() as cur:
                cur.execute(
                    """insert into billing.orders
                       (user_id,plan_id,plan_code_snapshot,duration_days_snapshot,
                        market_code,currency,amount_minor,status,idempotency_key,
                        request_fingerprint_version,request_fingerprint)
                       values (%s,%s,'weekly',7,'GA','XAF',1000,'created',%s,1,%s)
                       on conflict (user_id,idempotency_key) do nothing""",
                    (user_id, plan_id, idem, fp),
                )
                cur.execute(
                    "select request_fingerprint from billing.orders where user_id=%s and idempotency_key=%s",
                    (user_id, idem),
                )
                stored = cur.fetchone()[0]
                return stored == fp

    fingerprints = [("a" * 64), ("b" * 64)]
    with ThreadPoolExecutor(max_workers=2) as pool:
        outcomes = list(pool.map(insert_with_fingerprint, fingerprints))
    assert sorted(outcomes) == [False, True], outcomes
    with connect() as conn:
        cur = conn.execute(
            "select count(*) from billing.orders where user_id=%s and idempotency_key=%s",
            (user_id, idem),
        )
        assert cur.fetchone()[0] == 1
    print("PASS CKS-05: same idempotency key with different fingerprints yields one winner and one conflict")


def test_cks06():
    _, order_id, _ = fixture_order()
    # Simulate worker crash after durable reservation but before any provider I/O.
    first = reserve(order_id)
    with connect() as conn:
        key1 = conn.execute(
            "select provider_idempotency_key from billing.checkout_sessions where id=%s",
            (first,),
        ).fetchone()[0]
    # Recovery reuses the same durable attempt and provider idempotency key.
    recovered = reserve(order_id)
    with connect() as conn:
        key2 = conn.execute(
            "select provider_idempotency_key from billing.checkout_sessions where id=%s",
            (recovered,),
        ).fetchone()[0]
    assert first == recovered and key1 == key2
    assert count_sessions(order_id) == (1, 1)
    print("PASS CKS-06: crash recovery reuses persisted attempt and provider idempotency key")


def test_cks07():
    _, order_id, _ = fixture_order()
    first = reserve(order_id)
    with connect() as conn:
        conn.execute("update billing.checkout_sessions set status='ready' where id=%s", (first,))
        conn.execute("update billing.checkout_sessions set status='expired' where id=%s", (first,))
    second = reserve(order_id)
    with connect() as conn:
        provider_account_id = conn.execute(
            "select provider_account_id from billing.orders where id=%s",
            (order_id,),
        ).fetchone()[0]
        conn.execute(
            """insert into billing.provider_events
               (provider_code,provider_event_id,order_id,checkout_session_id,
                provider_account_id,payload_digest,processing_status)
               values (%s,%s,%s,%s,%s,%s,'received')""",
            (PROVIDER, f"late-{uuid.uuid4().hex}", order_id, first, provider_account_id, "c" * 64),
        )
        bound = conn.execute(
            "select checkout_session_id from billing.provider_events where order_id=%s",
            (order_id,),
        ).fetchone()[0]
    assert first != second and bound == first
    assert count_sessions(order_id) == (2, 2)
    print("PASS CKS-07: late provider event remains bound to original expired attempt")


def test_cks08():
    _, order_id, _ = fixture_order(status="pending")
    session_id = reserve(order_id)
    with connect() as conn:
        conn.execute(
            "update billing.checkout_sessions set provider_session_reference=%s,status='ready' where id=%s",
            (f"provider-session-{uuid.uuid4().hex}", session_id),
        )

    def invalid_completion():
        with connect() as conn:
            with conn.transaction():
                conn.execute("update billing.checkout_sessions set status='completed' where id=%s", (session_id,))
                # Deferred consistency constraint is evaluated at commit.

    expect_check_violation(invalid_completion, "completion without paid order/capture")

    # Valid disposable-only finalization: order, verified capture and session
    # become consistent in one transaction.
    with connect() as conn:
        with conn.transaction():
            conn.execute(
                "update billing.orders set provider_reference=%s where id=%s",
                (f"merchant-ref-{uuid.uuid4().hex}", order_id),
            )
            event_id = uuid.uuid4()
            receipt_id = uuid.uuid4()
            txn_id = uuid.uuid4()
            capture_id = uuid.uuid4()
            event_digest = uuid.uuid4().hex * 2
            provider_tx_id = f"capture-{uuid.uuid4().hex}"
            provider_capture_id = f"capture-id-{uuid.uuid4().hex}"

            conn.execute(
                """insert into billing.provider_events
                   (id,provider_code,provider_event_id,order_id,checkout_session_id,
                    provider_account_key,provider_environment,payload_digest,processing_status)
                   values (%s,%s,%s,%s,%s,%s,'sandbox',%s,'received')""",
                (event_id, PROVIDER, f"event-{uuid.uuid4().hex}", order_id,
                 session_id, ACCOUNT, event_digest),
            )
            conn.execute(
                """insert into billing.provider_event_verifications
                   (id,provider_event_row_id,provider_code,provider_account_key,
                    provider_environment,verifier_name,verifier_version,
                    authentication_scheme,raw_body_sha256,verified_at)
                   values (%s,%s,%s,%s,'sandbox','fixture_verifier','1.0.0',
                           'fixture-only-auth-proof',%s,now())""",
                (receipt_id, event_id, PROVIDER, ACCOUNT, event_digest),
            )
            conn.execute(
                """insert into billing.transactions
                   (id,order_id,checkout_session_id,provider_code,provider_account_key,
                    provider_environment,provider_transaction_id,amount_minor,currency,status)
                   values (%s,%s,%s,%s,%s,'sandbox',%s,1000,'XAF','pending')""",
                (txn_id, order_id, session_id, PROVIDER, ACCOUNT, provider_tx_id),
            )
            conn.execute(
                "update billing.transactions set status='succeeded',verified_at=now() where id=%s",
                (txn_id,),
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
                (capture_id, order_id, session_id, event_id, receipt_id, txn_id,
                 PROVIDER, ACCOUNT, provider_tx_id, provider_capture_id),
            )
            conn.execute(
                "update billing.orders set status='paid',paid_at=now() where id=%s",
                (order_id,),
            )
            conn.execute(
                """insert into billing.subscriptions
                   (user_id,plan_id,source_order_id,status,starts_at,ends_at)
                   select user_id,plan_id,id,'active',now(),now()+interval '7 days'
                     from billing.orders where id=%s""",
                (order_id,),
            )
            conn.execute(
                """insert into billing.payment_finalizations
                   (id,order_id,transaction_id,verification_receipt_id,capture_evidence_id,
                    finalized_at,finalizer_name,finalizer_version)
                   values (%s,%s,%s,%s,%s,now(),'fixture_finalizer','1.0.0')""",
                (uuid.uuid4(), order_id, txn_id, receipt_id, capture_id),
            )
            conn.execute(
                "update billing.checkout_sessions set status='completed' where id=%s",
                (session_id,),
            )
    print("PASS CKS-08: deferred guard rejects invalid completion and accepts atomic verified finalization")


def test_cks09():
    for status in ("created", "pending"):
        _, order_id, _ = fixture_order(status=status, expires_seconds=-1)

        def expired_reservation():
            reserve(order_id)

        expect_sqlstate(
            expired_reservation,
            "P1005",
            f"expired {status} order must not receive a new attempt",
        )
        assert count_sessions(order_id) == (0, 0)
    print("PASS CKS-09: expired created/pending orders cannot allocate a new attempt")


def test_cks10():
    _, order_id, _ = fixture_order(status="pending", expires_seconds=-1)
    session_id = uuid.uuid4()
    with connect() as conn:
        conn.execute(
            """insert into billing.checkout_sessions
               (id,order_id,provider_code,provider_account_key,provider_environment,
                attempt_number,provider_idempotency_key,status)
               values (%s,%s,%s,%s,'sandbox',1,%s,'creating')""",
            (session_id, order_id, PROVIDER, ACCOUNT, f"recover-{uuid.uuid4().hex}"),
        )
        conn.execute(
            "update billing.checkout_sessions set status='unknown' where id=%s",
            (session_id,),
        )
    recovered = reserve(order_id)
    assert recovered == session_id, (recovered, session_id)
    assert count_sessions(order_id) == (1, 1)
    print("PASS CKS-10: expired order reuses existing unresolved attempt without allocating another")


def test_cks11():
    _, order_id, _ = fixture_order()

    def blank_account():
        reserve(order_id, account="   ")

    expect_sqlstate(blank_account, "22023", "blank provider account key")
    assert count_sessions(order_id) == (0, 0)

    _, order_id, _ = fixture_order()

    def oversized_account():
        reserve(order_id, account="a" * 129)

    expect_sqlstate(oversized_account, "22023", "oversized provider account key")
    assert count_sessions(order_id) == (0, 0)

    _, order_id, _ = fixture_order()

    def unsupported_environment():
        reserve(order_id, environment="staging")

    expect_sqlstate(unsupported_environment, "22023", "unsupported provider environment")
    assert count_sessions(order_id) == (0, 0)
    print("PASS CKS-11: provider account/environment inputs are explicitly validated")


if __name__ == "__main__":
    # CKS-08 is the separate verified-capture/finalizer scenario. It depends
    # on the proof-ledger proposal, which is intentionally not part of this
    # focused checkout-reservation validation run.
    tests = [
        test_cks01, test_cks02, test_cks03, test_cks04,
        test_cks05, test_cks06, test_cks07,
        test_cks09, test_cks10, test_cks11,
    ]
    for test in tests:
        test()
    print("PASS: all ten multi-connection checkout reservation/recovery scenarios")
