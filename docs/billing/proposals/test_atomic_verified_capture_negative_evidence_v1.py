#!/usr/bin/env python3
"""Negative-evidence tests for the NOVA PAY finalizer proposal.

Synthetic fixtures only. This test deliberately disables user triggers on
append-only evidence tables to simulate corrupted persisted rows. It runs only
on the disposable PostgreSQL 17 CI database, never production.
"""
import uuid

import test_atomic_verified_capture_finalizer_v1 as base


def tamper(table, column, row_id, value):
    # Strict allowlist: this helper is intentionally limited to test-only
    # corruption of the evidence rows named below.
    allowed = {
        ("provider_event_verifications", "raw_body_sha256"),
        ("provider_events", "checkout_session_id"),
        ("payment_capture_evidence", "captured_amount_minor"),
        ("payment_capture_evidence", "currency"),
        ("payment_capture_evidence", "provider_code"),
        ("payment_capture_evidence", "provider_account_key"),
        ("payment_capture_evidence", "provider_environment"),
        ("orders", "expires_at"),
    }
    assert (table, column) in allowed, (table, column)
    with base.connect() as conn:
        with conn.transaction():
            conn.execute(f"alter table billing.{table} disable trigger user")
            try:
                conn.execute(
                    f"update billing.{table} set {column}=%s where id=%s",
                    (value, row_id),
                )
            finally:
                conn.execute(f"alter table billing.{table} enable trigger user")


def assert_rejected_without_partial_writes(ids, label):
    try:
        base.finalize(ids)
    except base.psycopg.Error as exc:
        assert exc.sqlstate == "23514", (label, exc.sqlstate, str(exc))
    else:
        raise AssertionError(f"{label}: corrupted evidence unexpectedly finalized")
    state = base.counts(ids["order"])
    assert state == (0, 0, "pending", "ready"), (label, state)
    print(f"PASS {label}: rejected with no partial writes")


def test_fin05_receipt_digest_mismatch():
    ids = base.fixture_capture()
    tamper("provider_event_verifications", "raw_body_sha256",
           ids["receipt"], "f" * 64)
    assert_rejected_without_partial_writes(ids, "FIN-05 receipt/event digest mismatch")


def test_fin06_event_checkout_session_mismatch():
    ids = base.fixture_capture()
    other = base.fixture_capture()
    tamper("provider_events", "checkout_session_id",
           ids["event"], other["session"])
    assert_rejected_without_partial_writes(ids, "FIN-06 event/session correlation mismatch")


def test_fin07_capture_amount_mismatch():
    ids = base.fixture_capture()
    tamper("payment_capture_evidence", "captured_amount_minor",
           ids["capture"], 1001)
    assert_rejected_without_partial_writes(ids, "FIN-07 captured amount mismatch")


def test_fin08_capture_currency_mismatch():
    ids = base.fixture_capture()
    tamper("payment_capture_evidence", "currency",
           ids["capture"], "USD")
    assert_rejected_without_partial_writes(ids, "FIN-08 captured currency mismatch")


def test_fin09_provider_scope_mismatches():
    mutations = [
        ("provider_code", "other_provider", "provider code"),
        ("provider_account_key", "other_account", "provider account"),
        ("provider_environment", "production", "provider environment"),
    ]
    for column, value, label in mutations:
        ids = base.fixture_capture()
        tamper("payment_capture_evidence", column, ids["capture"], value)
        assert_rejected_without_partial_writes(
            ids, f"FIN-09 {label} mismatch"
        )


def test_fin10_expired_order_rejected():
    ids = base.fixture_capture()
    with base.connect() as conn:
        with conn.transaction():
            conn.execute(
                "alter table billing.orders disable trigger user"
            )
            try:
                conn.execute(
                    """update billing.orders
                          set created_at=now()-interval '2 hours',
                              expires_at=now()-interval '1 hour',
                              updated_at=now()-interval '2 hours'
                        where id=%s""",
                    (ids["order"],),
                )
            finally:
                conn.execute("alter table billing.orders enable trigger user")
    assert_rejected_without_partial_writes(ids, "FIN-10 expired order")


def test_fin11_refund_record_blocks_finalization():
    ids = base.fixture_capture()
    with base.connect() as conn:
        with conn.transaction():
            conn.execute(
                """insert into billing.refunds
                   (transaction_id,amount_minor,currency,idempotency_key,status,reason_code)
                   values (%s,1000,'XAF',%s,'requested','customer_request')""",
                (ids["transaction"], f"refund-test-{uuid.uuid4().hex}"),
            )
    assert_rejected_without_partial_writes(ids, "FIN-11 refund record blocks capture finalization")


def test_fin12_orphan_entitlement_blocks_finalization():
    ids = base.fixture_capture()
    with base.connect() as conn:
        with conn.transaction():
            plan_id = conn.execute(
                "select plan_id from billing.orders where id=%s", (ids["order"],)
            ).fetchone()[0]
            # Simulate a legacy/corrupt orphan entitlement that bypassed
            # the normal source-order guard. This is test-only corruption in
            # disposable PostgreSQL; the production guard remains enabled.
            conn.execute("alter table billing.subscriptions disable trigger user")
            try:
                conn.execute(
                    """insert into billing.subscriptions
                       (user_id,plan_id,source_order_id,status,starts_at,ends_at)
                       values (%s,%s,%s,'active',now(),now()+interval '7 days')""",
                    (ids["user"], plan_id, ids["order"]),
                )
            finally:
                conn.execute("alter table billing.subscriptions enable trigger user")
    try:
        base.finalize(ids)
    except base.psycopg.Error as exc:
        assert exc.sqlstate == "23514", (exc.sqlstate, str(exc))
    else:
        raise AssertionError("orphan entitlement unexpectedly finalized")
    state = base.counts(ids["order"])
    assert state == (0, 1, "pending", "ready"), state
    print("PASS FIN-12 orphan existing entitlement blocks finalization without additional writes")


if __name__ == "__main__":
    test_fin05_receipt_digest_mismatch()
    test_fin06_event_checkout_session_mismatch()
    test_fin07_capture_amount_mismatch()
    test_fin08_capture_currency_mismatch()
    test_fin09_provider_scope_mismatches()
    test_fin10_expired_order_rejected()
    test_fin11_refund_record_blocks_finalization()
    test_fin12_orphan_entitlement_blocks_finalization()
    print("PASS: negative finalizer evidence tests completed on disposable PostgreSQL")
