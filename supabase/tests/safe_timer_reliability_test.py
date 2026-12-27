"""Focused Safe Timer reliability test suite (Direct PostgreSQL 18+ RPC/Trigger tests).

Scope note:
- These tests execute directly against PostgreSQL 18+ using mocked Supabase
  `auth.users`, `auth.uid()`, `auth.role()`, and `anon`/`authenticated`/`service_role`
  database roles.
- Edge Function HTTP integration tests (JWT verification, HTTP status codes,
  CORS headers, and `manage-safe-timer` request/response routing) require
  Deno / Supabase CLI and are NOT RUN by this script.

Tests executed against PostgreSQL:
 1. Successful Safe Timer trigger
 2. Correct PIN cancellation
 3. Incorrect PIN immediate trigger
 4. 30-second timeout trigger
 5. Duplicate trigger requests
 6. Concurrent trigger requests
 7. Incident creation failure and recovery
 8. Reconciliation of a triggered timer with no incident
 9. Timer extension after expiry is rejected
10. Unauthorized user cannot operate another user's timer
11. Legacy triggered timer with no incident ID and no active incident
12. Legacy triggered timer with an unrelated active manual SOS incident
13. Repeated recovery requests
14. Concurrent recovery requests
15. Normal Safe Timer trigger when an active incident already exists
16. Legacy incident_events provenance recovery & backfill
17. Durable conflict persists after manual SOS resolution (reconcile & backup_tick never create delayed SOS)
18. Cross-citizen incidents.safe_timer_id rejected on INSERT and backfill UPDATE
"""

import concurrent.futures
import json
import pathlib
import shutil
import subprocess
import sys
import tempfile

PG_BIN = pathlib.Path(r"C:\Program Files\PostgreSQL\18\bin")
INITDB = str(PG_BIN / "initdb.exe")
PG_CTL = str(PG_BIN / "pg_ctl.exe")
PSQL = str(PG_BIN / "psql.exe")
PORT = "55441"

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
MIGRATIONS = sorted((REPO_ROOT / "supabase" / "migrations").glob("*.sql"))


def run_psql(sql: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        [
            PSQL,
            "-h", "127.0.0.1",
            "-p", PORT,
            "-U", "postgres",
            "-d", "postgres",
            "-X", "-q", "-t", "-A",
            "-v", "ON_ERROR_STOP=1",
        ],
        input=sql,
        text=True,
        capture_output=True,
    )


def run_psql_file(path: pathlib.Path) -> subprocess.CompletedProcess:
    return subprocess.run(
        [
            PSQL,
            "-h", "127.0.0.1",
            "-p", PORT,
            "-U", "postgres",
            "-d", "postgres",
            "-X",
            "-v", "ON_ERROR_STOP=1",
            "-f", str(path),
        ],
        text=True,
        capture_output=True,
    )


def must_ok(label: str, sql: str) -> str:
    res = run_psql(sql)
    if res.returncode != 0:
        raise AssertionError(f"FAIL [{label}]: {res.stderr}\n{res.stdout}")
    return res.stdout.strip()


def must_fail(label: str, sql: str, expected: str = "") -> None:
    res = run_psql(sql)
    if res.returncode == 0:
        raise AssertionError(f"FAIL [{label}]: expected error but succeeded")
    if expected and expected.lower() not in res.stderr.lower():
        raise AssertionError(f"FAIL [{label}]: unexpected error {res.stderr}")


def rewind_timer_timestamps(timer_id: str, expires_at_sql: str | None = None, pin_window_sql: str | None = None) -> None:
    """Test-only helper to simulate elapsed server time without sleeping 30-60s."""
    sets = []
    if expires_at_sql is not None:
        sets.append(f"expires_at = {expires_at_sql}")
    if pin_window_sql is not None:
        sets.append(f"pin_window_expires_at = {pin_window_sql}")
    set_clause = ", ".join(sets)
    must_ok(
        "Rewind test timer clock",
        f"""
        ALTER TABLE public.safe_timers DISABLE TRIGGER trg_safe_timers_enforce_state_machine;
        UPDATE public.safe_timers SET {set_clause} WHERE id = '{timer_id}';
        ALTER TABLE public.safe_timers ENABLE TRIGGER trg_safe_timers_enforce_state_machine;
        """,
    )


