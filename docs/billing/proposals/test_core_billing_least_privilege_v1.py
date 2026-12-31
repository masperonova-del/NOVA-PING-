#!/usr/bin/env python3
"""Acceptance tests for the NOVA PAY core-table least-privilege target.

Run only against the disposable PostgreSQL test database, after the future
least-privilege migration has been implemented. These tests are intentionally
not part of the current CI runner: the current schema still grants direct
service_role writes, so enabling them before that migration should fail.

No provider calls, credentials, production Supabase access, or real payments.
"""
import os

import psycopg


DSN = (
    f"host={os.environ.get('PGHOST', 'localhost')} "
    f"port={os.environ.get('PGPORT', '5432')} "
    f"dbname={os.environ.get('PGDATABASE', 'nova_pay_test')} "
    f"user={os.environ.get('PGUSER', 'postgres')} "
    f"password={os.environ.get('PGPASSWORD', 'postgres')}"
)

TABLES = (
    "billing.orders",
    "billing.transactions",
    "billing.subscriptions",
    "billing.checkout_sessions",
)

# Direct table writes must be denied to all API/server roles. The approved
# SECURITY DEFINER routines are tested separately through EXECUTE privileges
# and the existing behavioral suites.
WRITE_PRIVILEGES = ("INSERT", "UPDATE", "DELETE", "TRUNCATE")


def connect():
    return psycopg.connect(DSN)


def test_direct_write_privileges_are_revoked():
    with connect() as conn:
        for role in ("anon", "authenticated", "service_role"):
            for table in TABLES:
                for privilege in WRITE_PRIVILEGES:
                    allowed = conn.execute(
                        "select has_table_privilege(%s,%s,%s)",
                        (role, table, privilege),
                    ).fetchone()[0]
                    assert not allowed, (
                        f"{role} unexpectedly has {privilege} on {table}"
                    )
    print("PASS LPA-01: direct INSERT/UPDATE/DELETE/TRUNCATE denied on all four core tables")


def test_service_role_cannot_execute_direct_insert_or_update():
    # SET LOCAL ROLE tests the actual SQL privilege boundary, not only the
    # catalog helper. Empty INSERTs deliberately rely on permission checks
    # happening before NOT NULL/constraint validation.
    with connect() as conn:
        with conn.transaction():
            conn.execute("set local role service_role")
            for table in TABLES:
                for statement, label in (
                    (f"insert into {table} default values", "INSERT"),
                    (f"update {table} set id = id where false", "UPDATE"),
                ):
                    with conn.transaction():
                        try:
                            conn.execute(statement)
                        except psycopg.Error as exc:
                            assert exc.sqlstate == "42501", (
                                f"{label} on {table} failed for a reason other than "
                                f"permission denial: {exc.sqlstate} {exc}"
                            )
                        else:
                            raise AssertionError(
                                f"service_role unexpectedly executed {label} on {table}"
                            )
    print("PASS LPA-02: SQL execution confirms service_role cannot directly INSERT or UPDATE")


def test_approved_writer_routines_remain_callable_by_service_role_only():
    signatures = (
        "billing.reserve_checkout_session_attempt_v1(uuid,text,text,text)",
        "billing.finalize_verified_capture_v1(uuid,uuid,uuid,uuid,uuid,uuid)",
    )
    with connect() as conn:
        for signature in signatures:
            privileges = conn.execute(
                """select
                     has_function_privilege('anon', %s, 'EXECUTE'),
                     has_function_privilege('authenticated', %s, 'EXECUTE'),
                     has_function_privilege('service_role', %s, 'EXECUTE')""",
                (signature, signature, signature),
            ).fetchone()
            assert privileges == (False, False, True), (
                signature, privileges
            )
    print("PASS LPA-03: checkout reservation and verified-capture finalizer remain service_role-only")


def test_minimum_read_access_is_explicit():
    # This suite does not require broad direct SELECT grants. The backend
    # should use approved read functions unless a documented caller needs
    # direct reads. Assert only that no write privilege was reintroduced;
    # SELECT is intentionally left to the per-table caller inventory.
    with connect() as conn:
        for table in TABLES:
            for privilege in WRITE_PRIVILEGES:
                assert not conn.execute(
                    "select has_table_privilege('service_role', %s, %s)",
                    (table, privilege),
                ).fetchone()[0], (table, privilege)
    print("PASS LPA-04: minimum-read policy does not permit direct writes")


if __name__ == "__main__":
    test_direct_write_privileges_are_revoked()
    test_service_role_cannot_execute_direct_insert_or_update()
    test_approved_writer_routines_remain_callable_by_service_role_only()
    test_minimum_read_access_is_explicit()
    print("PASS: core billing least-privilege acceptance suite")
