"""Focused Migration 006 existing-data safety & actor validation tests (PostgreSQL 18+).

Tests:
1. Backfilling one existing initial location row while preserving subsequent live location rows.
2. Handling ambiguous pre-existing initial location rows without guessing.
3. Handling pre-existing duplicate incident_triggered audit events without deleting/rewriting
   history while still enforcing future uniqueness.
4. Rejecting invalid actor_id / actor_role combinations and non-service-role callers.
5. Accepting valid citizen and system actor cases.
6. Concurrent retries produce exactly one initial event and one initial location record.
7. Subsequent live location updates remain unrestricted (while client is_initial=TRUE is blocked).
8. Backdated created_at duplicate insert in legacy-duplicate cutover mode is still rejected by trigger.
9. Concurrent insert attempted during Migration 006 cutover lock blocks and is rejected once lock releases.
"""

import concurrent.futures
import json
import pathlib
import shutil
import subprocess
import sys
import tempfile
import time

PG_BIN = pathlib.Path(r"C:\Program Files\PostgreSQL\18\bin")
INITDB = str(PG_BIN / "initdb.exe")
PG_CTL = str(PG_BIN / "pg_ctl.exe")
PSQL = str(PG_BIN / "psql.exe")
PORT = "55444"

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
MIGRATIONS_001_005 = [
    REPO_ROOT / "supabase/migrations/20261224000001_init_schema.sql",
    REPO_ROOT / "supabase/migrations/20261224000002_rls_and_privileges.sql",
    REPO_ROOT / "supabase/migrations/20261224000003_triggers_and_security_rpcs.sql",
    REPO_ROOT / "supabase/migrations/20261224000004_safe_timer_atomic_trigger_and_recovery.sql",
    REPO_ROOT / "supabase/migrations/20261224000005_safe_timer_incident_ownership_and_recovery.sql",
]
MIGRATION_006 = REPO_ROOT / "supabase/migrations/20261224000006_sos_initial_records_idempotency.sql"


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


