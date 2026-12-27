/**
 * Focused SOS Partial-Dispatch Recovery Tests
 *
 * Imports and executes the actual TypeScript `createOrGetActiveSosIncident()`
 * from `supabase/functions/_shared/sosDispatch.ts` under Node 22
 * (--experimental-strip-types) against a real PostgreSQL 18+ cluster via a
 * lightweight `SupabaseClient` SQL adapter.
 *
 * Note: Deno runtime / `dispatch-sos/index.ts` HTTP auth & routing are NOT
 * exercised by this script (Deno & Supabase CLI unavailable locally).
 */

import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { createOrGetActiveSosIncident } from "../functions/_shared/sosDispatch.ts";

const execFileAsync = promisify(execFile);

const PSQL = process.env.SAFEMESH_PSQL || "C:\\Program Files\\PostgreSQL\\18\\bin\\psql.exe";
const PORT = process.env.SAFEMESH_PG_PORT || "55443";

function sqlLiteral(val) {
  if (val === null || val === undefined) return "NULL";
  if (typeof val === "number") return String(val);
  if (typeof val === "boolean") return val ? "TRUE" : "FALSE";
  if (typeof val === "object") {
    return `'${JSON.stringify(val).replace(/'/g, "''")}'::jsonb`;
  }
  return `'${String(val).replace(/'/g, "''")}'`;
}