def main() -> int:
    if not (PG_BIN / "psql.exe").exists():
        print("PostgreSQL binaries not found at", PG_BIN)
        return 2

    tmpdir = pathlib.Path(tempfile.mkdtemp(prefix="safemesh_timer_test_"))
    pgdata = tmpdir / "pgdata"
    pglog = tmpdir / "pg.log"

    try:
        init = subprocess.run(
            [INITDB, "-D", str(pgdata), "-U", "postgres", "-A", "trust", "--encoding=UTF8", "--locale=C"],
            text=True,
            capture_output=True,
        )
        assert init.returncode == 0, init.stderr

        start = subprocess.run(
            [PG_CTL, "-D", str(pgdata), "-l", str(pglog), "-o", f"-p {PORT} -c unix_socket_directories=", "start"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=10,
        )
        assert start.returncode == 0, f"pg_ctl start failed; see {pglog}"

        must_ok("Bootstrap mock Supabase auth & roles", """
            DO $$
            BEGIN
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN CREATE ROLE anon NOLOGIN NOINHERIT; END IF;
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN CREATE ROLE authenticated NOLOGIN NOINHERIT; END IF;
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN CREATE ROLE service_role NOLOGIN NOINHERIT BYPASSRLS; END IF;
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'supabase_admin') THEN CREATE ROLE supabase_admin NOLOGIN SUPERUSER; END IF;
            END $$;
            CREATE SCHEMA IF NOT EXISTS auth;
            CREATE TABLE auth.users (id UUID PRIMARY KEY, email TEXT, raw_user_meta_data JSONB DEFAULT '{}'::jsonb);
            CREATE OR REPLACE FUNCTION auth.uid() RETURNS UUID LANGUAGE sql STABLE AS $$
                SELECT NULLIF(current_setting('request.jwt.claim.sub', true), '')::UUID;
            $$;
            CREATE OR REPLACE FUNCTION auth.role() RETURNS TEXT LANGUAGE sql STABLE AS $$
                SELECT COALESCE(NULLIF(current_setting('request.jwt.claim.role', true), ''), current_user);
            $$;
            GRANT USAGE ON SCHEMA public, auth TO anon, authenticated, service_role;
        """)

        for m in MIGRATIONS:
            res = run_psql_file(m)
            assert res.returncode == 0, f"Migration {m.name} failed: {res.stderr}"

        u1 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        u2 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
        u3 = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        u4 = "dddddddd-dddd-dddd-dddd-dddddddddddd"
        u5 = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"
        u6 = "ffffffff-ffff-ffff-ffff-ffffffffffff"

        u7 = "11111111-1111-1111-1111-111111111111"
        u8 = "22222222-2222-2222-2222-222222222222"
        u9 = "33333333-3333-3333-3333-333333333333"
        u10 = "44444444-4444-4444-4444-444444444444"
        u11 = "55555555-5555-5555-5555-555555555555"
        u12 = "66666666-6666-6666-6666-666666666666"
        u13 = "77777777-7777-7777-7777-777777777777"
        u14 = "88888888-8888-8888-8888-888888888888"
        admin_u = "99999999-9999-9999-9999-999999999999"

        must_ok("Seed test users and PINs", f"""
            INSERT INTO auth.users (id, email, raw_user_meta_data) VALUES
              ('{u1}', 'u1@test.local', '{{"full_name": "User One"}}'::jsonb),
              ('{u2}', 'u2@test.local', '{{"full_name": "User Two"}}'::jsonb),
              ('{u3}', 'u3@test.local', '{{"full_name": "User Three"}}'::jsonb),
              ('{u4}', 'u4@test.local', '{{"full_name": "User Four"}}'::jsonb),
              ('{u5}', 'u5@test.local', '{{"full_name": "User Five"}}'::jsonb),
              ('{u6}', 'u6@test.local', '{{"full_name": "User Six"}}'::jsonb),
              ('{u7}', 'u7@test.local', '{{"full_name": "User Seven"}}'::jsonb),
              ('{u8}', 'u8@test.local', '{{"full_name": "User Eight"}}'::jsonb),
              ('{u9}', 'u9@test.local', '{{"full_name": "User Nine"}}'::jsonb),
              ('{u10}', 'u10@test.local', '{{"full_name": "User Ten"}}'::jsonb),
              ('{u11}', 'u11@test.local', '{{"full_name": "User Eleven"}}'::jsonb),
              ('{u12}', 'u12@test.local', '{{"full_name": "User Twelve"}}'::jsonb),
              ('{u13}', 'u13@test.local', '{{"full_name": "User Thirteen"}}'::jsonb),
              ('{u14}', 'u14@test.local', '{{"full_name": "User Fourteen"}}'::jsonb),
              ('{admin_u}', 'admin@test.local', '{{"full_name": "Test Admin"}}'::jsonb);
            INSERT INTO public.admin_users (user_id, email, full_name, is_active)
            VALUES ('{admin_u}', 'admin@test.local', 'Test Admin', TRUE);
            SELECT public.set_safety_pin('{u1}', '1234');
            SELECT public.set_safety_pin('{u2}', '2345');
            SELECT public.set_safety_pin('{u3}', '3456');
            SELECT public.set_safety_pin('{u11}', '4567');
        """)

        # 1. Successful Safe Timer trigger (active -> expiry_pending -> triggered)
        t1 = must_ok("Test 1 start", f"SELECT (public.start_safe_timer('{u1}', 60, 12.97, 77.59, 5.0, NOW())).id;")
        rewind_timer_timestamps(t1, expires_at_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 1 enter expiry_pending", f"SELECT public.trigger_safe_timer_atomic('{t1}', '{u1}', 'pin_window_timeout', FALSE);")
        rewind_timer_timestamps(t1, pin_window_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 1 trigger after deadline", f"""
            DO $$
            DECLARE v_res JSONB;
            BEGIN
                v_res := public.trigger_safe_timer_atomic('{t1}', '{u1}', 'pin_window_timeout', FALSE);
                ASSERT (v_res ->> 'triggered')::BOOLEAN = TRUE;
                ASSERT (v_res ->> 'incident_created')::BOOLEAN = TRUE;
                ASSERT (v_res -> 'timer' ->> 'incident_id') = (v_res -> 'incident' ->> 'id');
            END $$;
        """)
        print("PASS [1. Successful Safe Timer trigger]")

        # 2. Correct PIN cancellation
        t2 = must_ok("Test 2 start", f"SELECT (public.start_safe_timer('{u2}', 60)).id;")
        rewind_timer_timestamps(t2, expires_at_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 2 enter expiry_pending & cancel with correct PIN", f"""
            UPDATE public.safe_timers SET status = 'expiry_pending' WHERE id = '{t2}';
            DO $$
            DECLARE v_chk JSONB; v_cnt INTEGER;
            BEGIN
                v_chk := public.verify_safety_pin_checked('{u2}', '2345');
                ASSERT (v_chk ->> 'valid')::BOOLEAN = TRUE;
                UPDATE public.safe_timers SET status = 'cancelled' WHERE id = '{t2}';
                SELECT COUNT(*) INTO v_cnt FROM public.incidents WHERE citizen_id = '{u2}';
                ASSERT v_cnt = 0;
            END $$;
        """)
        print("PASS [2. Correct PIN cancellation]")

        # 3. Incorrect PIN immediate trigger
        t3 = must_ok("Test 3 start", f"SELECT (public.start_safe_timer('{u3}', 60)).id;")
        rewind_timer_timestamps(t3, expires_at_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 3 enter expiry_pending & trigger on wrong PIN", f"""
            UPDATE public.safe_timers SET status = 'expiry_pending' WHERE id = '{t3}';
            DO $$
            DECLARE v_chk JSONB; v_res JSONB;
            BEGIN
                v_chk := public.verify_safety_pin_checked('{u3}', '0000');
                ASSERT (v_chk ->> 'valid')::BOOLEAN = FALSE;
                v_res := public.trigger_safe_timer_atomic('{t3}', '{u3}', 'incorrect_pin', FALSE);
                ASSERT (v_res ->> 'triggered')::BOOLEAN = TRUE;
                ASSERT (v_res ->> 'incident_created')::BOOLEAN = TRUE;
                ASSERT (v_res -> 'timer' ->> 'trigger_reason') = 'incorrect_pin';
                ASSERT (v_res -> 'timer' ->> 'incident_id') IS NOT NULL;
            END $$;
        """)
        print("PASS [3. Incorrect PIN immediate trigger]")

        # 4. 30-second timeout trigger (blocked before deadline, succeeds after deadline via backup_tick)
        t4 = must_ok("Test 4 start", f"SELECT (public.start_safe_timer('{u4}', 60)).id;")
        rewind_timer_timestamps(t4, expires_at_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 4 move to expiry_pending & enforce 30s deadline", f"""
            DO $$
            DECLARE v_res JSONB;
            BEGIN
                v_res := public.backup_tick_safe_timers();
                ASSERT (v_res ->> 'moved_to_expiry_pending')::INTEGER = 1;
                ASSERT (v_res ->> 'triggered_count')::INTEGER = 0;
                -- Early trigger attempt must stay pin_window_active
                v_res := public.trigger_safe_timer_atomic('{t4}', '{u4}', 'pin_window_timeout', FALSE);
                ASSERT (v_res ->> 'outcome') = 'pin_window_active';
                ASSERT (v_res ->> 'triggered')::BOOLEAN = FALSE;
            END $$;
        """)
        rewind_timer_timestamps(t4, pin_window_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 4 backup_tick trigger after deadline", f"""
            DO $$
            DECLARE v_res JSONB;
            BEGIN
                v_res := public.backup_tick_safe_timers();
                ASSERT (v_res ->> 'triggered_count')::INTEGER = 1;
            END $$;
        """)
        print("PASS [4. 30-second timeout trigger]")

        # 5. Duplicate trigger requests
        dup_out = must_ok("Test 5 duplicate triggers", f"""
            DO $$
            DECLARE v1 JSONB; v2 JSONB; v_cnt INTEGER;
            BEGIN
                v1 := public.trigger_safe_timer_atomic('{t4}', '{u4}', 'pin_window_timeout', FALSE);
                v2 := public.trigger_safe_timer_atomic('{t4}', '{u4}', 'pin_window_timeout', FALSE);
                ASSERT (v1 ->> 'outcome') = 'already_triggered';
                ASSERT (v1 ->> 'duplicate_prevented')::BOOLEAN = TRUE;
                ASSERT (v1 -> 'incident' ->> 'id') = (v2 -> 'incident' ->> 'id');
                SELECT COUNT(*) INTO v_cnt FROM public.incidents WHERE citizen_id = '{u4}';
                ASSERT v_cnt = 1;
            END $$;
        """)
        _ = dup_out
        print("PASS [5. Duplicate trigger requests]")

        # 6. Concurrent trigger requests
        t5 = must_ok("Test 6 start", f"SELECT (public.start_safe_timer('{u5}', 60)).id;")
        rewind_timer_timestamps(t5, expires_at_sql="NOW() - INTERVAL '40 seconds'")
        must_ok("Test 6 move to expiry_pending", f"UPDATE public.safe_timers SET status = 'expiry_pending' WHERE id = '{t5}';")
        rewind_timer_timestamps(t5, pin_window_sql="NOW() - INTERVAL '1 second'")

        def concurrent_trigger(_idx: int) -> dict:
            out = must_ok(
                f"Test 6 worker {_idx}",
                f"SELECT public.trigger_safe_timer_atomic('{t5}', '{u5}', 'pin_window_timeout', FALSE);",
            )
            return json.loads(out)

        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            conc_results = list(pool.map(concurrent_trigger, range(4)))

        created_flags = [r["incident_created"] for r in conc_results]
        inc_ids = {r["incident"]["id"] for r in conc_results}
        assert created_flags.count(True) == 1, f"Expected exactly 1 creator, got {created_flags}"
        assert len(inc_ids) == 1, f"Expected 1 shared incident_id, got {inc_ids}"
        ev_cnt = must_ok("Test 6 single audit event", f"""
            SELECT COUNT(*) FROM public.incident_events
            WHERE event_type = 'safe_timer_expired' AND metadata ->> 'timer_id' = '{t5}';
        """)
        assert ev_cnt == "1", f"Expected 1 safe_timer_expired event, got {ev_cnt}"
        print("PASS [6. Concurrent trigger requests]")

        # 7. Incident creation failure and recovery
        t6 = must_ok("Test 7 start", f"SELECT (public.start_safe_timer('{u6}', 60)).id;")
        rewind_timer_timestamps(t6, expires_at_sql="NOW() - INTERVAL '40 seconds'")
        must_ok("Test 7 enter expiry_pending", f"UPDATE public.safe_timers SET status = 'expiry_pending' WHERE id = '{t6}';")
        rewind_timer_timestamps(t6, pin_window_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 7 inject failure during expiry_pending", f"""
            CREATE OR REPLACE FUNCTION public.test_fail_incident_insert()
            RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                RAISE EXCEPTION 'Simulated incident insert failure';
            END $$;

            CREATE TRIGGER trg_test_fail_incident_insert
                BEFORE INSERT ON public.incidents
                FOR EACH ROW EXECUTE FUNCTION public.test_fail_incident_insert();
        """)
        must_fail(
            "Test 7 trigger rolls back cleanly on incident creation failure",
            f"SELECT public.trigger_safe_timer_atomic('{t6}', '{u6}', 'pin_window_timeout', FALSE);",
            "Simulated incident insert failure",
        )
        must_ok("Test 7 verify rollback left timer in expiry_pending, remove fault, and recover", f"""
            DO $$
            DECLARE v_status TEXT; v_inc UUID; v_res JSONB;
            BEGIN
                SELECT status, incident_id INTO v_status, v_inc FROM public.safe_timers WHERE id = '{t6}';
                ASSERT v_status = 'expiry_pending', 'Timer must remain expiry_pending after rollback, got ' || v_status;
                ASSERT v_inc IS NULL;
            END $$;
            DROP TRIGGER trg_test_fail_incident_insert ON public.incidents;
            DROP FUNCTION public.test_fail_incident_insert();
            DO $$
            DECLARE v_res JSONB;
            BEGIN
                v_res := public.trigger_safe_timer_atomic('{t6}', '{u6}', 'pin_window_timeout', FALSE);
                ASSERT (v_res ->> 'triggered')::BOOLEAN = TRUE;
                ASSERT (v_res ->> 'incident_created')::BOOLEAN = TRUE;
                ASSERT (v_res -> 'timer' ->> 'incident_id') IS NOT NULL;
            END $$;
        """)
        print("PASS [7. Incident creation failure and recovery]")

        # 8. Reconciliation of a triggered timer with no incident
        must_ok("Test 8 simulate inconsistent triggered timer with NULL incident_id & reconcile", f"""
            -- Clean u2 has no active incidents yet; insert inconsistent legacy triggered timer
            INSERT INTO public.safe_timers (
                citizen_id, status, duration_seconds, expires_at,
                pin_window_expires_at, trigger_reason, triggered_at, incident_id
            ) VALUES (
                '{u2}', 'triggered', 60, NOW() - INTERVAL '2 minutes',
                NOW() - INTERVAL '90 seconds', 'pin_window_timeout', NOW() - INTERVAL '90 seconds', NULL
            );

            DO $$
            DECLARE v_rec1 JSONB; v_rec2 JSONB;
            BEGIN
                v_rec1 := public.reconcile_safe_timer_state('{u2}');
                ASSERT (v_rec1 ->> 'recovered')::BOOLEAN = TRUE, 'Reconciliation should recover broken timer';
                ASSERT (v_rec1 -> 'latest_timer' ->> 'incident_id') IS NOT NULL;
                ASSERT (v_rec1 -> 'active_incident' ->> 'id') = (v_rec1 -> 'latest_timer' ->> 'incident_id');

                -- Second reconciliation must be idempotent
                v_rec2 := public.reconcile_safe_timer_state('{u2}');
                ASSERT (v_rec2 ->> 'recovered')::BOOLEAN = FALSE;
                ASSERT (v_rec2 -> 'active_incident' ->> 'id') = (v_rec1 -> 'active_incident' ->> 'id');
            END $$;
        """)
        print("PASS [8. Reconciliation of a triggered timer with no incident]")

        # 9. Timer extension after expiry is rejected
        t9 = must_ok("Test 9 start", f"SELECT (public.start_safe_timer('{u2}', 60)).id;")
        rewind_timer_timestamps(t9, expires_at_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 9 extend rejected after expires_at and during expiry_pending", f"""
            DO $$
            BEGIN
                BEGIN
                    PERFORM public.extend_safe_timer('{t9}', '{u2}', 60);
                    RAISE EXCEPTION 'Extension after expires_at should have failed';
                EXCEPTION WHEN OTHERS THEN
                    IF SQLERRM NOT LIKE '%cannot be extended%' THEN RAISE; END IF;
                END;

                UPDATE public.safe_timers SET status = 'expiry_pending' WHERE id = '{t9}';
                BEGIN
                    PERFORM public.extend_safe_timer('{t9}', '{u2}', 60);
                    RAISE EXCEPTION 'Extension in expiry_pending should have failed';
                EXCEPTION WHEN OTHERS THEN
                    IF SQLERRM NOT LIKE '%cannot be extended%' THEN RAISE; END IF;
                END;
            END $$;
        """)
        print("PASS [9. Timer extension after expiry is rejected]")

        # 10. Unauthorized user cannot operate another user's timer
        t10 = must_ok("Test 10 lookup u2 open timer", f"""
            SELECT id FROM public.safe_timers WHERE citizen_id = '{u2}' AND status = 'expiry_pending' LIMIT 1;
        """)
        must_fail(
            "Test 10a u1 cannot trigger u2 timer",
            f"SELECT public.trigger_safe_timer_atomic('{t10}', '{u1}', 'pin_window_timeout', FALSE);",
            "does not belong to user",
        )
        must_fail(
            "Test 10b u1 cannot extend u2 timer",
            f"SELECT public.extend_safe_timer('{t10}', '{u1}', 60);",
            "not found",
        )
        must_fail(
            "Test 10c authenticated role cannot execute service_role RPCs directly",
            f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{u1}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            SELECT public.trigger_safe_timer_atomic('{t10}', '{u1}', 'pin_window_timeout', FALSE);
            COMMIT;
            """,
            "permission denied",
        )
        print("PASS [10. Unauthorized user cannot operate another user's timer]")

        # 11. Legacy triggered timer with no incident ID and no active incident
        t11 = must_ok("Test 11 seed legacy triggered timer without incident", f"""
            INSERT INTO public.safe_timers (
                citizen_id, status, duration_seconds, expires_at,
                pin_window_expires_at, trigger_reason, triggered_at, incident_id
            ) VALUES (
                '{u7}', 'triggered', 60, NOW() - INTERVAL '3 minutes',
                NOW() - INTERVAL '150 seconds', 'pin_window_timeout', NOW() - INTERVAL '150 seconds', NULL
            ) RETURNING id;
        """)
        must_ok("Test 11 verify recovery creates owned safe_timer incident", f"""
            DO $$
            DECLARE v_res JSONB; v_inc_timer UUID;
            BEGIN
                v_res := public.reconcile_safe_timer_state('{u7}');
                ASSERT (v_res ->> 'recovered')::BOOLEAN = TRUE;
                ASSERT (v_res ->> 'active_incident_conflict')::BOOLEAN = FALSE;
                ASSERT (v_res -> 'latest_timer' ->> 'incident_id') IS NOT NULL;
                SELECT safe_timer_id INTO v_inc_timer
                FROM public.incidents WHERE id = (v_res -> 'latest_timer' ->> 'incident_id')::UUID;
                ASSERT v_inc_timer = '{t11}'::UUID, 'Incident must reference this specific timer';
            END $$;
        """)
        print("PASS [11. Legacy triggered timer with no incident ID and no active incident]")

        # 12. Legacy triggered timer with an unrelated active manual SOS incident
        manual_inc_8 = must_ok("Test 12 seed unrelated active manual_sos + legacy timer", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{u8}', 'active', 'manual_sos', 'unavailable')
            RETURNING id;
        """)
        t12 = must_ok("Test 12 seed legacy triggered timer", f"""
            INSERT INTO public.safe_timers (
                citizen_id, status, duration_seconds, expires_at,
                pin_window_expires_at, trigger_reason, triggered_at, incident_id
            ) VALUES (
                '{u8}', 'triggered', 60, NOW() - INTERVAL '3 minutes',
                NOW() - INTERVAL '150 seconds', 'pin_window_timeout', NOW() - INTERVAL '150 seconds', NULL
            ) RETURNING id;
        """)
        must_ok("Test 12 verify unrelated manual_sos is never associated with timer", f"""
            DO $$
            DECLARE
                v_rec JSONB;
                v_trig JSONB;
                v_t_inc UUID;
                v_m_src TEXT;
                v_m_timer UUID;
                v_inc_cnt INTEGER;
                v_ev_cnt INTEGER;
            BEGIN
                v_rec := public.reconcile_safe_timer_state('{u8}');
                ASSERT (v_rec ->> 'recovered')::BOOLEAN = FALSE;
                ASSERT (v_rec ->> 'active_incident_conflict')::BOOLEAN = TRUE;
                ASSERT (v_rec ->> 'conflicting_incident_id')::UUID = '{manual_inc_8}'::UUID;

                v_trig := public.trigger_safe_timer_atomic('{t12}', '{u8}', 'pin_window_timeout', FALSE);
                ASSERT (v_trig ->> 'outcome') = 'already_recorded_conflict';
                ASSERT (v_trig ->> 'incident_created')::BOOLEAN = FALSE;
                ASSERT (v_trig ->> 'active_incident_conflict')::BOOLEAN = TRUE;
                ASSERT (v_trig ->> 'historical_incident_conflict')::BOOLEAN = FALSE;
                ASSERT (v_trig ->> 'conflicting_incident_id')::UUID = '{manual_inc_8}'::UUID;
                ASSERT jsonb_typeof(v_trig -> 'incident') = 'null';

                SELECT incident_id INTO v_t_inc FROM public.safe_timers WHERE id = '{t12}';
                ASSERT v_t_inc IS NULL, 'Timer incident_id must remain NULL instead of linking manual SOS';

                SELECT trigger_source, safe_timer_id INTO v_m_src, v_m_timer
                FROM public.incidents WHERE id = '{manual_inc_8}';
                ASSERT v_m_src = 'manual_sos';
                ASSERT v_m_timer IS NULL, 'Manual SOS must never be linked to Safe Timer';

                SELECT COUNT(*) INTO v_inc_cnt FROM public.incidents WHERE citizen_id = '{u8}' AND status = 'active';
                ASSERT v_inc_cnt = 1;

                SELECT COUNT(*) INTO v_ev_cnt FROM public.incident_events
                WHERE incident_id = '{manual_inc_8}' AND event_type = 'safe_timer_expired';
                ASSERT v_ev_cnt = 0, 'Manual SOS must not receive safe_timer_expired event';
            END $$;
        """)
        print("PASS [12. Legacy triggered timer with an unrelated active manual SOS incident]")

        # 13. Repeated recovery requests
        t13 = must_ok("Test 13 seed legacy triggered timer", f"""
            INSERT INTO public.safe_timers (
                citizen_id, status, duration_seconds, expires_at,
                pin_window_expires_at, trigger_reason, triggered_at, incident_id
            ) VALUES (
                '{u9}', 'triggered', 60, NOW() - INTERVAL '3 minutes',
                NOW() - INTERVAL '150 seconds', 'pin_window_timeout', NOW() - INTERVAL '150 seconds', NULL
            ) RETURNING id;
        """)
        must_ok("Test 13 repeated recovery calls remain idempotent", f"""
            DO $$
            DECLARE r1 JSONB; r2 JSONB; r3 JSONB; v_cnt INTEGER; v_ev INTEGER;
            BEGIN
                r1 := public.reconcile_safe_timer_state('{u9}');
                r2 := public.reconcile_safe_timer_state('{u9}');
                r3 := public.trigger_safe_timer_atomic('{t13}', '{u9}', 'pin_window_timeout', FALSE);
                ASSERT (r1 ->> 'recovered')::BOOLEAN = TRUE;
                ASSERT (r2 ->> 'recovered')::BOOLEAN = FALSE;
                ASSERT (r3 ->> 'outcome') = 'already_triggered';
                ASSERT (r3 ->> 'duplicate_prevented')::BOOLEAN = TRUE;
                ASSERT (r1 -> 'active_incident' ->> 'id') = (r2 -> 'active_incident' ->> 'id');
                ASSERT (r1 -> 'active_incident' ->> 'id') = (r3 -> 'incident' ->> 'id');
                SELECT COUNT(*) INTO v_cnt FROM public.incidents WHERE citizen_id = '{u9}';
                ASSERT v_cnt = 1;
                SELECT COUNT(*) INTO v_ev FROM public.incident_events
                WHERE event_type = 'safe_timer_expired' AND metadata ->> 'timer_id' = '{t13}';
                ASSERT v_ev = 1;
            END $$;
        """)
        print("PASS [13. Repeated recovery requests]")

        # 14. Concurrent recovery requests
        t14 = must_ok("Test 14 seed legacy triggered timer", f"""
            INSERT INTO public.safe_timers (
                citizen_id, status, duration_seconds, expires_at,
                pin_window_expires_at, trigger_reason, triggered_at, incident_id
            ) VALUES (
                '{u10}', 'triggered', 60, NOW() - INTERVAL '3 minutes',
                NOW() - INTERVAL '150 seconds', 'pin_window_timeout', NOW() - INTERVAL '150 seconds', NULL
            ) RETURNING id;
        """)

        def concurrent_recover(_idx: int) -> dict:
            out = must_ok(
                f"Test 14 worker {_idx}",
                f"SELECT public.reconcile_safe_timer_state('{u10}');",
            )
            return json.loads(out)

        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            rec_results = list(pool.map(concurrent_recover, range(4)))

        recovered_flags = [r["recovered"] for r in rec_results]
        rec_inc_ids = {r["active_incident"]["id"] for r in rec_results}
        assert recovered_flags.count(True) == 1, f"Expected 1 recovery winner, got {recovered_flags}"
        assert len(rec_inc_ids) == 1, f"Expected 1 incident_id, got {rec_inc_ids}"
        rec_ev_cnt = must_ok("Test 14 single audit event", f"""
            SELECT COUNT(*) FROM public.incident_events
            WHERE event_type = 'safe_timer_expired' AND metadata ->> 'timer_id' = '{t14}';
        """)
        assert rec_ev_cnt == "1", f"Expected 1 safe_timer_expired event, got {rec_ev_cnt}"
        print("PASS [14. Concurrent recovery requests]")

        # 15. Normal Safe Timer trigger when an active incident already exists
        manual_inc_11 = must_ok("Test 15 seed active manual_sos for u11", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{u11}', 'active', 'manual_sos', 'unavailable')
            RETURNING id;
        """)
        t15 = must_ok("Test 15 start normal timer for u11", f"SELECT (public.start_safe_timer('{u11}', 60)).id;")
        rewind_timer_timestamps(t15, expires_at_sql="NOW() - INTERVAL '40 seconds'")
        must_ok("Test 15 move to expiry_pending and trigger with wrong PIN while manual SOS active", f"""
            UPDATE public.safe_timers SET status = 'expiry_pending' WHERE id = '{t15}';
            DO $$
            DECLARE v_res JSONB; v_t_status TEXT; v_t_inc UUID; v_cnt INTEGER;
            BEGIN
                v_res := public.trigger_safe_timer_atomic('{t15}', '{u11}', 'incorrect_pin', FALSE);
                ASSERT (v_res ->> 'outcome') = 'active_incident_conflict';
                ASSERT (v_res ->> 'triggered')::BOOLEAN = TRUE;
                ASSERT (v_res ->> 'incident_created')::BOOLEAN = FALSE;
                ASSERT (v_res ->> 'active_incident_conflict')::BOOLEAN = TRUE;
                ASSERT (v_res ->> 'conflicting_incident_id')::UUID = '{manual_inc_11}'::UUID;
                ASSERT jsonb_typeof(v_res -> 'incident') = 'null';

                SELECT status, incident_id INTO v_t_status, v_t_inc FROM public.safe_timers WHERE id = '{t15}';
                ASSERT v_t_status = 'triggered', 'Timer must leave expiry_pending so it cannot be cancelled later';
                ASSERT v_t_inc IS NULL, 'Timer must not link to unrelated manual SOS';

                SELECT COUNT(*) INTO v_cnt FROM public.incidents WHERE citizen_id = '{u11}' AND status = 'active';
                ASSERT v_cnt = 1;
            END $$;
        """)
        # Verify correct PIN cannot cancel it afterward
        must_fail(
            "Test 15 cannot cancel triggered timer after conflict",
            f"UPDATE public.safe_timers SET status = 'cancelled' WHERE id = '{t15}';",
            "terminal state triggered",
        )
        print("PASS [15. Normal Safe Timer trigger when an active incident already exists]")

        # 16. Legacy incident_events provenance recovery & backfill
        t16 = must_ok("Test 16 seed legacy timer + safe_timer incident without safe_timer_id", f"""
            INSERT INTO public.safe_timers (
                citizen_id, status, duration_seconds, expires_at,
                pin_window_expires_at, trigger_reason, triggered_at, incident_id
            ) VALUES (
                '{u12}', 'triggered', 60, NOW() - INTERVAL '3 minutes',
                NOW() - INTERVAL '150 seconds', 'pin_window_timeout', NOW() - INTERVAL '150 seconds', NULL
            ) RETURNING id;
        """)
        must_ok("Test 16 seed proven safe_timer incident without safe_timer_id & recover", f"""
            DO $$
            DECLARE v_inc_id UUID; v_res JSONB; v_backfilled UUID;
            BEGIN
                INSERT INTO public.incidents (citizen_id, status, trigger_source, safe_timer_id, location_status)
                VALUES ('{u12}', 'active', 'safe_timer', NULL, 'unavailable')
                RETURNING id INTO v_inc_id;

                INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
                VALUES (v_inc_id, '{u12}', 'system', 'incident_triggered', jsonb_build_object('timer_id', '{t16}'));

                v_res := public.reconcile_safe_timer_state('{u12}');
                ASSERT (v_res ->> 'recovered')::BOOLEAN = TRUE;
                ASSERT (v_res ->> 'active_incident_conflict')::BOOLEAN = FALSE;
                ASSERT (v_res -> 'latest_timer' ->> 'incident_id')::UUID = v_inc_id;

                SELECT safe_timer_id INTO v_backfilled FROM public.incidents WHERE id = v_inc_id;
                ASSERT v_backfilled = '{t16}'::UUID, 'Legacy incident safe_timer_id should be backfilled';
            END $$;
        """)
        print("PASS [16. Legacy incident_events provenance recovery & backfill]")

        # 17. Durable conflict persists after manual SOS resolution (no delayed duplicate SOS)
        manual_inc_13 = must_ok("Test 17 seed active manual_sos for u13", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{u13}', 'active', 'manual_sos', 'unavailable')
            RETURNING id;
        """)
        t17 = must_ok("Test 17 start Safe Timer for u13", f"SELECT (public.start_safe_timer('{u13}', 60)).id;")
        rewind_timer_timestamps(t17, expires_at_sql="NOW() - INTERVAL '40 seconds'")
        must_ok("Test 17 enter expiry_pending & advance deadline", f"UPDATE public.safe_timers SET status = 'expiry_pending' WHERE id = '{t17}';")
        rewind_timer_timestamps(t17, pin_window_sql="NOW() - INTERVAL '1 second'")
        must_ok("Test 17 trigger under conflict -> resolve manual SOS -> verify no delayed SOS", f"""
            DO $$
            DECLARE
                v_trig JSONB;
                v_rec1 JSONB;
                v_rec2 JSONB;
                v_tick1 JSONB;
                v_tick2 JSONB;
                v_trig_after JSONB;
                v_inc_cnt INTEGER;
                v_ev_cnt INTEGER;
                v_m_src TEXT;
                v_m_timer UUID;
                v_t_inc UUID;
                v_t_conf UUID;
            BEGIN
                -- Trigger while manual SOS is active
                v_trig := public.trigger_safe_timer_atomic('{t17}', '{u13}', 'pin_window_timeout', FALSE);
                ASSERT (v_trig ->> 'outcome') = 'active_incident_conflict';
                ASSERT (v_trig ->> 'active_incident_conflict')::BOOLEAN = TRUE;
                ASSERT (v_trig ->> 'conflicting_incident_id')::UUID = '{manual_inc_13}'::UUID;
                ASSERT (v_trig -> 'timer' ->> 'conflict_incident_id')::UUID = '{manual_inc_13}'::UUID;
                ASSERT (v_trig -> 'timer' ->> 'conflict_recorded_at') IS NOT NULL;

                -- Admin resolves the manual SOS incident
                PERFORM public.admin_close_incident('{manual_inc_13}', 'resolved', 'Citizen confirmed safe', '{admin_u}');

                -- Repeated reconciliation after resolution must NOT create a new SOS
                v_rec1 := public.reconcile_safe_timer_state('{u13}');
                v_rec2 := public.reconcile_safe_timer_state('{u13}');
                ASSERT (v_rec1 ->> 'recovered')::BOOLEAN = FALSE;
                ASSERT (v_rec1 ->> 'active_incident_conflict')::BOOLEAN = FALSE;
                ASSERT (v_rec1 ->> 'historical_incident_conflict')::BOOLEAN = TRUE;
                ASSERT (v_rec1 ->> 'conflicting_incident_id')::UUID = '{manual_inc_13}'::UUID;
                ASSERT (v_rec1 ->> 'conflicting_incident_status') = 'resolved';
                ASSERT jsonb_typeof(v_rec1 -> 'active_incident') = 'null';
                ASSERT v_rec1 -> 'latest_timer' = v_rec2 -> 'latest_timer';

                -- Repeated backup ticks after resolution must NOT create a new SOS
                v_tick1 := public.backup_tick_safe_timers();
                v_tick2 := public.backup_tick_safe_timers();
                ASSERT (v_tick1 ->> 'triggered_count')::INTEGER = 0;
                ASSERT (v_tick1 ->> 'recovered_count')::INTEGER = 0;
                ASSERT (v_tick2 ->> 'triggered_count')::INTEGER = 0;

                -- Direct trigger retry reports historical conflict without creating incident
                v_trig_after := public.trigger_safe_timer_atomic('{t17}', '{u13}', 'pin_window_timeout', FALSE);
                ASSERT (v_trig_after ->> 'outcome') = 'already_recorded_conflict';
                ASSERT (v_trig_after ->> 'incident_created')::BOOLEAN = FALSE;
                ASSERT (v_trig_after ->> 'active_incident_conflict')::BOOLEAN = FALSE;
                ASSERT (v_trig_after ->> 'historical_incident_conflict')::BOOLEAN = TRUE;
                ASSERT jsonb_typeof(v_trig_after -> 'incident') = 'null';

                -- Verify original manual SOS and timer state are completely clean
                SELECT COUNT(*) INTO v_inc_cnt FROM public.incidents WHERE citizen_id = '{u13}';
                ASSERT v_inc_cnt = 1, 'No delayed duplicate incident may be created';
                SELECT trigger_source, safe_timer_id INTO v_m_src, v_m_timer FROM public.incidents WHERE id = '{manual_inc_13}';
                ASSERT v_m_src = 'manual_sos' AND v_m_timer IS NULL;
                SELECT COUNT(*) INTO v_ev_cnt FROM public.incident_events WHERE incident_id = '{manual_inc_13}' AND event_type = 'safe_timer_expired';
                ASSERT v_ev_cnt = 0;
                SELECT incident_id, conflict_incident_id INTO v_t_inc, v_t_conf FROM public.safe_timers WHERE id = '{t17}';
                ASSERT v_t_inc IS NULL AND v_t_conf = '{manual_inc_13}'::UUID;
            END $$;
        """)
        print("PASS [17. Durable conflict persists after manual SOS resolution without delayed SOS]")

        # 18. Cross-citizen incidents.safe_timer_id rejected on INSERT and backfill UPDATE
        t18_u14 = must_ok("Test 18 start timer for u14", f"SELECT (public.start_safe_timer('{u14}', 60)).id;")
        must_fail(
            "Test 18a reject INSERT referencing another citizen's safe_timer_id",
            f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, safe_timer_id, location_status)
            VALUES ('{u14}', 'active', 'safe_timer', '{t17}', 'unavailable');
            """,
            "does not match Safe Timer owner",
        )
        u14_inc = must_ok("Test 18b create u14 safe_timer incident without safe_timer_id", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, safe_timer_id, location_status)
            VALUES ('{u14}', 'active', 'safe_timer', NULL, 'unavailable')
            RETURNING id;
        """)
        must_fail(
            "Test 18c reject backfill UPDATE referencing another citizen's safe_timer_id",
            f"UPDATE public.incidents SET safe_timer_id = '{t17}' WHERE id = '{u14_inc}';",
            "does not match Safe Timer owner",
        )
        must_ok("Test 18d valid same-citizen backfill succeeds", f"""
            UPDATE public.incidents SET safe_timer_id = '{t18_u14}' WHERE id = '{u14_inc}';
        """)
        print("PASS [18. Cross-citizen incidents.safe_timer_id rejected on INSERT & backfill UPDATE]")

        print("\nALL 18 POSTGRESQL SAFE TIMER RELIABILITY TESTS PASSED!")
        return 0
    finally:
        subprocess.run(
            [PG_CTL, "-D", str(pgdata), "stop", "-m", "immediate"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        shutil.rmtree(tmpdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