def main() -> int:
    tmpdir = pathlib.Path(tempfile.mkdtemp(prefix="safemesh_m006_test_"))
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
            ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA public
                GRANT ALL ON TABLES TO anon, authenticated, service_role;
        """)

        # Apply ONLY migrations 001..005 first to simulate pre-006 production data
        for m in MIGRATIONS_001_005:
            res = run_psql_file(m)
            assert res.returncode == 0, f"Migration {m.name} failed: {res.stderr}"

        u_backfill = "11111111-1111-1111-1111-111111111111"
        u_ambig = "22222222-2222-2222-2222-222222222222"
        u_dup_audit = "33333333-3333-3333-3333-333333333333"
        u_actor = "44444444-4444-4444-4444-444444444444"
        u_sys1 = "55555555-5555-5555-5555-555555555555"
        u_sys2 = "66666666-6666-6666-6666-666666666666"
        u_conc = "77777777-7777-7777-7777-777777777777"
        other_u = "88888888-8888-8888-8888-888888888888"

        must_ok("Seed pre-006 users", f"""
            INSERT INTO auth.users (id, email, raw_user_meta_data) VALUES
              ('{u_backfill}', 'u1@t.local', '{{"full_name":"U1"}}'::jsonb),
              ('{u_ambig}', 'u2@t.local', '{{"full_name":"U2"}}'::jsonb),
              ('{u_dup_audit}', 'u3@t.local', '{{"full_name":"U3"}}'::jsonb),
              ('{u_actor}', 'u4@t.local', '{{"full_name":"U4"}}'::jsonb),
              ('{u_sys1}', 'u5@t.local', '{{"full_name":"U5"}}'::jsonb),
              ('{u_sys2}', 'u6@t.local', '{{"full_name":"U6"}}'::jsonb),
              ('{u_conc}', 'u7@t.local', '{{"full_name":"U7"}}'::jsonb),
              ('{other_u}', 'other@t.local', '{{"full_name":"Other"}}'::jsonb);
        """)

        # Seed pre-006 data:
        # (a) u_backfill: 1 initial snapshot + 2 subsequent live location rows
        inc_bf = must_ok("Seed u_backfill incident", f"""
            INSERT INTO public.incidents (
                citizen_id, status, trigger_source, location_status,
                initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at
            ) VALUES (
                '{u_backfill}', 'active', 'manual_sos', 'live_gps',
                12.9716, 77.5946, 5.0, '2026-12-24T10:00:00Z'::timestamptz
            ) RETURNING id;
        """)
        lu_init_id = must_ok("Seed u_backfill initial & live location_updates", f"""
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at)
            VALUES ('{inc_bf}', '{u_backfill}', 'live_gps', 12.9716, 77.5946, 5.0, '2026-12-24T10:00:00Z'::timestamptz)
            RETURNING id;
        """)
        must_ok("Seed u_backfill subsequent live updates", f"""
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at)
            VALUES
              ('{inc_bf}', '{u_backfill}', 'live_gps', 12.9720, 77.5950, 4.0, '2026-12-24T10:00:10Z'::timestamptz),
              ('{inc_bf}', '{u_backfill}', 'live_gps', 12.9725, 77.5955, 6.0, '2026-12-24T10:00:20Z'::timestamptz);
        """)

        # (b) u_ambig: 2 identical pre-existing initial rows (ambiguous)
        inc_ambig = must_ok("Seed u_ambig incident with duplicate matching location rows", f"""
            INSERT INTO public.incidents (
                citizen_id, status, trigger_source, location_status,
                initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at
            ) VALUES (
                '{u_ambig}', 'active', 'manual_sos', 'live_gps',
                13.0000, 77.6000, 8.0, '2026-12-24T10:05:00Z'::timestamptz
            ) RETURNING id;
        """)
        must_ok("Seed ambiguous duplicate location rows", f"""
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at)
            VALUES
              ('{inc_ambig}', '{u_ambig}', 'live_gps', 13.0000, 77.6000, 8.0, '2026-12-24T10:05:00Z'::timestamptz),
              ('{inc_ambig}', '{u_ambig}', 'live_gps', 13.0000, 77.6000, 8.0, '2026-12-24T10:05:00Z'::timestamptz);
        """)

        # (c) u_dup_audit: 2 pre-existing duplicate incident_triggered events
        inc_dup = must_ok("Seed u_dup_audit incident & duplicate incident_triggered events", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{u_dup_audit}', 'active', 'manual_sos', 'unavailable')
            RETURNING id;
        """)
        must_ok("Insert pre-006 duplicate incident_triggered audit rows", f"""
            INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata, created_at)
            VALUES
              ('{inc_dup}', '{u_dup_audit}', 'citizen', 'incident_triggered', '{{"seq":1}}'::jsonb, '2026-12-24T10:00:00Z'::timestamptz),
              ('{inc_dup}', '{u_dup_audit}', 'citizen', 'incident_triggered', '{{"seq":2}}'::jsonb, '2026-12-24T10:00:01Z'::timestamptz);
        """)

        # NOW apply Migration 006 onto the pre-populated database
        m6_res = run_psql_file(MIGRATION_006)
        assert m6_res.returncode == 0, f"Migration 006 failed on existing data:\n{m6_res.stderr}"
        assert "skipped 1 incident(s) with multiple identical initial location_updates" in m6_res.stderr, m6_res.stderr
        assert "detected 1 incident(s) with pre-existing duplicate incident_triggered events" in m6_res.stderr, m6_res.stderr

        # Test 1: Backfill marked ONLY the 1 verified initial location row & preserved live rows
        bf_check = must_ok("Test 1 check backfill counts", f"""
            SELECT (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '{inc_bf}' AND is_initial = TRUE) || ',' ||
                   (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '{inc_bf}' AND is_initial = FALSE) || ',' ||
                   (SELECT is_initial::TEXT FROM public.location_updates WHERE id = '{lu_init_id}');
        """)
        assert bf_check == "1,2,true", f"Unexpected backfill state: {bf_check}"
        must_fail("Test 1 immutability trigger re-enabled after migration", f"""
            UPDATE public.location_updates SET latitude = 0 WHERE id = '{lu_init_id}';
        """, "immutable")
        print("PASS [1. Backfill verified initial location row while preserving live rows & immutability]")

        # Test 2: Ambiguous duplicate location rows were NOT guessed and do not receive a 3rd row
        ambig_check = must_ok("Test 2 check ambiguous rows left untouched & RPC skips duplicate", f"""
            SELECT (public.ensure_sos_initial_records('{inc_ambig}', '{u_ambig}', 'citizen', '{{}}'::jsonb) ->> 'location_inserted')::TEXT || ',' ||
                   (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '{inc_ambig}' AND is_initial = TRUE) || ',' ||
                   (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '{inc_ambig}');
        """)
        assert ambig_check == "false,0,2", f"Unexpected ambiguous state: {ambig_check}"
        print("PASS [2. Ambiguous pre-existing location rows skipped safely without guessing]")

        # Test 3: Pre-existing duplicate audit events preserved, 3rd duplicate rejected, new incident uniqueness enforced
        dup_cnt = must_ok("Test 3a verify historical duplicates preserved", f"""
            SELECT COUNT(*) FROM public.incident_events WHERE incident_id = '{inc_dup}' AND event_type = 'incident_triggered';
        """)
        assert dup_cnt == "2", f"Historical audit rows must not be deleted, got {dup_cnt}"

        must_fail("Test 3b reject 3rd incident_triggered on legacy duplicated incident", f"""
            INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type)
            VALUES ('{inc_dup}', '{u_dup_audit}', 'citizen', 'incident_triggered');
        """, "Duplicate incident_triggered event")

        inc_new = must_ok("Test 3c create new incident for future uniqueness check", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{u_actor}', 'active', 'manual_sos', 'unavailable')
            RETURNING id;
        """)
        must_ok("Test 3d valid citizen actor inserts initial event", f"""
            SELECT public.ensure_sos_initial_records('{inc_new}', '{u_actor}', 'citizen', '{{}}'::jsonb);
        """)
        must_fail("Test 3e direct duplicate incident_triggered on new incident rejected", f"""
            INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type)
            VALUES ('{inc_new}', '{u_actor}', 'citizen', 'incident_triggered');
        """)
        must_fail("Test 3f backdated created_at before cutover still rejected by trigger", f"""
            INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, created_at)
            VALUES ('{inc_new}', '{u_actor}', 'citizen', 'incident_triggered', '2020-01-01T00:00:00Z'::timestamptz);
        """, "Duplicate incident_triggered event")
        print("PASS [3. Pre-existing duplicate audit events preserved & future uniqueness enforced (incl. backdated created_at)]")

        # Test 4: Invalid actor_id / actor_role & non-service-role rejected
        inc_sys1 = must_ok("Seed inc_sys1", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{u_sys1}', 'active', 'safe_timer', 'unavailable')
            RETURNING id;
        """)
        must_fail("Test 4a reject citizen role with NULL actor_id", f"""
            SELECT public.ensure_sos_initial_records('{inc_sys1}', NULL, 'citizen', '{{}}'::jsonb);
        """, "Invalid citizen actor_id")
        must_fail("Test 4b reject citizen role with wrong user actor_id", f"""
            SELECT public.ensure_sos_initial_records('{inc_sys1}', '{other_u}', 'citizen', '{{}}'::jsonb);
        """, "Invalid citizen actor_id")
        must_fail("Test 4c reject system role with unrelated user actor_id", f"""
            SELECT public.ensure_sos_initial_records('{inc_sys1}', '{other_u}', 'system', '{{}}'::jsonb);
        """, "Invalid system actor_id")
        must_fail("Test 4d reject disallowed actor_role guardian", f"""
            SELECT public.ensure_sos_initial_records('{inc_sys1}', '{u_sys1}', 'guardian', '{{}}'::jsonb);
        """, "Invalid actor_role")
        must_fail("Test 4e reject authenticated role calling RPC directly", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{u_sys1}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            SELECT public.ensure_sos_initial_records('{inc_sys1}', '{u_sys1}', 'citizen', '{{}}'::jsonb);
            COMMIT;
        """, "permission denied")
        print("PASS [4. Invalid actor_id / actor_role and non-service-role calls rejected]")

        # Test 5: Valid citizen and system actor cases succeed
        inc_sys2 = must_ok("Seed inc_sys2", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{u_sys2}', 'active', 'safe_timer', 'unavailable')
            RETURNING id;
        """)
        res_sys_null = json.loads(must_ok("Test 5a system role with NULL actor_id", f"""
            SELECT public.ensure_sos_initial_records('{inc_sys1}', NULL, 'system', '{{}}'::jsonb);
        """))
        res_sys_own = json.loads(must_ok("Test 5b system role with citizen own actor_id", f"""
            SELECT public.ensure_sos_initial_records('{inc_sys2}', '{u_sys2}', 'system', '{{}}'::jsonb);
        """))
        assert res_sys_null["event_inserted"] is True
        assert res_sys_own["event_inserted"] is True
        print("PASS [5. Valid citizen and system (NULL & own citizen_id) actor cases accepted]")

        # Test 6: Concurrent retries produce exactly 1 initial event & 1 initial location record
        inc_conc = must_ok("Seed inc_conc", f"""
            INSERT INTO public.incidents (
                citizen_id, status, trigger_source, location_status,
                initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at
            ) VALUES (
                '{u_conc}', 'active', 'manual_sos', 'live_gps',
                12.9800, 77.5800, 5.0, NOW()
            ) RETURNING id;
        """)

        def worker(_idx: int) -> dict:
            out = must_ok(
                f"Test 6 worker {_idx}",
                f"SELECT public.ensure_sos_initial_records('{inc_conc}', '{u_conc}', 'citizen', '{{}}'::jsonb);",
            )
            return json.loads(out)

        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            conc_res = list(pool.map(worker, range(4)))

        assert [r["event_inserted"] for r in conc_res].count(True) == 1
        assert [r["location_inserted"] for r in conc_res].count(True) == 1
        conc_counts = must_ok("Test 6 verify single initial event & location", f"""
            SELECT (SELECT COUNT(*) FROM public.incident_events WHERE incident_id = '{inc_conc}' AND event_type = 'incident_triggered') || ',' ||
                   (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '{inc_conc}' AND is_initial = TRUE);
        """)
        assert conc_counts == "1,1", f"Expected 1,1 got {conc_counts}"
        print("PASS [6. Concurrent retries produce exactly 1 initial event and 1 initial location record]")

        # Test 7: Subsequent live location updates remain unrestricted; client is_initial=TRUE blocked
        must_ok("Test 7a Citizen inserts multiple live location updates", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{u_conc}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters)
            VALUES
              ('{inc_conc}', '{u_conc}', 'live_gps', 12.9805, 77.5805, 4.0),
              ('{inc_conc}', '{u_conc}', 'live_gps', 12.9810, 77.5810, 4.0);
            COMMIT;
        """)
        must_fail("Test 7b Citizen cannot forge is_initial = TRUE", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{u_conc}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude, is_initial)
            VALUES ('{inc_conc}', '{u_conc}', 'live_gps', 12.9815, 77.5815, TRUE);
            COMMIT;
        """, "Only server-side SOS dispatch may set is_initial = TRUE")
        live_cnt = must_ok("Test 7c verify live rows count", f"""
            SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '{inc_conc}' AND is_initial = FALSE;
        """)
        assert live_cnt == "2"
        print("PASS [7. Subsequent live location updates unrestricted & client is_initial=TRUE blocked]")

        # Test 8: Concurrent insert during Migration 006 cutover lock cannot slip between scan & trigger install
        # Simulate a clean pre-006 transaction in a fresh DB on same cluster or drop & re-apply Section 2 under lock:
        # We spin a second schema/table or re-run Migration 006 in a fresh database `cutover_race_db`
        must_ok("Test 8a create cutover_race_db", "CREATE DATABASE cutover_race_db;")

        def run_db_sql(db: str, sql: str) -> subprocess.CompletedProcess:
            return subprocess.run(
                [PSQL, "-h", "127.0.0.1", "-p", PORT, "-U", "postgres", "-d", db, "-X", "-q", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
                input=sql,
                text=True,
                capture_output=True,
            )

        def run_db_file(db: str, path: pathlib.Path) -> subprocess.CompletedProcess:
            return subprocess.run(
                [PSQL, "-h", "127.0.0.1", "-p", PORT, "-U", "postgres", "-d", db, "-X", "-v", "ON_ERROR_STOP=1", "-f", str(path)],
                text=True,
                capture_output=True,
            )

        assert run_db_sql("cutover_race_db", """
            DO $$
            BEGIN
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN CREATE ROLE anon NOLOGIN NOINHERIT; END IF;
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN CREATE ROLE authenticated NOLOGIN NOINHERIT; END IF;
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN CREATE ROLE service_role NOLOGIN NOINHERIT BYPASSRLS; END IF;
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
        """).returncode == 0
        for m in MIGRATIONS_001_005:
            assert run_db_file("cutover_race_db", m).returncode == 0

        race_u = "99999999-9999-9999-9999-999999999999"
        race_inc = run_db_sql("cutover_race_db", f"""
            INSERT INTO auth.users (id, email, raw_user_meta_data) VALUES ('{race_u}', 'race@t.local', '{{"full_name":"Race"}}'::jsonb);
            WITH ins AS (
                INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
                VALUES ('{race_u}', 'active', 'manual_sos', 'unavailable')
                RETURNING id
            )
            INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type)
            SELECT id, '{race_u}', 'citizen', 'incident_triggered' FROM ins
            RETURNING incident_id;
        """).stdout.strip()
        assert race_inc

        # Connection A runs Migration 006 inside an explicit transaction and holds the transaction open briefly
        m6_sql = MIGRATION_006.read_text(encoding="utf-8")
        mig_script = f"BEGIN;\n{m6_sql}\nSELECT pg_sleep(0.8);\nCOMMIT;\n"

        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            fut_mig = pool.submit(run_db_sql, "cutover_race_db", mig_script)
            time.sleep(0.25)  # Ensure Connection A has acquired SHARE ROW EXCLUSIVE lock on incident_events
            fut_race_ins = pool.submit(
                run_db_sql,
                "cutover_race_db",
                f"""
                INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, created_at)
                VALUES ('{race_inc}', '{race_u}', 'citizen', 'incident_triggered', '2020-01-01T00:00:00Z'::timestamptz);
                """,
            )
            res_mig = fut_mig.result()
            res_race_ins = fut_race_ins.result()

        assert res_mig.returncode == 0, f"Migration 006 failed in concurrent test: {res_mig.stderr}"
        assert res_race_ins.returncode != 0, "Concurrent duplicate insert must be blocked and rejected!"
        race_cnt = run_db_sql(
            "cutover_race_db",
            f"SELECT COUNT(*) FROM public.incident_events WHERE incident_id = '{race_inc}' AND event_type = 'incident_triggered';",
        ).stdout.strip()
        assert race_cnt == "1", f"Expected 1 incident_triggered event, got {race_cnt}"
        print("PASS [8. Concurrent insert during Migration 006 cutover lock blocked & rejected]")

        print("\nALL 8 MIGRATION 006 SAFETY TESTS PASSED!")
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
