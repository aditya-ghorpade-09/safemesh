"""Focused location_updates validation & rate-limit test suite (PostgreSQL 18+).

Scope note:
- Executes directly against ephemeral PostgreSQL 18+ using all migrations
  (001-008) and mocked Supabase `auth.users`, `auth.uid()`, `auth.role()`,
  and `anon`/`authenticated`/`service_role` database roles.
- Tests direct authenticated client INSERTs, RLS, CHECK constraints,
  trigger timestamp/freshness rules, initial-record protection, and
  concurrent rate limiting.
"""

import concurrent.futures
import pathlib
import shutil
import subprocess
import sys
import tempfile

PG_BIN = pathlib.Path(r"C:\Program Files\PostgreSQL\18\bin")
INITDB = str(PG_BIN / "initdb.exe")
PG_CTL = str(PG_BIN / "pg_ctl.exe")
PSQL = str(PG_BIN / "psql.exe")
PORT = "55446"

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

    tmpdir = pathlib.Path(tempfile.mkdtemp(prefix="safemesh_loc_val_"))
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
        citizen_c = "33333333-3333-3333-3333-333333333333"
        citizen_rl = "44444444-4444-4444-4444-444444444444"
        citizen_backdate = "55555555-5555-5555-5555-555555555555"

        must_ok("Seed test users & active/closed incidents", f"""
            INSERT INTO auth.users (id, email) VALUES
              ('{citizen_a}', 'a@test.local'),
              ('{citizen_b}', 'b@test.local'),
              ('{citizen_c}', 'c@test.local'),
              ('{citizen_rl}', 'rl@test.local'),
              ('{citizen_backdate}', 'bd@test.local');
        """)

        inc_a = must_ok("Create active inc_a", f"""
            INSERT INTO public.incidents (
                citizen_id, status, trigger_source, location_status,
                initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at
            ) VALUES (
                '{citizen_a}', 'active', 'manual_sos', 'live_gps',
                12.9716, 77.5946, 5.0, NOW() - INTERVAL '300 seconds'
            ) RETURNING id;
        """)

        inc_c_closed = must_ok("Create resolved inc_c_closed", f"""
            INSERT INTO public.incidents (
                citizen_id, status, trigger_source, location_status, resolved_at
            ) VALUES (
                '{citizen_c}', 'resolved', 'manual_sos', 'unavailable', NOW()
            ) RETURNING id;
        """)

        inc_rl = must_ok("Create active inc_rl", f"""
            INSERT INTO public.incidents (
                citizen_id, status, trigger_source, location_status
            ) VALUES (
                '{citizen_rl}', 'active', 'manual_sos', 'unavailable'
            ) RETURNING id;
        """)

        inc_backdate = must_ok("Create active inc_backdate", f"""
            INSERT INTO public.incidents (
                citizen_id, status, trigger_source, location_status
            ) VALUES (
                '{citizen_backdate}', 'active', 'manual_sos', 'unavailable'
            ) RETURNING id;
        """)

        # 1. Valid fresh live_gps accepted
        must_ok("1. Valid fresh live_gps accepted", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 12.9717, 77.5947, 6.0, NOW() - INTERVAL '30 seconds'
            );
            COMMIT;
        """)
        print("PASS [1. Valid fresh live_gps accepted]")

        # 2. Stale live_gps (> 120s) rejected
        must_fail("2. Stale live_gps rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 12.9718, 77.5948, 8.0, NOW() - INTERVAL '121 seconds'
            );
            COMMIT;
        """, "older than 120 seconds")
        print("PASS [2. Stale live_gps (>120s) rejected]")

        # 3. Valid historical last_known accepted (not constrained by 120s live_gps age)
        must_ok("3. Valid historical last_known accepted", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'last_known', 12.9710, 77.5940, 25.0, NOW() - INTERVAL '45 minutes'
            );
            COMMIT;
        """)
        print("PASS [3. Valid historical last_known accepted]")

        # 4. Timestamp > 60s in the future rejected (both live_gps and last_known)
        must_fail("4a. Future live_gps (>60s) rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 12.9719, 77.5949, NOW() + INTERVAL '65 seconds'
            );
            COMMIT;
        """, "60 seconds in the future")
        must_fail("4b. Future last_known (>60s) rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'last_known', 12.9719, 77.5949, NOW() + INTERVAL '90 seconds'
            );
            COMMIT;
        """, "60 seconds in the future")
        print("PASS [4. Timestamps > 60s in the future rejected]")

        # 5. Timestamp within permitted 60s future tolerance accepted
        must_ok("5. Timestamp within 60s future tolerance accepted", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 12.9720, 77.5950, NOW() + INTERVAL '45 seconds'
            );
            COMMIT;
        """)
        print("PASS [5. Timestamp within 60s future tolerance accepted]")

        # 6. Invalid coordinates and accuracy still rejected
        must_fail("6a. Out-of-range latitude rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 95.0, 77.5950, NOW()
            );
            COMMIT;
        """)
        must_fail("6b. Negative accuracy rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 12.9720, 77.5950, -1.0, NOW()
            );
            COMMIT;
        """)
        print("PASS [6. Invalid coordinates and negative accuracy rejected]")

        # 7. Unauthorized ownership still rejected
        must_fail("7a. Unauthorized citizen (own citizen_id on other incident) rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_b}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_b}', 'live_gps', 12.9720, 77.5950, NOW()
            );
            COMMIT;
        """, "not found")
        must_fail("7b. Unauthorized citizen (spoofing victim citizen_id) rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_b}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 12.9720, 77.5950, NOW()
            );
            COMMIT;
        """, "not found")
        print("PASS [7. Unauthorized ownership rejected]")

        # 8. Updates to inactive incidents still rejected
        must_fail("8. Inactive incident rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_c}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, recorded_at
            ) VALUES (
                '{inc_c_closed}', '{citizen_c}', 'live_gps', 12.9720, 77.5950, NOW()
            );
            COMMIT;
        """, "only accepted while incident is active")
        print("PASS [8. Updates to inactive incidents rejected]")

        # 9. Existing initial-location protections preserved (client blocked, delayed recovery works)
        must_fail("9a. Client cannot set is_initial = TRUE", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_a}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, is_initial, recorded_at
            ) VALUES (
                '{inc_a}', '{citizen_a}', 'live_gps', 12.9716, 77.5946, TRUE, NOW()
            );
            COMMIT;
        """, "Only server-side SOS dispatch may set is_initial = TRUE")

        # Server recovery still succeeds on inc_a whose initial_location_recorded_at is 300s old
        rec_res = must_ok("9b. Server ensure_sos_initial_records recovers >120s initial snapshot", f"""
            SELECT (public.ensure_sos_initial_records('{inc_a}', '{citizen_a}', 'citizen', '{{}}'::jsonb)) ->> 'location_inserted';
        """)
        assert rec_res == "true", f"Expected initial recovery true, got {rec_res}"
        print("PASS [9. Initial-location protections & delayed server recovery preserved]")

        # 10. Concurrent rate limiting (max 12 streaming updates per 60s; 16 concurrent threads -> <= 12 winners)
        def concurrent_loc_insert(idx: int) -> bool:
            sql = f"""
                BEGIN;
                SET LOCAL ROLE authenticated;
                SET LOCAL request.jwt.claim.sub = '{citizen_rl}';
                SET LOCAL request.jwt.claim.role = 'authenticated';
                INSERT INTO public.location_updates (
                    incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at
                ) VALUES (
                    '{inc_rl}', '{citizen_rl}', 'live_gps', {12.97 + idx * 0.0001}, 77.59, 5.0, NOW()
                );
                COMMIT;
            """
            return run_psql(sql).returncode == 0

        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(concurrent_loc_insert, range(16)))

        assert results.count(True) == 12, f"Expected exactly 12 winners under rate limit, got {results.count(True)}: {results}"
        must_fail("10b. 13th sequential streaming update in window fails", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_rl}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at
            ) VALUES (
                '{inc_rl}', '{citizen_rl}', 'live_gps', 12.9999, 77.5999, 5.0, NOW()
            );
            COMMIT;
        """, "rate limit exceeded")
        print("PASS [10. Concurrent & sequential rate limiting (max 12 / 60s) enforced]")

        # 11. Backdated client-supplied created_at cannot bypass rate limit
        for i in range(12):
            must_ok(f"11a. Streaming insert {i + 1} with backdated created_at", f"""
                BEGIN;
                SET LOCAL ROLE authenticated;
                SET LOCAL request.jwt.claim.sub = '{citizen_backdate}';
                SET LOCAL request.jwt.claim.role = 'authenticated';
                INSERT INTO public.location_updates (
                    incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at, created_at
                ) VALUES (
                    '{inc_backdate}', '{citizen_backdate}', 'live_gps', {12.97 + i * 0.0001}, 77.59, 5.0, NOW(), NOW() - INTERVAL '10 minutes'
                );
                COMMIT;
            """)

        must_fail("11b. 13th streaming insert with old created_at rejected", f"""
            BEGIN;
            SET LOCAL ROLE authenticated;
            SET LOCAL request.jwt.claim.sub = '{citizen_backdate}';
            SET LOCAL request.jwt.claim.role = 'authenticated';
            INSERT INTO public.location_updates (
                incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, recorded_at, created_at
            ) VALUES (
                '{inc_backdate}', '{citizen_backdate}', 'live_gps', 12.9999, 77.5999, 5.0, NOW(), NOW() - INTERVAL '10 minutes'
            );
            COMMIT;
        """, "rate limit exceeded")

        bad_created_count = must_ok("11c. Verify accepted records carry server-generated created_at", f"""
            SELECT COUNT(*)
            FROM public.location_updates
            WHERE incident_id = '{inc_backdate}'
              AND created_at < NOW() - INTERVAL '60 seconds';
        """)
        assert bad_created_count == "0", f"Found non-server-generated old created_at rows: {bad_created_count}"
        stored_count = must_ok("11d. Verify 12 accepted rows stored", f"""
            SELECT COUNT(*)
            FROM public.location_updates
            WHERE incident_id = '{inc_backdate}';
        """)
        assert stored_count == "12", f"Expected 12 rows, got {stored_count}"
        print("PASS [11. Backdated created_at overwritten server-side & 13th bypass rejected]")

        print("\nALL 11 LOCATION_UPDATES VALIDATION TESTS PASSED!")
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