async function execSql(sql) {
  const { stdout } = await execFileAsync(
    PSQL,
    ["-h", "127.0.0.1", "-p", PORT, "-U", "postgres", "-d", "postgres", "-X", "-q", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
    { input: sql },
  );
  return stdout.trim();
}

function execSqlWithStdin(sql) {
  return new Promise((resolve, reject) => {
    const child = execFile(
      PSQL,
      ["-h", "127.0.0.1", "-p", PORT, "-U", "postgres", "-d", "postgres", "-X", "-q", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
      (err, stdout, stderr) => {
        if (err) {
          reject(new Error(stderr || err.message));
        } else {
          resolve(stdout.trim());
        }
      },
    );
    child.stdin.write(sql);
    child.stdin.end();
  });
}

class QueryBuilder {
  constructor(table, faultHooks) {
    this.table = table;
    this.faultHooks = faultHooks;
    this.op = "select";
    this.selectCols = "*";
    this.filters = [];
    this.orderCol = null;
    this.orderAsc = true;
    this.limitVal = null;
    this.payload = null;
    this.upsertOpts = null;
    this.expectSingle = null;
    this.hasSelectAfterWrite = false;
  }

  select(cols = "*") {
    if (this.op === "insert" || this.op === "upsert" || this.op === "update") {
      this.hasSelectAfterWrite = true;
      this.selectCols = cols;
    } else {
      this.op = "select";
      this.selectCols = cols;
    }
    return this;
  }

  insert(rows) {
    this.op = "insert";
    this.payload = rows;
    return this;
  }

  upsert(rows, opts = {}) {
    this.op = "upsert";
    this.payload = rows;
    this.upsertOpts = opts;
    return this;
  }

  eq(col, val) {
    this.filters.push(`${col} = ${sqlLiteral(val)}`);
    return this;
  }

  in(col, vals) {
    if (!vals || vals.length === 0) {
      this.filters.push("FALSE");
    } else {
      this.filters.push(`${col} IN (${vals.map(sqlLiteral).join(", ")})`);
    }
    return this;
  }

  not(col, op, val) {
    if (op === "is" && val === null) {
      this.filters.push(`${col} IS NOT NULL`);
    }
    return this;
  }

  order(col, { ascending = true } = {}) {
    this.orderCol = col;
    this.orderAsc = ascending;
    return this;
  }

  limit(n) {
    this.limitVal = n;
    return this;
  }

  maybeSingle() {
    this.expectSingle = "maybe";
    return this.execute();
  }

  single() {
    this.expectSingle = "single";
    return this.execute();
  }

  then(resolve, reject) {
    return this.execute().then(resolve, reject);
  }

  async execute() {
    const hookKey = `${this.table}:${this.op}`;
    if (this.faultHooks[hookKey] && this.faultHooks[hookKey] > 0) {
      this.faultHooks[hookKey] -= 1;
      return { data: null, error: { message: `Injected failure on ${hookKey}`, code: "XX000" } };
    }

    try {
      if (this.op === "select") {
        const where = this.filters.length ? `WHERE ${this.filters.join(" AND ")}` : "";
        const order = this.orderCol ? `ORDER BY ${this.orderCol} ${this.orderAsc ? "ASC" : "DESC"}` : "";
        const limit = this.limitVal !== null ? `LIMIT ${this.limitVal}` : "";
        const sql = `SELECT COALESCE(jsonb_agg(t), '[]'::jsonb) FROM (SELECT ${this.selectCols} FROM public.${this.table} ${where} ${order} ${limit}) t;`;
        const out = await execSqlWithStdin(sql);
        const rows = JSON.parse(out || "[]");
        if (this.expectSingle === "single") {
          if (rows.length !== 1) return { data: null, error: { message: "Expected single row", code: "PGRST116" } };
          return { data: rows[0], error: null };
        }
        if (this.expectSingle === "maybe") {
          return { data: rows[0] ?? null, error: null };
        }
        return { data: rows, error: null };
      }

      if (this.op === "insert" || this.op === "upsert") {
        const rows = Array.isArray(this.payload) ? this.payload : [this.payload];
        const cols = Object.keys(rows[0]);
        const valuesSql = rows
          .map((r) => `(${cols.map((c) => sqlLiteral(r[c])).join(", ")})`)
          .join(", ");

        let conflictSql = "";
        if (this.op === "upsert" && this.upsertOpts?.onConflict) {
          if (this.upsertOpts.ignoreDuplicates) {
            conflictSql = `ON CONFLICT (${this.upsertOpts.onConflict}) DO NOTHING`;
          }
        }

        const returningCols = this.hasSelectAfterWrite ? this.selectCols : "*";
        const sql = `
          WITH ins AS (
            INSERT INTO public.${this.table} (${cols.join(", ")})
            VALUES ${valuesSql}
            ${conflictSql}
            RETURNING ${returningCols}
          )
          SELECT COALESCE(jsonb_agg(ins), '[]'::jsonb) FROM ins;
        `;
        const out = await execSqlWithStdin(sql);
        const inserted = JSON.parse(out || "[]");
        if (this.expectSingle === "single") {
          if (inserted.length !== 1) return { data: null, error: { message: "Expected single row", code: "PGRST116" } };
          return { data: inserted[0], error: null };
        }
        if (this.expectSingle === "maybe") {
          return { data: inserted[0] ?? null, error: null };
        }
        return { data: inserted, error: null };
      }
    } catch (err) {
      const msg = err.message || String(err);
      const isUnique = msg.includes("duplicate key value violates unique constraint");
      return {
        data: null,
        error: { message: msg, code: isUnique ? "23505" : "40000" },
      };
    }
    return { data: null, error: { message: `Unsupported op ${this.op}` } };
  }
}

function makePgClient(faultHooks = {}) {
  return {
    from(table) {
      return new QueryBuilder(table, faultHooks);
    },
    async rpc(fnName, params = {}) {
      if (faultHooks[`rpc:${fnName}`] && faultHooks[`rpc:${fnName}`] > 0) {
        faultHooks[`rpc:${fnName}`] -= 1;
        return { data: null, error: { message: `Injected failure on rpc:${fnName}` } };
      }
      const args = Object.entries(params)
        .map(([k, v]) => `${k} => ${sqlLiteral(v)}`)
        .join(", ");
      const sql = `SELECT COALESCE(jsonb_agg(r), '[]'::jsonb) FROM public.${fnName}(${args}) r;`;
      const out = await execSqlWithStdin(sql);
      return { data: JSON.parse(out || "[]"), error: null };
    },
  };
}

async function runTests() {
  const u1 = "11111111-1111-1111-1111-111111111111";
  const u2 = "22222222-2222-2222-2222-222222222222";
  const u3 = "33333333-3333-3333-3333-333333333333";
  const u4 = "44444444-4444-4444-4444-444444444444";
  const u5 = "55555555-5555-5555-5555-555555555555";
  const u6 = "66666666-6666-6666-6666-666666666666";
  const u7 = "77777777-7777-7777-7777-777777777777";
  const u8 = "88888888-8888-8888-8888-888888888888";
  const g1 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
  const g2 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
  const cLinked = "cccccccc-cccc-cccc-cccc-cccccccccccc";

  await execSqlWithStdin(`
    INSERT INTO auth.users (id, email, raw_user_meta_data) VALUES
      ('${u1}', 'u1@t.local', '{"full_name":"U1"}'::jsonb),
      ('${u2}', 'u2@t.local', '{"full_name":"U2"}'::jsonb),
      ('${u3}', 'u3@t.local', '{"full_name":"U3"}'::jsonb),
      ('${u4}', 'u4@t.local', '{"full_name":"U4"}'::jsonb),
      ('${u5}', 'u5@t.local', '{"full_name":"U5"}'::jsonb),
      ('${u6}', 'u6@t.local', '{"full_name":"U6"}'::jsonb),
      ('${u7}', 'u7@t.local', '{"full_name":"U7"}'::jsonb),
      ('${u8}', 'u8@t.local', '{"full_name":"U8"}'::jsonb),
      ('${g1}', 'g1@t.local', '{"full_name":"G1"}'::jsonb),
      ('${g2}', 'g2@t.local', '{"full_name":"G2"}'::jsonb),
      ('${cLinked}', 'cl@t.local', '{"full_name":"CL"}'::jsonb);

    UPDATE public.profiles
    SET is_guardian_mode_enabled = TRUE, guardian_availability = 'available'
    WHERE id IN ('${g1}', '${g2}');

    INSERT INTO public.guardian_discovery_locations (guardian_id, latitude, longitude, accuracy_meters, recorded_at, updated_at)
    VALUES
      ('${g1}', 12.9717, 77.5946, 5.0, NOW(), NOW()),
      ('${g2}', 12.9718, 77.5946, 5.0, NOW(), NOW());

    INSERT INTO public.devices (user_id, fcm_token, platform, is_active) VALUES
      ('${g1}', 'tok_g1', 'android', TRUE),
      ('${g2}', 'tok_g2', 'android', TRUE),
      ('${cLinked}', 'tok_cl', 'android', TRUE);

    INSERT INTO public.emergency_contacts (user_id, name, phone_number, priority_order, notify_via_push, linked_profile_id)
    VALUES
      ('${u1}', 'C1', '+1001', 1, TRUE, '${cLinked}'),
      ('${u2}', 'C2', '+1002', 1, TRUE, '${cLinked}'),
      ('${u3}', 'C3', '+1003', 1, TRUE, '${cLinked}'),
      ('${u4}', 'C4', '+1004', 1, TRUE, '${cLinked}'),
      ('${u5}', 'C5', '+1005', 1, TRUE, '${cLinked}'),
      ('${u6}', 'C6', '+1006', 1, TRUE, '${cLinked}'),
      ('${u8}', 'C8', '+1008', 1, TRUE, '${cLinked}');
  `);

  const baseLocation = {
    location_status: "live_gps",
    latitude: 12.9716,
    longitude: 77.5946,
    accuracy_meters: 5.0,
  };

  // Test 1: Initial SOS with successful dispatch
  const r1 = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u1,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  assert.equal(r1.created, true);
  assert.equal(r1.duplicatePrevented, false);
  assert.equal(r1.partialFailure, false);
  assert.equal(r1.notifiedGuardianCount, 2);
  assert.equal(r1.queuedPushCount, 3);
  console.log("PASS [1. Initial SOS with successful dispatch]");

  // Test 2: Initial SOS with Guardian assignment failure, followed by successful retry
  const r2Fail = await createOrGetActiveSosIncident(
    makePgClient({ "guardian_assignments:upsert": 1 }),
    { citizenId: u2, actorRole: "citizen", triggerSource: "manual_sos", location: baseLocation },
  );
  assert.equal(r2Fail.created, true);
  assert.equal(r2Fail.partialFailure, true);
  assert.ok(r2Fail.warnings.includes("guardian_assignment_failed"));
  assert.equal(r2Fail.notifiedGuardianCount, 0);
  // Contact push still queued cleanly (1)
  assert.equal(r2Fail.queuedPushCount, 1);

  const r2Retry = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u2,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  assert.equal(r2Retry.created, false);
  assert.equal(r2Retry.duplicatePrevented, true);
  assert.equal(r2Retry.incident.id, r2Fail.incident.id);
  assert.equal(r2Retry.partialFailure, false);
  assert.equal(r2Retry.notifiedGuardianCount, 2);
  assert.equal(r2Retry.queuedPushCount, 2);
  console.log("PASS [2. Initial SOS with Guardian assignment failure, followed by successful retry]");

  // Test 3: Initial SOS with notification queue failure, followed by successful retry
  const r3Fail = await createOrGetActiveSosIncident(
    makePgClient({ "notification_deliveries:upsert": 2 }),
    { citizenId: u3, actorRole: "citizen", triggerSource: "manual_sos", location: baseLocation },
  );
  assert.equal(r3Fail.created, true);
  assert.equal(r3Fail.partialFailure, true);
  assert.equal(r3Fail.notifiedGuardianCount, 2);
  assert.equal(r3Fail.queuedPushCount, 0);
  assert.ok(r3Fail.warnings.includes("guardian_push_queue_failed"));
  assert.ok(r3Fail.warnings.includes("emergency_contact_push_queue_failed"));

  const r3Retry = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u3,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  assert.equal(r3Retry.created, false);
  assert.equal(r3Retry.duplicatePrevented, true);
  assert.equal(r3Retry.incident.id, r3Fail.incident.id);
  assert.equal(r3Retry.partialFailure, false);
  assert.equal(r3Retry.notifiedGuardianCount, 0);
  assert.equal(r3Retry.queuedPushCount, 3);
  console.log("PASS [3. Initial SOS with notification queue failure, followed by successful retry]");

  // Test 4: Repeated retries without duplicate assignments or delivery rows
  const r4Initial = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u4,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  const r4Repeat1 = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u4,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  const r4Repeat2 = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u4,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  assert.equal(r4Repeat1.notifiedGuardianCount, 0);
  assert.equal(r4Repeat1.queuedPushCount, 0);
  assert.equal(r4Repeat2.notifiedGuardianCount, 0);
  assert.equal(r4Repeat2.queuedPushCount, 0);
  const counts4 = await execSqlWithStdin(`
    SELECT (SELECT COUNT(*) FROM public.incidents WHERE citizen_id = '${u4}') || ',' ||
           (SELECT COUNT(*) FROM public.guardian_assignments WHERE incident_id = '${r4Initial.incident.id}') || ',' ||
           (SELECT COUNT(*) FROM public.notification_deliveries WHERE incident_id = '${r4Initial.incident.id}');
  `);
  assert.equal(counts4, "1,2,3");
  console.log("PASS [4. Repeated retries without duplicate assignments or delivery rows]");

  // Test 5: Concurrent retries for the same incident
  const r5Partial = await createOrGetActiveSosIncident(
    makePgClient({ "guardian_assignments:upsert": 1, "notification_deliveries:upsert": 1 }),
    { citizenId: u5, actorRole: "citizen", triggerSource: "manual_sos", location: baseLocation },
  );
  assert.equal(r5Partial.partialFailure, true);

  const concRetries = await Promise.all(
    Array.from({ length: 4 }, () =>
      createOrGetActiveSosIncident(makePgClient(), {
        citizenId: u5,
        actorRole: "citizen",
        triggerSource: "manual_sos",
        location: baseLocation,
      }),
    ),
  );
  for (const res of concRetries) {
    assert.equal(res.created, false);
    assert.equal(res.duplicatePrevented, true);
    assert.equal(res.incident.id, r5Partial.incident.id);
    assert.equal(res.partialFailure, false);
  }
  const totalAssigned5 = concRetries.reduce((acc, r) => acc + r.notifiedGuardianCount, 0);
  const totalQueued5 = concRetries.reduce((acc, r) => acc + r.queuedPushCount, 0);
  assert.equal(totalAssigned5, 2);
  assert.equal(totalQueued5, 3);
  const counts5 = await execSqlWithStdin(`
    SELECT (SELECT COUNT(*) FROM public.incidents WHERE citizen_id = '${u5}') || ',' ||
           (SELECT COUNT(*) FROM public.guardian_assignments WHERE incident_id = '${r5Partial.incident.id}') || ',' ||
           (SELECT COUNT(*) FROM public.notification_deliveries WHERE incident_id = '${r5Partial.incident.id}');
  `);
  assert.equal(counts5, "1,2,3");
  console.log("PASS [5. Concurrent retries for the same incident]");

  // Test 6: Already-sent notification records are not queued or sent again
  const r6 = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u6,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  await execSqlWithStdin(`
    UPDATE public.notification_deliveries
    SET status = 'sent', sent_at = NOW()
    WHERE incident_id = '${r6.incident.id}';
  `);
  const r6Retry = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u6,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  assert.equal(r6Retry.queuedPushCount, 0);
  const sentStatuses = await execSqlWithStdin(`
    SELECT string_agg(DISTINCT status, ',') FROM public.notification_deliveries
    WHERE incident_id = '${r6.incident.id}';
  `);
  assert.equal(sentStatuses, "sent");
  console.log("PASS [6. Already-sent notification records are not queued or sent again]");

  // Test 7: Guardian who is no longer eligible is not newly assigned
  const r7Fail = await createOrGetActiveSosIncident(
    makePgClient({ "guardian_assignments:upsert": 1 }),
    { citizenId: u7, actorRole: "citizen", triggerSource: "manual_sos", location: baseLocation },
  );
  assert.equal(r7Fail.partialFailure, true);
  assert.equal(r7Fail.notifiedGuardianCount, 0);

  // Make g2 unavailable before retry
  await execSqlWithStdin(`
    UPDATE public.profiles SET guardian_availability = 'unavailable' WHERE id = '${g2}';
  `);
  const r7Retry = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u7,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  assert.equal(r7Retry.partialFailure, false);
  assert.equal(r7Retry.notifiedGuardianCount, 1);
  const assigned7 = await execSqlWithStdin(`
    SELECT string_agg(guardian_id::TEXT, ',') FROM public.guardian_assignments
    WHERE incident_id = '${r7Fail.incident.id}';
  `);
  assert.equal(assigned7, g1);
  console.log("PASS [7. Guardian who is no longer eligible is not newly assigned]");

  // Test 8: Concurrent & repeated retries for initial audit & location records
  //         plus unrestricted subsequent live location updates
  const r8Fail = await createOrGetActiveSosIncident(
    makePgClient({ "rpc:ensure_sos_initial_records": 1 }),
    { citizenId: u8, actorRole: "citizen", triggerSource: "manual_sos", location: baseLocation },
  );
  assert.equal(r8Fail.created, true);
  assert.equal(r8Fail.partialFailure, true);
  assert.ok(r8Fail.warnings.includes("initial_sos_records_failed"));

  const before8 = await execSqlWithStdin(`
    SELECT (SELECT COUNT(*) FROM public.incident_events WHERE incident_id = '${r8Fail.incident.id}' AND event_type = 'incident_triggered') || ',' ||
           (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '${r8Fail.incident.id}' AND is_initial = TRUE);
  `);
  assert.equal(before8, "0,0");

  // 4 concurrent retries
  const concInitial8 = await Promise.all(
    Array.from({ length: 4 }, () =>
      createOrGetActiveSosIncident(makePgClient(), {
        citizenId: u8,
        actorRole: "citizen",
        triggerSource: "manual_sos",
        location: baseLocation,
      }),
    ),
  );
  for (const res of concInitial8) {
    assert.equal(res.partialFailure, false);
    assert.equal(res.incident.id, r8Fail.incident.id);
    assert.equal(res.notifiedGuardianCount, 0);
    assert.equal(res.queuedPushCount, 0);
  }

  // 2 repeated sequential retries
  const seq1 = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u8,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  const seq2 = await createOrGetActiveSosIncident(makePgClient(), {
    citizenId: u8,
    actorRole: "citizen",
    triggerSource: "manual_sos",
    location: baseLocation,
  });
  assert.equal(seq1.partialFailure, false);
  assert.equal(seq2.partialFailure, false);

  // Subsequent live location updates (is_initial = FALSE) remain unrestricted
  await execSqlWithStdin(`
    INSERT INTO public.location_updates (incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters)
    VALUES
      ('${r8Fail.incident.id}', '${u8}', 'live_gps', 12.9721, 77.5948, 4.0),
      ('${r8Fail.incident.id}', '${u8}', 'live_gps', 12.9725, 77.5950, 4.0);
  `);

  const after8 = await execSqlWithStdin(`
    SELECT (SELECT COUNT(*) FROM public.incident_events WHERE incident_id = '${r8Fail.incident.id}' AND event_type = 'incident_triggered') || ',' ||
           (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '${r8Fail.incident.id}' AND is_initial = TRUE) || ',' ||
           (SELECT COUNT(*) FROM public.location_updates WHERE incident_id = '${r8Fail.incident.id}' AND is_initial = FALSE) || ',' ||
           (SELECT COUNT(*) FROM public.guardian_assignments WHERE incident_id = '${r8Fail.incident.id}') || ',' ||
           (SELECT COUNT(*) FROM public.notification_deliveries WHERE incident_id = '${r8Fail.incident.id}');
  `);
  assert.equal(after8, "1,1,2,1,2");
  console.log("PASS [8. Concurrent & sequential retries produce exactly 1 initial event/location while preserving live updates]");

  console.log("\nALL 8 PARTIAL-DISPATCH & INITIAL-RECORD RECOVERY TESTS PASSED!");
}

runTests().catch((err) => {
  console.error(err);
  process.exit(1);
});
