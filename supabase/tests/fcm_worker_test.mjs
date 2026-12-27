/**
 * Focused FCM HTTP v1 Delivery Worker Tests
 *
 * Imports and executes the actual TypeScript `handleFcmWorkerRequest()` from
 * `supabase/functions/process-fcm-deliveries/worker.ts` under Node 22
 * (--experimental-strip-types) against an ephemeral PostgreSQL 18 cluster.
 *
 * Firebase OAuth & FCM HTTP v1 network requests are mocked in-memory.
 * Deno runtime (`Deno.serve`) and real Firebase network calls are NOT executed.
 */

import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";

const PSQL = process.env.SAFEMESH_PSQL || "C:\\Program Files\\PostgreSQL\\18\\bin\\psql.exe";
const PORT = process.env.SAFEMESH_PG_PORT || "55444";

import { handleFcmWorkerRequest } from "../functions/process-fcm-deliveries/worker.ts";

function sqlLiteral(val) {
  if (val === null || val === undefined) return "NULL";
  if (typeof val === "number") return String(val);
  if (typeof val === "boolean") return val ? "TRUE" : "FALSE";
  if (typeof val === "object") {
    return `'${JSON.stringify(val).replace(/'/g, "''")}'::jsonb`;
  }
  return `'${String(val).replace(/'/g, "''")}'`;
}

