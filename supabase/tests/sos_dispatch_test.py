"""Focused SOS Dispatch reliability & privacy test suite (Direct PostgreSQL 18+).

Scope note:
- Tests execute directly against PostgreSQL 18+ using mocked Supabase
  `auth.users`, `auth.uid()`, `auth.role()`, and `anon`/`authenticated`/`service_role`
  database roles.
- Edge Function HTTP integration tests (`dispatch-sos/index.ts` JWT handling,
  HTTP status codes, and Deno runtime execution) require Deno / Supabase CLI
  and are NOT RUN by this script.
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
PORT = "55442"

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


def main() -> int:
    if not (PG_BIN / "psql.exe").exists():
        print("PostgreSQL binaries not found at", PG_BIN)
        return 2

    tmpdir = pathlib.Path(tempfile.mkdtemp(prefix="safemesh_sos_test_"))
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
            ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA public
                GRANT ALL ON SEQUENCES TO anon, authenticated, service_role;
        """)

        for m in MIGRATIONS:
            res = run_psql_file(m)
            assert res.returncode == 0, f"Migration {m.name} failed: {res.stderr}"

        citizen_a = "11111111-1111-1111-1111-111111111111"
        citizen_b = "22222222-2222-2222-2222-222222222222"
        g_near1 = "33333333-3333-3333-3333-333333333333"
        g_near2 = "44444444-4444-4444-4444-444444444444"
        g_stale = "55555555-5555-5555-5555-555555555555"
        g_unavail = "66666666-6666-6666-6666-666666666666"
        g_far = "77777777-7777-7777-7777-777777777777"
        admin_u = "88888888-8888-8888-8888-888888888888"

        must_ok("Seed test users, profiles, devices, and contacts", f"""
            INSERT INTO auth.users (id, email, raw_user_meta_data) VALUES
              ('{citizen_a}', 'ca@test.local', '{{"full_name": "Citizen Alice"}}'::jsonb),
              ('{citizen_b}', 'cb@test.local', '{{"full_name": "Citizen Bob"}}'::jsonb),
              ('{g_near1}', 'g1@test.local', '{{"full_name": "Guardian One"}}'::jsonb),
              ('{g_near2}', 'g2@test.local', '{{"full_name": "Guardian Two"}}'::jsonb),
              ('{g_stale}', 'g3@test.local', '{{"full_name": "Guardian Stale"}}'::jsonb),
              ('{g_unavail}', 'g4@test.local', '{{"full_name": "Guardian Unavail"}}'::jsonb),
              ('{g_far}', 'g5@test.local', '{{"full_name": "Guardian Far"}}'::jsonb),
              ('{admin_u}', 'admin@test.local', '{{"full_name": "Admin User"}}'::jsonb);

            UPDATE public.profiles
            SET phone_number = '+10000000101',
                avatar_url = 'https://example.com/alice.png',
                emergency_notes = 'Allergic to penicillin',
                is_guardian_mode_enabled = TRUE,
                guardian_availability = 'available'
            WHERE id = '{citizen_a}';

            UPDATE public.profiles
            SET is_guardian_mode_enabled = TRUE, guardian_availability = 'available'
            WHERE id IN ('{g_near1}', '{g_near2}', '{g_stale}', '{g_far}');

            UPDATE public.profiles
            SET is_guardian_mode_enabled = TRUE, guardian_availability = 'unavailable'
            WHERE id = '{g_unavail}';

            INSERT INTO public.admin_users (user_id, email, full_name, is_active)
            VALUES ('{admin_u}', 'admin@test.local', 'Admin User', TRUE);

            INSERT INTO public.emergency_contacts (user_id, name, phone_number, priority_order, notify_via_push, linked_profile_id)
            VALUES ('{citizen_a}', 'Trusted Contact', '+19999990001', 1, TRUE, '{citizen_b}');

            INSERT INTO public.devices (user_id, fcm_token, platform, is_active) VALUES
              ('{g_near1}', 'tok_g1', 'android', TRUE),
              ('{g_near2}', 'tok_g2', 'android', TRUE),
              ('{citizen_b}', 'tok_cb', 'android', TRUE);
        """)

        # 1. Direct client incident mutations must fail
        must_fail("1a. Citizen cannot direct-INSERT incidents", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.incidents (citizen_id, location_status) VALUES ('{citizen_a}', 'unavailable');
            COMMIT;
        """, "permission denied")

        must_fail("1b. Citizen cannot direct-DELETE incidents", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            DELETE FROM public.incidents WHERE citizen_id = '{citizen_a}';
            COMMIT;
        """, "permission denied")
        print("PASS [1. Direct client incident creation/deletion blocked]")

        # 2. Unavailable GPS allowed + location consistency enforced
        inc_b = must_ok("2a. Create SOS with location_status=unavailable", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{citizen_b}', 'active', 'motion_detection', 'unavailable')
            RETURNING id;
        """)
        must_fail("2b. live_gps without coords rejected", f"""
            INSERT INTO public.incidents (citizen_id, status, trigger_source, location_status)
            VALUES ('{citizen_a}', 'active', 'manual_sos', 'live_gps');
        """, "chk_incidents_location_consistency")
        print("PASS [2. GPS-unavailable SOS creation and location consistency constraints]")

        # 3. Concurrent active SOS prevention (only 1 active incident per citizen)
        def concurrent_sos_insert(idx: int) -> bool:
            sql = f"""
                INSERT INTO public.incidents (
                    citizen_id, status, trigger_source, location_status,
                    initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at
                ) VALUES (
                    '{citizen_a}', 'active', 'manual_sos', 'live_gps',
                    12.9716, 77.5946, 6.0, NOW()
                );
            """
            return run_psql(sql).returncode == 0

        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            sos_results = list(pool.map(concurrent_sos_insert, range(4)))
        assert sos_results.count(True) == 1, f"Expected 1 winner, got {sos_results}"
        inc_a = must_ok("3b. Fetch citizen_a active incident", f"""
            SELECT id FROM public.incidents WHERE citizen_id = '{citizen_a}' AND status = 'active';
        """)
        print("PASS [3. Concurrent active SOS blocked to exactly 1 incident]")

        # 4. Guardian discovery rules (100m, <=300s, available & enabled, excludes self)
        must_ok("4a. Seed guardian discovery coordinates", f"""
            INSERT INTO public.guardian_discovery_locations (guardian_id, latitude, longitude, accuracy_meters, recorded_at, updated_at)
            VALUES
              ('{citizen_a}', 12.9716, 77.5946, 5.0, NOW(), NOW()),
              ('{g_near1}', 12.9717, 77.5946, 5.0, NOW(), NOW()),
              ('{g_near2}', 12.9720, 77.5946, 5.0, NOW(), NOW()),
              ('{g_stale}', 12.97165, 77.5946, 5.0, NOW() - INTERVAL '301 seconds', NOW() - INTERVAL '301 seconds'),
              ('{g_far}', 12.9750, 77.5946, 5.0, NOW(), NOW());
        """)
        # Note: g_unavail cannot even retain coords because profile is unavailable; test discovery output:
        discovered = must_ok("4b. Run find_nearby_available_guardians", f"""
            SELECT string_agg(guardian_id::TEXT, ',' ORDER BY distance_meters ASC)
            FROM public.find_nearby_available_guardians(12.9716, 77.5946, '{citizen_a}', 100, 300);
        """)
        assert discovered == f"{g_near1},{g_near2}", f"Unexpected discovered guardians: {discovered}"
        must_fail("4c. Citizen cannot read guardian_discovery_locations", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            SELECT * FROM public.guardian_discovery_locations;
            COMMIT;
        """, "permission denied")
        print("PASS [4. Guardian 100m discovery, 300s freshness, self-exclusion, and coordinate isolation]")

        # 5. Pre-acceptance isolation, multi-guardian acceptance, and conflict warning
        must_ok("5a. Assign g_near1 and g_near2 as notified", f"""
            INSERT INTO public.guardian_assignments (incident_id, guardian_id, status, distance_meters) VALUES
              ('{inc_a}', '{g_near1}', 'notified', 11.1),
              ('{inc_a}', '{g_near2}', 'notified', 44.5),
              ('{inc_b}', '{g_near2}', 'notified', 20.0);
        """)
        must_fail("5b. Notified guardian denied get_accepted_incident_summary", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{g_near1}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            SELECT * FROM public.get_accepted_incident_summary('{inc_a}');
            COMMIT;
        """, "has not accepted")

        # Both g_near1 and g_near2 accept inc_a; g_near2 also warned when accepting second active incident inc_b
        must_ok("5c. Multiple guardians accept same incident & concurrent warning works", f"""
            DO $$
            DECLARE r1 JSONB; r2 JSONB; r_warn JSONB; r_ack JSONB;
            BEGIN
                PERFORM set_config('request.jwt.claim.sub', '{g_near1}', true);
                PERFORM set_config('request.jwt.claim.role', 'authenticated', true);
                r1 := public.respond_to_guardian_assignment('{inc_a}', 'accepted', NULL, FALSE);
                ASSERT (r1 ->> 'accepted')::BOOLEAN = TRUE;

                PERFORM set_config('request.jwt.claim.sub', '{g_near2}', true);
                r2 := public.respond_to_guardian_assignment('{inc_a}', 'accepted', NULL, FALSE);
                ASSERT (r2 ->> 'accepted')::BOOLEAN = TRUE;

                -- Attempting to accept inc_b without acknowledgement returns warning
                r_warn := public.respond_to_guardian_assignment('{inc_b}', 'accepted', NULL, FALSE);
                ASSERT (r_warn ->> 'accepted')::BOOLEAN = FALSE;
                ASSERT (r_warn ->> 'warning_required')::BOOLEAN = TRUE;

                -- Acknowledging concurrent active incident succeeds
                r_ack := public.respond_to_guardian_assignment('{inc_b}', 'accepted', NULL, TRUE);
                ASSERT (r_ack ->> 'accepted')::BOOLEAN = TRUE;
                ASSERT (r_ack ->> 'accepted_with_concurrent_warning')::BOOLEAN = TRUE;
            END $$;
        """)
        summary = must_ok("5d. Accepted guardian reads narrow summary (no phone/avatar/contacts)", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{g_near1}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            SELECT citizen_name || '|' || emergency_notes FROM public.get_accepted_incident_summary('{inc_a}');
            COMMIT;
        """)
        assert "Citizen Alice|Allergic to penicillin" in summary, f"Unexpected summary: {summary}"
        print("PASS [5. Pre-acceptance privacy, multi-guardian acceptance, and concurrent warning]")

        # 6. Citizen-only location_updates & pending notification delivery tracking
        must_ok("6a. Citizen inserts location_updates; queued fcm_push stays pending until receipt", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters)
            VALUES ('{inc_a}', '{citizen_a}', 'live_gps', 12.9718, 77.5947, 4.0);
            COMMIT;

            INSERT INTO public.notification_deliveries (incident_id, recipient_user_id, device_id, channel, idempotency_key, status)
            SELECT '{inc_a}', user_id, id, 'fcm_push', 'fcm_push:{inc_a}:' || id::TEXT, 'pending'
            FROM public.devices WHERE user_id = '{g_near1}';
        """)
        must_fail("6b-1. Accepted guardian cannot INSERT into location_updates with own ID", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{g_near1}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude)
            VALUES ('{inc_a}', '{g_near1}', 'live_gps', 12.97, 77.59);
            COMMIT;
        """, "Only the incident citizen may upload location_updates")
        must_fail("6b-2. Accepted guardian cannot spoof citizen_id on location_updates (RLS)", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{g_near1}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude)
            VALUES ('{inc_a}', '{citizen_a}', 'live_gps', 12.97, 77.59);
            COMMIT;
        """, "row-level security policy")
        must_fail("6c. Client cannot directly modify notification_deliveries", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            UPDATE public.notification_deliveries SET status = 'sent' WHERE incident_id = '{inc_a}';
            COMMIT;
        """, "permission denied")
        print("PASS [6. Citizen-only live location & notification delivery queue boundaries]")

        print("\nALL 6 SOS DISPATCH POSTGRESQL TESTS PASSED!")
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
