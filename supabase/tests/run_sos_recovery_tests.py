"""Runner for `sos_partial_dispatch_recovery_test.mjs` against ephemeral PostgreSQL 18."""

import pathlib
import shutil
import subprocess
import sys
import tempfile

PG_BIN = pathlib.Path(r"C:\Program Files\PostgreSQL\18\bin")
INITDB = str(PG_BIN / "initdb.exe")
PG_CTL = str(PG_BIN / "pg_ctl.exe")
PSQL = str(PG_BIN / "psql.exe")
PORT = "55443"

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
MIGRATIONS = sorted((REPO_ROOT / "supabase" / "migrations").glob("*.sql"))
MJS_TEST = REPO_ROOT / "supabase" / "tests" / "sos_partial_dispatch_recovery_test.mjs"


def main() -> int:
    tmpdir = pathlib.Path(tempfile.mkdtemp(prefix="safemesh_sos_rec_"))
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

        bootstrap = """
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
        """
        b_res = subprocess.run(
            [PSQL, "-h", "127.0.0.1", "-p", PORT, "-U", "postgres", "-d", "postgres", "-X", "-v", "ON_ERROR_STOP=1"],
            input=bootstrap,
            text=True,
            capture_output=True,
        )
        assert b_res.returncode == 0, b_res.stderr

        for m in MIGRATIONS:
            m_res = subprocess.run(
                [PSQL, "-h", "127.0.0.1", "-p", PORT, "-U", "postgres", "-d", "postgres", "-X", "-v", "ON_ERROR_STOP=1", "-f", str(m)],
                text=True,
                capture_output=True,
            )
            assert m_res.returncode == 0, f"Migration {m.name} failed: {m_res.stderr}"

        node_res = subprocess.run(
            ["node", "--experimental-strip-types", str(MJS_TEST)],
            cwd=str(REPO_ROOT),
            env={
                "PATH": subprocess.os.environ.get("PATH", ""),
                "SystemRoot": subprocess.os.environ.get("SystemRoot", r"C:\Windows"),
                "SAFEMESH_PSQL": PSQL,
                "SAFEMESH_PG_PORT": PORT,
            },
            text=True,
            capture_output=True,
        )
        print(node_res.stdout)
        if node_res.stderr:
            print(node_res.stderr, file=sys.stderr)
        return node_res.returncode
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