function execSql(sql) {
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

function createPgAdminClient() {
  return {
    async rpc(fnName, params = {}) {
      try {
        if (fnName === "claim_fcm_deliveries") {
          const pBatch = Number(params.p_batch_size ?? 25);
          const pLease = Number(params.p_lease_seconds ?? 60);
          const pMax = Number(params.p_max_attempts ?? 5);
          const sql = `
            BEGIN;
            SET LOCAL ROLE service_role;
            SELECT COALESCE(jsonb_agg(r), '[]'::jsonb)
            FROM public.claim_fcm_deliveries(${pBatch}, ${pLease}, ${pMax}) r;
            COMMIT;
          `;
          const out = await execSql(sql);
          const lines = out.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
          const jsonLine = lines[lines.length - 1] || "[]";
          return { data: JSON.parse(jsonLine), error: null };
        }

        if (fnName === "complete_fcm_delivery_attempt") {
          const sql = `
            BEGIN;
            SET LOCAL ROLE service_role;
            SELECT public.complete_fcm_delivery_attempt(
              ${sqlLiteral(params.p_delivery_id)}::uuid,
              ${sqlLiteral(params.p_claim_token)}::uuid,
              ${sqlLiteral(params.p_outcome)}::text,
              ${sqlLiteral(params.p_provider_message_id ?? null)}::text,
              ${sqlLiteral(params.p_error_code ?? null)}::text,
              ${params.p_retry_after_seconds === null || params.p_retry_after_seconds === undefined ? "NULL::integer" : `${Number(params.p_retry_after_seconds)}::integer`},
              ${Number(params.p_max_attempts ?? 5)}::integer,
              ${Boolean(params.p_deactivate_device)}::boolean
            );
            COMMIT;
          `;
          const out = await execSql(sql);
          const lines = out.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
          const jsonLine = lines[lines.length - 1] || "null";
          return { data: JSON.parse(jsonLine), error: null };
        }

        return { data: null, error: { message: `Unsupported RPC ${fnName}` } };
      } catch (err) {
        return { data: null, error: { message: err instanceof Error ? err.message : String(err) } };
      }
    },
  };
}

async function generateTestServiceAccount(overrides = {}) {
  const keyPair = await crypto.subtle.generateKey(
    {
      name: "RSASSA-PKCS1-v1_5",
      modulusLength: 2048,
      publicExponent: new Uint8Array([1, 0, 1]),
      hash: "SHA-256",
    },
    true,
    ["sign", "verify"],
  );
  const pkcs8 = new Uint8Array(await crypto.subtle.exportKey("pkcs8", keyPair.privateKey));
  const b64 = Buffer.from(pkcs8).toString("base64");
  const wrapped = b64.match(/.{1,64}/g).join("\n");
  const pem = `-----BEGIN PRIVATE KEY-----\n${wrapped}\n-----END PRIVATE KEY-----\n`;

  const sa = {
    type: "service_account",
    project_id: "safemesh-test-proj",
    client_email: "fcm-worker@safemesh-test-proj.iam.gserviceaccount.com",
    private_key: pem,
    token_uri: "https://oauth2.googleapis.com/token",
    ...overrides,
  };
  return JSON.stringify(sa);
}

function makeCorsHeaders() {
  return {
    "Access-Control-Allow-Origin": "http://localhost:5173",
    "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type, x-cron-secret",
    "Access-Control-Allow-Methods": "POST, OPTIONS",
  };
}

function makeEnvGetter(vars) {
  return (key) => (Object.prototype.hasOwnProperty.call(vars, key) ? vars[key] : undefined);
}

async function resetDb() {
  await execSql(`
    TRUNCATE TABLE
      public.notification_deliveries,
      public.location_updates,
      public.incident_events,
      public.guardian_assignments,
      public.incidents,
      public.safe_timers,
      public.guardian_discovery_locations,
      public.devices,
      public.emergency_contacts,
      public.admin_users,
      public.profiles,
      auth.users
    CASCADE;
  `);
}

let seedCounter = 0;

async function seedFixture({
  incidentStatus = "active",
  deviceActive = true,
  fcmToken = `fcm-tok-${randomUUID()}`,
  deliveryStatus = "pending",
  attemptCount = 0,
  nextAttemptOffsetSql = "interval '0 seconds'",
  claimedUntilOffsetSql = null,
  withClaimToken = false,
  recipientType = "guardian",
  citizenPhone = null,
  guardianPhone = null,
} = {}) {
  seedCounter += 1;
  const resolvedCitizenPhone = citizenPhone ?? `+1555010${String(seedCounter).padStart(4, "0")}`;
  const resolvedGuardianPhone = guardianPhone ?? `+1555020${String(seedCounter).padStart(4, "0")}`;
  const citizenId = randomUUID();
  const guardianId = randomUUID();
  const incidentId = randomUUID();
  const deviceId = randomUUID();
  const deliveryId = randomUUID();
  const contactId = randomUUID();
  const claimToken = withClaimToken ? randomUUID() : null;

  await execSql(`
    INSERT INTO auth.users (id, email) VALUES
      ('${citizenId}', 'citizen-secret@example.com'),
      ('${guardianId}', 'guardian-secret@example.com');

    INSERT INTO public.profiles (id, full_name, phone_number, emergency_notes, is_guardian_mode_enabled, guardian_availability)
    VALUES
      ('${citizenId}', 'Sensitive Citizen Name', ${sqlLiteral(resolvedCitizenPhone)}, 'Allergic to penicillin private note', FALSE, 'unavailable'),
      ('${guardianId}', 'Guardian Helper', ${sqlLiteral(resolvedGuardianPhone)}, NULL, TRUE, 'available')
    ON CONFLICT (id) DO UPDATE SET
      full_name = EXCLUDED.full_name,
      phone_number = EXCLUDED.phone_number,
      emergency_notes = EXCLUDED.emergency_notes,
      is_guardian_mode_enabled = EXCLUDED.is_guardian_mode_enabled,
      guardian_availability = EXCLUDED.guardian_availability;

    INSERT INTO public.guardian_discovery_locations (guardian_id, latitude, longitude, accuracy_meters, recorded_at)
    VALUES ('${guardianId}', 37.7751, -122.4192, 5.0, NOW());

    INSERT INTO public.devices (id, user_id, fcm_token, platform, is_active)
    VALUES ('${deviceId}', '${guardianId}', ${sqlLiteral(fcmToken)}, 'android', ${deviceActive ? "TRUE" : "FALSE"});

    INSERT INTO public.incidents (
      id, citizen_id, status, trigger_source,
      initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at, location_status,
      resolved_at
    )
    VALUES (
      '${incidentId}', '${citizenId}', '${incidentStatus}', 'manual_sos',
      37.7749, -122.4194, 8.5, NOW(), 'live_gps',
      ${incidentStatus === "active" ? "NULL" : "NOW()"}
    );

    ${
      recipientType === "emergency_contact"
        ? `
    INSERT INTO public.emergency_contacts (id, user_id, name, phone_number, priority_order)
    VALUES ('${contactId}', '${citizenId}', 'Private Contact', '+15550001111', 1);
    INSERT INTO public.notification_deliveries (
      id, incident_id, recipient_user_id, emergency_contact_id, device_id,
      channel, idempotency_key, status, attempt_count,
      claim_token, claimed_until, next_attempt_at
    ) VALUES (
      '${deliveryId}', '${incidentId}', NULL, '${contactId}', '${deviceId}',
      'fcm_push', 'fcm:${incidentId}:ec:${contactId}', '${deliveryStatus}', ${attemptCount},
      ${claimToken ? `'${claimToken}'::uuid` : "NULL"},
      ${claimedUntilOffsetSql ? `NOW() + (${claimedUntilOffsetSql})` : "NULL"},
      NOW() + (${nextAttemptOffsetSql})
    );`
        : `
    INSERT INTO public.notification_deliveries (
      id, incident_id, recipient_user_id, emergency_contact_id, device_id,
      channel, idempotency_key, status, attempt_count,
      claim_token, claimed_until, next_attempt_at
    ) VALUES (
      '${deliveryId}', '${incidentId}', '${guardianId}', NULL, '${deviceId}',
      'fcm_push', 'fcm:${incidentId}:${guardianId}:${deviceId}', '${deliveryStatus}', ${attemptCount},
      ${claimToken ? `'${claimToken}'::uuid` : "NULL"},
      ${claimedUntilOffsetSql ? `NOW() + (${claimedUntilOffsetSql})` : "NULL"},
      NOW() + (${nextAttemptOffsetSql})
    );`
    }
  `);

  return { citizenId, guardianId, incidentId, deviceId, deliveryId, fcmToken };
}

async function getDeliveryRow(deliveryId) {
  const out = await execSql(
    `SELECT row_to_json(nd)::text FROM public.notification_deliveries nd WHERE id = '${deliveryId}'::uuid;`,
  );
  return JSON.parse(out);
}

async function getDeviceRow(deviceId) {
  const out = await execSql(
    `SELECT row_to_json(d)::text FROM public.devices d WHERE id = '${deviceId}'::uuid;`,
  );
  return JSON.parse(out);
}

const VALID_WORKER_SECRET = "super-secret-fcm-worker-token-2026";
const VALID_PROJECT_ID = "safemesh-test-proj";
let SA_JSON;

function makeMockFetch({ fcmHandler, oauthStatus = 200, oauthBody = { access_token: "mock-oauth-token-xyz", expires_in: 3600 } } = {}) {
  const calls = [];
  const fetchFn = async (url, init = {}) => {
    const urlStr = String(url);
    const parsedBody = init.body && typeof init.body === "string" && init.body.startsWith("{")
      ? JSON.parse(init.body)
      : init.body;
    calls.push({ url: urlStr, method: init.method || "GET", headers: init.headers || {}, body: parsedBody, signal: init.signal });

    if (urlStr === "https://oauth2.googleapis.com/token") {
      return new Response(JSON.stringify(oauthBody), {
        status: oauthStatus,
        headers: { "Content-Type": "application/json" },
      });
    }

    if (urlStr.startsWith(`https://fcm.googleapis.com/v1/projects/${VALID_PROJECT_ID}/messages:send`)) {
      return await fcmHandler(parsedBody, calls.length, init.signal);
    }

    throw new Error(`Unexpected fetch URL in test: ${urlStr}`);
  };
  return { fetchFn, calls };
}

async function runTests() {
  SA_JSON = await generateTestServiceAccount();
  const baseEnv = {
    FCM_WORKER_SECRET: VALID_WORKER_SECRET,
    FIREBASE_PROJECT_ID: VALID_PROJECT_ID,
    FIREBASE_SERVICE_ACCOUNT_JSON: SA_JSON,
  };
  const adminClient = createPgAdminClient();
  let passed = 0;

  async function test(name, fn) {
    await resetDb();
    await fn();
    passed += 1;
    console.log(`PASS: ${name}`);
  }

  // Test 1: Missing worker secret is rejected
  await test("1. Missing worker secret is rejected with 401", async () => {
    const { deliveryId } = await seedFixture();
    const { fetchFn, calls } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const req = new Request("https://edge.local/process-fcm-deliveries", { method: "POST" });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 401);
    assert.equal(calls.length, 0);
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "pending");
  });

  // Test 2: Incorrect worker secret is rejected
  await test("2. Incorrect worker secret is rejected with 401", async () => {
    const { deliveryId } = await seedFixture();
    const { fetchFn, calls } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": "wrong-secret" },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 401);
    assert.equal(calls.length, 0);
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "pending");
  });

  // Test 3: Correct worker secret is accepted (and non-POST / OPTIONS behavior)
  await test("3. Correct worker secret is accepted; non-POST rejected with 405", async () => {
    const { fetchFn } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const getReq = new Request("https://edge.local/process-fcm-deliveries", {
      method: "GET",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const getRes = await handleFcmWorkerRequest(getReq, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(getRes.status, 405);

    const postReq = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const postRes = await handleFcmWorkerRequest(postReq, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(postRes.status, 200);
    assert.deepEqual(await postRes.json(), {
      claimed: 0,
      sent: 0,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });
  });

  // Test 4: Missing Firebase credentials fail safely
  await test("4. Missing Firebase credentials fail safely with 500 and do not claim", async () => {
    const { deliveryId } = await seedFixture();
    const { fetchFn, calls } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter({ FCM_WORKER_SECRET: VALID_WORKER_SECRET, FIREBASE_PROJECT_ID: "" }),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 500);
    const bodyText = await res.text();
    assert.ok(!bodyText.includes("BEGIN PRIVATE KEY"));
    assert.equal(calls.length, 0);
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "pending");
  });

  // Test 5: Invalid service-account JSON fails safely
  await test("5. Invalid service-account JSON fails safely without leaking or claiming", async () => {
    const { deliveryId } = await seedFixture();
    const { fetchFn, calls } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter({
        FCM_WORKER_SECRET: VALID_WORKER_SECRET,
        FIREBASE_PROJECT_ID: VALID_PROJECT_ID,
        FIREBASE_SERVICE_ACCOUNT_JSON: "not-valid-json-or-base64!!!",
      }),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 500);
    const bodyText = await res.text();
    assert.ok(!bodyText.includes("not-valid-json"));
    assert.equal(calls.length, 0);
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "pending");
  });

  // Test 6: Successful Firebase response changes record to sent (not delivered) + base64 SA support
  await test("6. Successful FCM 200 marks sent (never delivered) and supports base64 SA JSON", async () => {
    const { deliveryId, fcmToken, incidentId } = await seedFixture();
    const base64Sa = Buffer.from(SA_JSON, "utf8").toString("base64");
    const { fetchFn, calls } = makeMockFetch({
      fcmHandler: async () =>
        new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/msg-123` }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        }),
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter({
        FCM_WORKER_SECRET: VALID_WORKER_SECRET,
        FIREBASE_PROJECT_ID: VALID_PROJECT_ID,
        FIREBASE_SERVICE_ACCOUNT_JSON: base64Sa,
      }),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 1,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });

    assert.equal(calls.length, 2);
    assert.equal(calls[0].url, "https://oauth2.googleapis.com/token");
    assert.ok(String(calls[0].body).includes("assertion="));
    assert.equal(calls[1].body.message.token, fcmToken);
    assert.equal(calls[1].body.message.data.incident_id, incidentId);

    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "sent");
    assert.equal(row.provider_message_id, `projects/${VALID_PROJECT_ID}/messages/msg-123`);
    assert.ok(row.sent_at !== null);
    assert.equal(row.delivered_at, null);
    assert.equal(row.attempt_count, 1);
    assert.equal(row.claim_token, null);
    assert.equal(row.claimed_until, null);
  });

  // Test 7: Firebase 429 schedules a retry
  await test("7. Firebase HTTP 429 schedules retry without deactivating device", async () => {
    const { deliveryId, deviceId } = await seedFixture();
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () =>
        new Response(
          JSON.stringify({
            error: {
              code: 429,
              status: "RESOURCE_EXHAUSTED",
              details: [{ "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", errorCode: "QUOTA_EXCEEDED" }],
            },
          }),
          { status: 429, headers: { "Content-Type": "application/json", "Retry-After": "45" } },
        ),
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 1,
      failed: 0,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "attempted");
    assert.equal(row.attempt_count, 1);
    assert.equal(row.error_message, "fcm_quota_exceeded");
    assert.equal(row.claim_token, null);
    assert.ok(new Date(row.next_attempt_at).getTime() > Date.now() + 20_000);
    const dev = await getDeviceRow(deviceId);
    assert.equal(dev.is_active, true);
  });

  // Test 8: Firebase 5xx schedules a retry
  await test("8. Firebase HTTP 503 schedules retry with backoff", async () => {
    const { deliveryId, deviceId } = await seedFixture();
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () =>
        new Response(JSON.stringify({ error: { code: 503, status: "UNAVAILABLE" } }), {
          status: 503,
          headers: { "Content-Type": "application/json" },
        }),
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
      randomFn: () => 0.5,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 1,
      failed: 0,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "attempted");
    assert.equal(row.error_message, "fcm_http_503");
    const dev = await getDeviceRow(deviceId);
    assert.equal(dev.is_active, true);
  });

  // Test 9: Network failure schedules a retry
  await test("9. Network failure schedules retry without deactivating device", async () => {
    const { deliveryId, deviceId } = await seedFixture();
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () => {
        throw new Error("ECONNRESET simulated");
      },
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 1,
      failed: 0,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "attempted");
    assert.equal(row.error_message, "fcm_network_error");
    const dev = await getDeviceRow(deviceId);
    assert.equal(dev.is_active, true);
  });

  // Test 10: Confirmed UNREGISTERED token marks delivery failed & deactivates device
  await test("10. Confirmed UNREGISTERED marks failed and deactivates device", async () => {
    const { deliveryId, deviceId } = await seedFixture();
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () =>
        new Response(
          JSON.stringify({
            error: {
              code: 404,
              status: "NOT_FOUND",
              details: [{ "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", errorCode: "UNREGISTERED" }],
            },
          }),
          { status: 404, headers: { "Content-Type": "application/json" } },
        ),
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 0,
      failed: 1,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "failed");
    assert.equal(row.error_message, "fcm_unregistered");
    const dev = await getDeviceRow(deviceId);
    assert.equal(dev.is_active, false);
  });

  // Test 11: Generic INVALID_ARGUMENT does NOT deactivate the device
  await test("11. Generic INVALID_ARGUMENT marks failed without deactivating device", async () => {
    const { deliveryId, deviceId } = await seedFixture();
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () =>
        new Response(
          JSON.stringify({
            error: {
              code: 400,
              status: "INVALID_ARGUMENT",
              message: "Invalid field in notification payload",
              details: [{ "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", errorCode: "INVALID_ARGUMENT" }],
            },
          }),
          { status: 400, headers: { "Content-Type": "application/json" } },
        ),
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 0,
      failed: 1,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "failed");
    assert.equal(row.error_message, "fcm_invalid_argument");
    const dev = await getDeviceRow(deviceId);
    assert.equal(dev.is_active, true);
  });

  // Test 12: Resolved or cancelled incidents are not sent
  await test("12. Resolved or cancelled incidents are skipped without calling FCM", async () => {
    const { deliveryId } = await seedFixture({ incidentStatus: "resolved" });
    const { fetchFn, calls } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 0,
      failed: 0,
      skipped: 1,
    });
    assert.equal(calls.length, 0);
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "failed");
    assert.equal(row.error_message, "incident_not_active");
  });

  // Test 13: Inactive devices are not sent to
  await test("13. Inactive devices are skipped without calling FCM", async () => {
    const { deliveryId } = await seedFixture({ deviceActive: false });
    const { fetchFn, calls } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 0,
      failed: 0,
      skipped: 1,
    });
    assert.equal(calls.length, 0);
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "failed");
    assert.equal(row.error_message, "device_inactive_or_missing");
  });

  // Test 14: Repeated worker invocations do not resend completed deliveries
  await test("14. Repeated worker invocations do not resend already-sent deliveries", async () => {
    await seedFixture();
    const { fetchFn, calls } = makeMockFetch({
      fcmHandler: async () =>
        new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/msg-once` }), { status: 200 }),
    });
    const mkReq = () =>
      new Request("https://edge.local/process-fcm-deliveries", {
        method: "POST",
        headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
      });

    const res1 = await handleFcmWorkerRequest(mkReq(), {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal((await res1.json()).sent, 1);

    const res2 = await handleFcmWorkerRequest(mkReq(), {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.deepEqual(await res2.json(), {
      claimed: 0,
      sent: 0,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });
    assert.equal(calls.filter((c) => c.url.includes("messages:send")).length, 1);
  });

  // Test 15: Concurrent worker claims do not claim the same delivery
  await test("15. Concurrent worker invocations never claim or send the same delivery twice", async () => {
    const f1 = await seedFixture();
    const f2 = await seedFixture();
    const f3 = await seedFixture();
    const sentTokens = [];
    const { fetchFn } = makeMockFetch({
      fcmHandler: async (body) => {
        sentTokens.push(body.message.token);
        await new Promise((r) => setTimeout(r, 25));
        return new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/${randomUUID()}` }), {
          status: 200,
        });
      },
    });
    const mkReq = () =>
      new Request("https://edge.local/process-fcm-deliveries", {
        method: "POST",
        headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
      });

    const [r1, r2] = await Promise.all([
      handleFcmWorkerRequest(mkReq(), {
        getEnv: makeEnvGetter(baseEnv),
        createAdminClient: () => adminClient,
        fetchFn,
        getCorsHeaders: makeCorsHeaders,
        batchSize: 2,
      }),
      handleFcmWorkerRequest(mkReq(), {
        getEnv: makeEnvGetter(baseEnv),
        createAdminClient: () => adminClient,
        fetchFn,
        getCorsHeaders: makeCorsHeaders,
        batchSize: 2,
      }),
    ]);

    const b1 = await r1.json();
    const b2 = await r2.json();
    assert.equal(b1.claimed + b2.claimed, 3);
    assert.equal(b1.sent + b2.sent, 3);
    assert.equal(new Set(sentTokens).size, 3);
    assert.ok(sentTokens.includes(f1.fcmToken) && sentTokens.includes(f2.fcmToken) && sentTokens.includes(f3.fcmToken));
  });

  // Test 16: Expired claims can be recovered
  await test("16. Expired crashed worker claim lease is safely recovered", async () => {
    const { deliveryId } = await seedFixture({
      deliveryStatus: "attempted",
      attemptCount: 1,
      claimedUntilOffsetSql: "interval '-10 seconds'",
      nextAttemptOffsetSql: "interval '-10 seconds'",
      withClaimToken: true,
    });
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () =>
        new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/msg-recovered` }), { status: 200 }),
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 1,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "sent");
    assert.equal(row.attempt_count, 2);
  });

  // Test 17: Maximum retry attempts are enforced
  await test("17. Maximum retry attempts transitions final transient error to terminal failed", async () => {
    const { deliveryId, deviceId } = await seedFixture({
      deliveryStatus: "attempted",
      attemptCount: 4,
      nextAttemptOffsetSql: "interval '-5 seconds'",
    });
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () => new Response(JSON.stringify({ error: { code: 503 } }), { status: 503 }),
    });
    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
      maxAttempts: 5,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 0,
      failed: 1,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "failed");
    assert.equal(row.attempt_count, 5);
    assert.equal(row.error_message, "fcm_http_503");

    // Device stays active because HTTP 503 is transient server failure, not unregistered token
    const dev = await getDeviceRow(deviceId);
    assert.equal(dev.is_active, true);
  });

  // Test 18: No exact location or sensitive personal info in FCM payloads or logs + RPC role lockdown
  await test("18. FCM payloads and logs omit GPS coordinates and PII; RPCs restricted to service_role", async () => {
    const { incidentId } = await seedFixture({
      citizenPhone: "+15551234567",
      guardianPhone: "+15559876543",
    });
    const capturedLogs = [];
    const origError = console.error;
    const origLog = console.log;
    console.error = (...args) => capturedLogs.push(args.join(" "));
    console.log = (...args) => capturedLogs.push(args.join(" "));

    try {
      const { fetchFn, calls } = makeMockFetch({
        fcmHandler: async () =>
          new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/msg-clean` }), { status: 200 }),
      });
      const req = new Request("https://edge.local/process-fcm-deliveries", {
        method: "POST",
        headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
      });
      const res = await handleFcmWorkerRequest(req, {
        getEnv: makeEnvGetter(baseEnv),
        createAdminClient: () => adminClient,
        fetchFn,
        getCorsHeaders: makeCorsHeaders,
      });
      assert.equal(res.status, 200);

      const fcmCall = calls.find((c) => c.url.includes("messages:send"));
      assert.ok(fcmCall);
      assert.equal(fcmCall.body.message.notification.title, "SafeMesh Emergency Alert");
      assert.equal(fcmCall.body.message.android.priority, "HIGH");
      for (const [k, v] of Object.entries(fcmCall.body.message.data)) {
        assert.equal(typeof v, "string", `data.${k} must be a string`);
      }
      assert.equal(fcmCall.body.message.data.incident_id, incidentId);

      const serializedPayload = JSON.stringify(fcmCall.body);
      const allOutput = serializedPayload + "\n" + capturedLogs.join("\n");
      for (const forbidden of [
        "37.7749",
        "-122.4194",
        "37.7751",
        "-122.4192",
        "+15551234567",
        "+15559876543",
        "citizen-secret@example.com",
        "Sensitive Citizen Name",
        "penicillin",
        "BEGIN PRIVATE KEY",
        "mock-oauth-token-xyz",
        VALID_WORKER_SECRET,
      ]) {
        assert.ok(!allOutput.includes(forbidden), `Forbidden value leaked: ${forbidden}`);
      }

      // Verify anon and authenticated cannot invoke claim_fcm_deliveries
      await assert.rejects(
        () => execSql("BEGIN; SET LOCAL ROLE authenticated; SELECT * FROM public.claim_fcm_deliveries(1, 60, 5); ROLLBACK;"),
        /permission denied/i,
      );
      await assert.rejects(
        () => execSql("BEGIN; SET LOCAL ROLE anon; SELECT * FROM public.claim_fcm_deliveries(1, 60, 5); ROLLBACK;"),
        /permission denied/i,
      );
    } finally {
      console.error = origError;
      console.log = origLog;
    }
  });

  // Test 19: FCM request timeout treated as retryable & bounded default batch/lease
  await test("19. FCM request timeout aborts hung call, schedules retry, and defaults use safe 10-item / 120s lease", async () => {
    const { deliveryId, deviceId } = await seedFixture();
    let seenSignal = null;
    const { fetchFn } = makeMockFetch({
      fcmHandler: (_body, _idx, signal) =>
        new Promise((_resolve, reject) => {
          seenSignal = signal;
          signal.addEventListener(
            "abort",
            () => reject(new DOMException("The operation was aborted.", "AbortError")),
            { once: true },
          );
        }),
    });

    const req = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const res = await handleFcmWorkerRequest(req, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
      requestTimeoutMs: 40,
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      claimed: 1,
      sent: 0,
      retry_scheduled: 1,
      failed: 0,
      skipped: 0,
    });
    assert.ok(seenSignal instanceof AbortSignal);
    assert.equal(seenSignal.aborted, true);

    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "attempted");
    assert.equal(row.attempt_count, 1);
    assert.equal(row.error_message, "fcm_request_timeout");
    assert.equal(row.claim_token, null);
    assert.equal(row.claimed_until, null);
    const dev = await getDeviceRow(deviceId);
    assert.equal(dev.is_active, true);

    // Verify default batch size = 10 and default lease = 120s
    await resetDb();
    for (let i = 0; i < 12; i += 1) {
      await seedFixture();
    }
    const { fetchFn: okFetch } = makeMockFetch({
      fcmHandler: async () =>
        new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/${randomUUID()}` }), { status: 200 }),
    });
    const batchReq = new Request("https://edge.local/process-fcm-deliveries", {
      method: "POST",
      headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
    });
    const batchRes = await handleFcmWorkerRequest(batchReq, {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn: okFetch,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.equal(batchRes.status, 200);
    assert.deepEqual(await batchRes.json(), {
      claimed: 10,
      sent: 10,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });

    await execSql(`
      BEGIN;
      SET LOCAL ROLE service_role;
      SELECT count(*) FROM public.claim_fcm_deliveries();
      COMMIT;
    `);
    const leaseOut = await execSql(`
      SELECT json_build_object(
        'cnt', count(*),
        'min_secs', MIN(EXTRACT(EPOCH FROM (claimed_until - NOW())))
      )::text
      FROM public.notification_deliveries
      WHERE claim_token IS NOT NULL;
    `);
    const leaseLines = leaseOut.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
    const leaseStats = JSON.parse(leaseLines[leaseLines.length - 1]);
    assert.equal(leaseStats.cnt, 2);
    assert.ok(leaseStats.min_secs >= 110 && leaseStats.min_secs <= 125);
  });

  // Test 20: Claim-pair CHECK constraint rejects both inconsistent states & Migration 007 is rerunnable
  await test("20. Claim-pair constraint rejects both half-null states and Migration 007 is safely rerunnable", async () => {
    const f1 = await seedFixture();
    const f2 = await seedFixture({
      deliveryStatus: "attempted",
      attemptCount: 1,
      claimedUntilOffsetSql: "interval '60 seconds'",
      withClaimToken: true,
    });

    // Reject claim_token NOT NULL + claimed_until NULL
    await assert.rejects(
      () =>
        execSql(`
          UPDATE public.notification_deliveries
          SET claim_token = gen_random_uuid(), claimed_until = NULL
          WHERE id = '${f1.deliveryId}'::uuid;
        `),
      /chk_notification_deliveries_claim_pair/i,
    );

    // Reject claim_token NULL + claimed_until NOT NULL
    await assert.rejects(
      () =>
        execSql(`
          UPDATE public.notification_deliveries
          SET claim_token = NULL, claimed_until = NOW() + interval '60 seconds'
          WHERE id = '${f1.deliveryId}'::uuid;
        `),
      /chk_notification_deliveries_claim_pair/i,
    );

    // Simulate pre-existing orphaned half-null row from earlier Migration 007 draft,
    // re-run Migration 007, and confirm safe normalization + preserved rows.
    const f3 = await seedFixture();
    await execSql(`
      ALTER TABLE public.notification_deliveries DROP CONSTRAINT chk_notification_deliveries_claim_pair;
      UPDATE public.notification_deliveries SET claim_token = gen_random_uuid(), claimed_until = NULL WHERE id = '${f3.deliveryId}'::uuid;
    `);
    const migration007Sql = readFileSync("supabase/migrations/20261224000007_fcm_delivery_worker_queue.sql", "utf8");
    await execSql(migration007Sql);

    const row1 = await getDeliveryRow(f1.deliveryId);
    const row2 = await getDeliveryRow(f2.deliveryId);
    const row3 = await getDeliveryRow(f3.deliveryId);
    assert.equal(row1.status, "pending");
    assert.equal(row1.claim_token, null);
    assert.equal(row1.claimed_until, null);
    assert.equal(row2.status, "attempted");
    assert.ok(row2.claim_token !== null && row2.claimed_until !== null);
    assert.equal(row3.status, "pending");
    assert.equal(row3.claim_token, null);
    assert.equal(row3.claimed_until, null);
  });

  // Test 21: Real worker crash -> unexpired lease skips -> lease expiry -> successful reclaim
  await test("21. Active lease blocks reclaim until expiry, then crashed delivery is reclaimed and sent", async () => {
    const { deliveryId } = await seedFixture();

    // Simulate Worker 1 claiming the delivery and crashing before calling complete_fcm_delivery_attempt
    const claimRes = await adminClient.rpc("claim_fcm_deliveries", {
      p_batch_size: 10,
      p_lease_seconds: 120,
      p_max_attempts: 5,
    });
    assert.equal(claimRes.error, null);
    assert.equal(claimRes.data.length, 1);

    const { fetchFn, calls } = makeMockFetch({
      fcmHandler: async () =>
        new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/msg-reclaimed` }), { status: 200 }),
    });
    const mkReq = () =>
      new Request("https://edge.local/process-fcm-deliveries", {
        method: "POST",
        headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
      });

    // While Worker 1's lease is active, Worker 2 must NOT claim the row
    const activeRes = await handleFcmWorkerRequest(mkReq(), {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.deepEqual(await activeRes.json(), {
      claimed: 0,
      sent: 0,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });
    assert.equal(calls.length, 0);

    // Expire Worker 1's crashed lease
    await execSql(`
      UPDATE public.notification_deliveries
      SET claimed_until = NOW() - interval '1 second'
      WHERE id = '${deliveryId}'::uuid;
    `);

    // Worker 2 reclaims and delivers successfully
    const recoverRes = await handleFcmWorkerRequest(mkReq(), {
      getEnv: makeEnvGetter(baseEnv),
      createAdminClient: () => adminClient,
      fetchFn,
      getCorsHeaders: makeCorsHeaders,
    });
    assert.deepEqual(await recoverRes.json(), {
      claimed: 1,
      sent: 1,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });
    const row = await getDeliveryRow(deliveryId);
    assert.equal(row.status, "sent");
    assert.equal(row.attempt_count, 2);
    assert.equal(row.provider_message_id, `projects/${VALID_PROJECT_ID}/messages/msg-reclaimed`);
  });

  // Test 22: Stale worker completion after another worker has reclaimed &/or completed
  await test("22. Stale worker cannot overwrite an in-flight reclaim or completed delivery", async () => {
    const { deliveryId, deviceId } = await seedFixture();

    // Worker 1 claims
    const c1 = await adminClient.rpc("claim_fcm_deliveries", {
      p_batch_size: 10,
      p_lease_seconds: 120,
      p_max_attempts: 5,
    });
    const token1 = c1.data[0].claim_token;

    // Lease expires and Worker 2 reclaims (new claim_token = token2)
    await execSql(`
      UPDATE public.notification_deliveries
      SET claimed_until = NOW() - interval '1 second'
      WHERE id = '${deliveryId}'::uuid;
    `);
    const c2 = await adminClient.rpc("claim_fcm_deliveries", {
      p_batch_size: 10,
      p_lease_seconds: 120,
      p_max_attempts: 5,
    });
    const token2 = c2.data[0].claim_token;
    assert.notEqual(token1, token2);

    // Stale Worker 1 attempts to report UNREGISTERED (with device deactivation) while Worker 2 holds token2
    const staleFail = await adminClient.rpc("complete_fcm_delivery_attempt", {
      p_delivery_id: deliveryId,
      p_claim_token: token1,
      p_outcome: "failed",
      p_error_code: "fcm_unregistered",
      p_deactivate_device: true,
    });
    assert.equal(staleFail.error, null);
    assert.equal(staleFail.data.updated, false);
    assert.equal(staleFail.data.reason, "lease_lost");
    assert.equal((await getDeviceRow(deviceId)).is_active, true);

    // Worker 2 finishes and marks sent using token2
    const worker2Sent = await adminClient.rpc("complete_fcm_delivery_attempt", {
      p_delivery_id: deliveryId,
      p_claim_token: token2,
      p_outcome: "sent",
      p_provider_message_id: "projects/p/messages/winner-w2",
    });
    assert.equal(worker2Sent.data.updated, true);
    assert.equal(worker2Sent.data.status, "sent");

    // Stale Worker 1 now also attempts to overwrite with 'sent' or 'failed'
    const staleOverwrite = await adminClient.rpc("complete_fcm_delivery_attempt", {
      p_delivery_id: deliveryId,
      p_claim_token: token1,
      p_outcome: "sent",
      p_provider_message_id: "projects/p/messages/stale-w1",
    });
    assert.equal(staleOverwrite.data.updated, false);
    assert.equal(staleOverwrite.data.reason, "already_terminal");

    const finalRow = await getDeliveryRow(deliveryId);
    assert.equal(finalRow.status, "sent");
    assert.equal(finalRow.provider_message_id, "projects/p/messages/winner-w2");
  });

  // Test 23: Retry exhaustion after crashed final attempt + bounded SQL retry delay
  await test("23. Crashed final attempt is finalized as failed without re-sending, and SQL retry delay is capped", async () => {
    const { deliveryId } = await seedFixture({
      deliveryStatus: "attempted",
      attemptCount: 1,
      nextAttemptOffsetSql: "interval '-1 second'",
    });

    // Claim attempt 2 and test SQL retry delay ceiling (capped at 3600s)
    const c2 = await adminClient.rpc("claim_fcm_deliveries", { p_batch_size: 10, p_lease_seconds: 120, p_max_attempts: 5 });
    const r2 = await adminClient.rpc("complete_fcm_delivery_attempt", {
      p_delivery_id: deliveryId,
      p_claim_token: c2.data[0].claim_token,
      p_outcome: "retry",
      p_error_code: "fcm_http_429",
      p_retry_after_seconds: 999999,
      p_max_attempts: 5,
    });
    assert.equal(r2.data.status, "retry_scheduled");
    const cappedSecs = Number(
      await execSql(`SELECT EXTRACT(EPOCH FROM (next_attempt_at - NOW())) FROM public.notification_deliveries WHERE id = '${deliveryId}'::uuid;`),
    );
    assert.ok(cappedSecs <= 3605 && cappedSecs >= 3580);

    // Move row to max attempt (5) and simulate crash before completion
    await execSql(`
      UPDATE public.notification_deliveries
      SET attempt_count = 4, next_attempt_at = NOW() - interval '1 second'
      WHERE id = '${deliveryId}'::uuid;
    `);
    const c5 = await adminClient.rpc("claim_fcm_deliveries", { p_batch_size: 10, p_lease_seconds: 120, p_max_attempts: 5 });
    assert.equal(c5.data.length, 1);
    assert.equal(c5.data[0].attempt_count, 5);

    // Expire attempt 5 lease without completion (crashed worker)
    await execSql(`
      UPDATE public.notification_deliveries
      SET claimed_until = NOW() - interval '1 second'
      WHERE id = '${deliveryId}'::uuid;
    `);

    // Next worker invocation must finalize as failed and NOT invoke Firebase
    const { fetchFn, calls } = makeMockFetch({ fcmHandler: async () => new Response("{}") });
    const res = await handleFcmWorkerRequest(
      new Request("https://edge.local/process-fcm-deliveries", {
        method: "POST",
        headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
      }),
      {
        getEnv: makeEnvGetter(baseEnv),
        createAdminClient: () => adminClient,
        fetchFn,
        getCorsHeaders: makeCorsHeaders,
      },
    );
    assert.deepEqual(await res.json(), {
      claimed: 0,
      sent: 0,
      retry_scheduled: 0,
      failed: 0,
      skipped: 0,
    });
    assert.equal(calls.length, 0);

    const finalRow = await getDeliveryRow(deliveryId);
    assert.equal(finalRow.status, "failed");
    assert.equal(finalRow.attempt_count, 5);
    assert.equal(finalRow.claim_token, null);
    assert.equal(finalRow.claimed_until, null);
  });

  // Test 24: Accurate sent vs delivered status handling & recipient receipt authorization
  await test("24. Sent never implies delivered; only genuine recipient confirmation transitions to delivered", async () => {
    const { deliveryId, guardianId, citizenId } = await seedFixture();
    const { fetchFn } = makeMockFetch({
      fcmHandler: async () =>
        new Response(JSON.stringify({ name: `projects/${VALID_PROJECT_ID}/messages/msg-receipt` }), { status: 200 }),
    });
    const res = await handleFcmWorkerRequest(
      new Request("https://edge.local/process-fcm-deliveries", {
        method: "POST",
        headers: { "x-fcm-worker-secret": VALID_WORKER_SECRET },
      }),
      {
        getEnv: makeEnvGetter(baseEnv),
        createAdminClient: () => adminClient,
        fetchFn,
        getCorsHeaders: makeCorsHeaders,
      },
    );
    assert.equal((await res.json()).sent, 1);

    const afterSend = await getDeliveryRow(deliveryId);
    assert.equal(afterSend.status, "sent");
    assert.equal(afterSend.delivered_at, null);

    // Wrong user calling record_fcm_delivery_receipt cannot mark delivered
    const wrongReceipt = await execSql(`
      BEGIN;
      SET LOCAL ROLE authenticated;
      SELECT set_config('request.jwt.claim.sub', '${citizenId}', true);
      SELECT public.record_fcm_delivery_receipt('${afterSend.idempotency_key}');
      COMMIT;
    `);
    assert.equal(wrongReceipt.split(/\r?\n/).pop(), "f");
    assert.equal((await getDeliveryRow(deliveryId)).status, "sent");

    // Genuine intended recipient calling record_fcm_delivery_receipt transitions sent -> delivered
    const validReceipt = await execSql(`
      BEGIN;
      SET LOCAL ROLE authenticated;
      SELECT set_config('request.jwt.claim.sub', '${guardianId}', true);
      SELECT public.record_fcm_delivery_receipt('${afterSend.idempotency_key}');
      COMMIT;
    `);
    assert.equal(validReceipt.split(/\r?\n/).pop(), "t");

    const afterReceipt = await getDeliveryRow(deliveryId);
    assert.equal(afterReceipt.status, "delivered");
    assert.ok(afterReceipt.delivered_at !== null);

    // Subsequent status regression from delivered -> sent is blocked by monotonic trigger
    await assert.rejects(
      () => execSql(`UPDATE public.notification_deliveries SET status = 'sent' WHERE id = '${deliveryId}'::uuid;`),
      /cannot regress|cannot.*regress/i,
    );
  });

  console.log(`\nALL ${passed} FCM WORKER TESTS PASSED`);
}

runTests().catch((err) => {
  console.error(err);
  process.exit(1);
});
