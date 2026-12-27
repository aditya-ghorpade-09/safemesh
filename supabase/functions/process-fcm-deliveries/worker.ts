import type { SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.49.1";

export type FetchLike = typeof fetch;

export interface FcmWorkerDeps {
  getEnv: (name: string) => string | undefined;
  createAdminClient: () => SupabaseClient;
  fetchFn?: FetchLike;
  getCorsHeaders: (req: Request) => Record<string, string>;
  nowMs?: () => number;
  randomFn?: () => number;
  batchSize?: number;
  leaseSeconds?: number;
  maxAttempts?: number;
  requestTimeoutMs?: number;
}

export interface ClaimedFcmDelivery {
  delivery_id: string;
  incident_id: string;
  recipient_user_id: string | null;
  emergency_contact_id: string | null;
  device_id: string | null;
  idempotency_key: string;
  attempt_count: number;
  claim_token: string;
  incident_status: string;
  trigger_source: string;
  device_exists: boolean;
  device_is_active: boolean;
  fcm_token: string | null;
  recipient_type: "guardian" | "emergency_contact";
}

interface ServiceAccountCredentials {
  projectId: string;
  clientEmail: string;
  privateKeyPem: string;
  tokenUri: string;
}

interface FcmSendOutcome {
  outcome: "sent" | "retry" | "failed";
  providerMessageId?: string;
  errorCode?: string;
  retryAfterSeconds?: number;
  deactivateDevice?: boolean;
}

// Safe sequential batch sizing: max 1 OAuth call (5s) + 10 FCM calls (5s each) = 55s
// worst-case network wait, well below the 120s default claim lease.
const DEFAULT_BATCH_SIZE = 10;
const DEFAULT_LEASE_SECONDS = 120;
const DEFAULT_MAX_ATTEMPTS = 5;
const DEFAULT_REQUEST_TIMEOUT_MS = 5_000;
const FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
const DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token";
const MAX_BACKOFF_SECONDS = 300;
const BASE_BACKOFF_SECONDS = 15;

function jsonResponseWithCors(
  req: Request,
  status: number,
  body: Record<string, unknown>,
  getCorsHeaders: (req: Request) => Record<string, string>,
): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      ...getCorsHeaders(req),
      "Content-Type": "application/json",
    },
  });
}

/**
 * Constant-time UTF-8 string comparison without early exit.
 */
export function timingSafeEqualString(a: string, b: string): boolean {
  const encoder = new TextEncoder();
  const bytesA = encoder.encode(a);
  const bytesB = encoder.encode(b);
  const maxLen = Math.max(bytesA.length, bytesB.length);
  let diff = bytesA.length ^ bytesB.length;
  for (let i = 0; i < maxLen; i += 1) {
    const byteA = i < bytesA.length ? bytesA[i] : 0;
    const byteB = i < bytesB.length ? bytesB[i] : 0;
    diff |= byteA ^ byteB;
  }
  return diff === 0;
}

function base64UrlEncodeBytes(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function base64UrlEncodeString(value: string): string {
  return base64UrlEncodeBytes(new TextEncoder().encode(value));
}

function decodeBase64Utf8(encoded: string): string {
  const normalized = encoded.replace(/-/g, "+").replace(/_/g, "/");
  const binary = atob(normalized);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i);
  }
  return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
}

function parseServiceAccountJson(rawValue: string): Record<string, unknown> {
  const trimmed = rawValue.trim();
  const jsonText = trimmed.startsWith("{") ? trimmed : decodeBase64Utf8(trimmed);
  const parsed = JSON.parse(jsonText);
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("Service account payload is not an object.");
  }
  return parsed as Record<string, unknown>;
}

function pemToPkcs8Bytes(pem: string): Uint8Array {
  const normalized = pem.replace(/\\n/g, "\n").trim();
  const header = "-----BEGIN PRIVATE KEY-----";
  const footer = "-----END PRIVATE KEY-----";
  const startIdx = normalized.indexOf(header);
  const endIdx = normalized.indexOf(footer);
  if (startIdx === -1 || endIdx === -1 || endIdx <= startIdx) {
    throw new Error("Missing PKCS#8 private key boundaries.");
  }
  const base64Body = normalized
    .slice(startIdx + header.length, endIdx)
    .replace(/\s+/g, "");
  if (!base64Body) {
    throw new Error("Empty PKCS#8 private key body.");
  }
  const binary = atob(base64Body);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

export function validateFirebaseCredentials(
  getEnv: (name: string) => string | undefined,
): ServiceAccountCredentials {
  const projectId = getEnv("FIREBASE_PROJECT_ID")?.trim() ?? "";
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{1,126}$/.test(projectId)) {
    throw new Error("FIREBASE_PROJECT_ID is missing or invalid.");
  }

  const rawServiceAccount = getEnv("FIREBASE_SERVICE_ACCOUNT_JSON")?.trim() ?? "";
  if (!rawServiceAccount) {
    throw new Error("FIREBASE_SERVICE_ACCOUNT_JSON is missing.");
  }

  let parsed: Record<string, unknown>;
  try {
    parsed = parseServiceAccountJson(rawServiceAccount);
  } catch {
    throw new Error("FIREBASE_SERVICE_ACCOUNT_JSON is malformed.");
  }

  const clientEmail =
    typeof parsed.client_email === "string" ? parsed.client_email.trim() : "";
  const privateKeyPem =
    typeof parsed.private_key === "string" ? parsed.private_key.trim() : "";
  const rawTokenUri =
    typeof parsed.token_uri === "string" && parsed.token_uri.trim().length > 0
      ? parsed.token_uri.trim()
      : DEFAULT_TOKEN_URI;

  if (!clientEmail || !clientEmail.includes("@")) {
    throw new Error("Service account client_email is invalid.");
  }

  if (!privateKeyPem) {
    throw new Error("Service account private_key is missing.");
  }

  let tokenUrl: URL;
  try {
    tokenUrl = new URL(rawTokenUri);
  } catch {
    throw new Error("Service account token_uri is invalid.");
  }
  if (tokenUrl.protocol !== "https:") {
    throw new Error("Service account token_uri must use HTTPS.");
  }

  return {
    projectId,
    clientEmail,
    privateKeyPem,
    tokenUri: tokenUrl.toString(),
  };
}

async function importServiceAccountKey(privateKeyPem: string): Promise<CryptoKey> {
  const pkcs8Bytes = pemToPkcs8Bytes(privateKeyPem);
  const buffer = new ArrayBuffer(pkcs8Bytes.byteLength);
  new Uint8Array(buffer).set(pkcs8Bytes);
  return await crypto.subtle.importKey(
    "pkcs8",
    buffer,
    {
      name: "RSASSA-PKCS1-v1_5",
      hash: "SHA-256",
    },
    false,
    ["sign"],
  );
}

async function fetchJsonWithTimeout(
  fetchFn: FetchLike,
  url: string,
  init: RequestInit,
  timeoutMs: number,
): Promise<{ ok: true; res: Response; body: unknown } | { ok: false; timedOut: boolean }> {
  const controller = new AbortController();
  const timeoutId = setTimeout(() => {
    controller.abort();
  }, timeoutMs);

  try {
    const res = await fetchFn(url, {
      ...init,
      signal: controller.signal,
    });
    let body: unknown = null;
    try {
      body = await res.json();
    } catch {
      body = null;
    }
    return { ok: true, res, body };
  } catch {
    return { ok: false, timedOut: controller.signal.aborted };
  } finally {
    clearTimeout(timeoutId);
  }
}

async function fetchFirebaseAccessToken(
  creds: ServiceAccountCredentials,
  signingKey: CryptoKey,
  fetchFn: FetchLike,
  nowMs: () => number,
  requestTimeoutMs: number,
): Promise<{ ok: true; accessToken: string } | { ok: false; transient: boolean }> {
  const issuedAtSec = Math.floor(nowMs() / 1000);
  const header = base64UrlEncodeString(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = base64UrlEncodeString(
    JSON.stringify({
      iss: creds.clientEmail,
      scope: FCM_SCOPE,
      aud: creds.tokenUri,
      iat: issuedAtSec,
      exp: issuedAtSec + 3600,
    }),
  );

  const unsignedJwt = `${header}.${claims}`;
  const sigBuf = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    signingKey,
    new TextEncoder().encode(unsignedJwt),
  );
  const assertion = `${unsignedJwt}.${base64UrlEncodeBytes(new Uint8Array(sigBuf))}`;

  const fetchResult = await fetchJsonWithTimeout(
    fetchFn,
    creds.tokenUri,
    {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
      },
      body: new URLSearchParams({
        grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
        assertion,
      }).toString(),
    },
    requestTimeoutMs,
  );

  if (!fetchResult.ok) {
    return { ok: false, transient: true };
  }

  const { res, body } = fetchResult;

  if (res.status === 429 || res.status >= 500) {
    return { ok: false, transient: true };
  }

  if (!res.ok) {
    return { ok: false, transient: false };
  }

  if (
    body &&
    typeof body === "object" &&
    "access_token" in body &&
    typeof (body as Record<string, unknown>).access_token === "string" &&
    String((body as Record<string, unknown>).access_token).trim().length > 0
  ) {
    return {
      ok: true,
      accessToken: String((body as Record<string, unknown>).access_token).trim(),
    };
  }

  return { ok: false, transient: true };
}

function computeRetryDelaySeconds(
  attemptCount: number,
  retryAfterHeader: string | null,
  randomFn: () => number,
): number {
  if (retryAfterHeader) {
    const numeric = Number(retryAfterHeader.trim());
    if (Number.isFinite(numeric) && numeric >= 0) {
      return Math.min(Math.max(Math.ceil(numeric), 1), 3600);
    }
  }

  const exponent = Math.max(0, Math.min(attemptCount - 1, 10));
  const rawSeconds = Math.min(
    BASE_BACKOFF_SECONDS * (2 ** exponent),
    MAX_BACKOFF_SECONDS,
  );
  const jitterFactor = 0.75 + Math.min(Math.max(randomFn(), 0), 1) * 0.5;
  return Math.max(1, Math.round(rawSeconds * jitterFactor));
}

function buildFcmPayload(delivery: ClaimedFcmDelivery): Record<string, unknown> {
  const body =
    delivery.recipient_type === "emergency_contact"
      ? "A trusted contact has triggered a SafeMesh emergency alert. Open SafeMesh for details."
      : "An emergency SOS alert is active nearby. Open SafeMesh to view and respond.";

  return {
    message: {
      token: delivery.fcm_token!.trim(),
      notification: {
        title: "SafeMesh Emergency Alert",
        body,
      },
      data: {
        type: "sos_alert",
        incident_id: String(delivery.incident_id),
        recipient_type: String(delivery.recipient_type),
        trigger_source: String(delivery.trigger_source),
        idempotency_key: String(delivery.idempotency_key),
      },
      android: {
        priority: "HIGH",
        notification: {
          channel_id: "safemesh_sos_alerts",
        },
      },
    },
  };
}

function classifyFcmError(
  status: number,
  body: unknown,
  attemptCount: number,
  retryAfterHeader: string | null,
  randomFn: () => number,
): FcmSendOutcome {
  const errorObj =
    body && typeof body === "object" && "error" in body && body.error && typeof body.error === "object"
      ? (body.error as Record<string, unknown>)
      : null;
  const rpcStatus = typeof errorObj?.status === "string" ? errorObj.status : "";
  const details = Array.isArray(errorObj?.details) ? errorObj.details : [];

  let fcmErrorCode = "";
  const invalidFields: string[] = [];

  for (const detail of details) {
    if (!detail || typeof detail !== "object") continue;
    const record = detail as Record<string, unknown>;
    if (typeof record.errorCode === "string" && !fcmErrorCode) {
      fcmErrorCode = record.errorCode;
    }
    if (Array.isArray(record.fieldViolations)) {
      for (const fv of record.fieldViolations) {
        if (fv && typeof fv === "object" && typeof (fv as Record<string, unknown>).field === "string") {
          invalidFields.push(String((fv as Record<string, unknown>).field));
        }
      }
    }
  }

  // Confirmed unregistered token -> terminal failure + deactivate device token
  if (fcmErrorCode === "UNREGISTERED") {
    return {
      outcome: "failed",
      errorCode: "fcm_unregistered",
      deactivateDevice: true,
    };
  }

  // Explicit token-field validation failure -> terminal failure + deactivate device token
  if (
    status === 400 &&
    invalidFields.some((field) => field === "message.token" || field.endsWith(".token"))
  ) {
    return {
      outcome: "failed",
      errorCode: "fcm_invalid_token",
      deactivateDevice: true,
    };
  }

  // Transient rate limit / server error -> retry with bounded backoff + jitter
  if (
    status === 429 ||
    status >= 500 ||
    fcmErrorCode === "UNAVAILABLE" ||
    fcmErrorCode === "INTERNAL" ||
    fcmErrorCode === "QUOTA_EXCEEDED" ||
    rpcStatus === "UNAVAILABLE" ||
    rpcStatus === "RESOURCE_EXHAUSTED"
  ) {
    return {
      outcome: "retry",
      errorCode: fcmErrorCode ? `fcm_${fcmErrorCode.toLowerCase()}` : `fcm_http_${status}`,
      retryAfterSeconds: computeRetryDelaySeconds(attemptCount, retryAfterHeader, randomFn),
      deactivateDevice: false,
    };
  }

  // Authentication / configuration errors must never deactivate recipient devices
  if (
    status === 401 ||
    status === 403 ||
    fcmErrorCode === "SENDER_ID_MISMATCH" ||
    fcmErrorCode === "THIRD_PARTY_AUTH_ERROR" ||
    rpcStatus === "UNAUTHENTICATED" ||
    rpcStatus === "PERMISSION_DENIED"
  ) {
    if (status === 401 || rpcStatus === "UNAUTHENTICATED") {
      return {
        outcome: "retry",
        errorCode: "fcm_unauthenticated",
        retryAfterSeconds: computeRetryDelaySeconds(attemptCount, retryAfterHeader, randomFn),
        deactivateDevice: false,
      };
    }
    return {
      outcome: "failed",
      errorCode: fcmErrorCode ? `fcm_${fcmErrorCode.toLowerCase()}` : `fcm_auth_http_${status}`,
      deactivateDevice: false,
    };
  }

  // Generic INVALID_ARGUMENT or malformed request -> terminal failure without touching device status
  if (status === 400 || fcmErrorCode === "INVALID_ARGUMENT" || rpcStatus === "INVALID_ARGUMENT") {
    return {
      outcome: "failed",
      errorCode: "fcm_invalid_argument",
      deactivateDevice: false,
    };
  }

  return {
    outcome: "failed",
    errorCode: `fcm_http_${status}`,
    deactivateDevice: false,
  };
}

async function sendSingleFcmDelivery(
  projectId: string,
  accessToken: string,
  delivery: ClaimedFcmDelivery,
  fetchFn: FetchLike,
  randomFn: () => number,
  requestTimeoutMs: number,
): Promise<FcmSendOutcome> {
  const endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(projectId)}/messages:send`;
  const payload = buildFcmPayload(delivery);

  const fetchResult = await fetchJsonWithTimeout(
    fetchFn,
    endpoint,
    {
      method: "POST",
      headers: {
        Authorization: `Bearer ${accessToken}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify(payload),
    },
    requestTimeoutMs,
  );

  if (!fetchResult.ok) {
    return {
      outcome: "retry",
      errorCode: fetchResult.timedOut ? "fcm_request_timeout" : "fcm_network_error",
      retryAfterSeconds: computeRetryDelaySeconds(delivery.attempt_count, null, randomFn),
      deactivateDevice: false,
    };
  }

  const { res, body: parsedBody } = fetchResult;

  if (res.ok) {
    const providerMessageId =
      parsedBody && typeof parsedBody === "object" && "name" in parsedBody &&
        typeof (parsedBody as Record<string, unknown>).name === "string"
        ? String((parsedBody as Record<string, unknown>).name).trim()
        : "";
    if (!providerMessageId) {
      return {
        outcome: "retry",
        errorCode: "fcm_missing_message_id",
        retryAfterSeconds: computeRetryDelaySeconds(delivery.attempt_count, null, randomFn),
        deactivateDevice: false,
      };
    }
    return {
      outcome: "sent",
      providerMessageId,
    };
  }

  return classifyFcmError(
    res.status,
    parsedBody,
    delivery.attempt_count,
    res.headers.get("retry-after"),
    randomFn,
  );
}

function getEligibilityErrorCode(delivery: ClaimedFcmDelivery): string | null {
  if (delivery.incident_status !== "active") {
    return "incident_not_active";
  }
  if (!delivery.device_exists || !delivery.device_is_active) {
    return "device_inactive_or_missing";
  }
  if (typeof delivery.fcm_token !== "string" || delivery.fcm_token.trim().length === 0) {
    return "missing_fcm_token";
  }
  return null;
}

export async function handleFcmWorkerRequest(
  req: Request,
  deps: FcmWorkerDeps,
): Promise<Response> {
  const {
    getEnv,
    createAdminClient,
    fetchFn = fetch,
    getCorsHeaders,
    nowMs = () => Date.now(),
    randomFn = () => Math.random(),
    batchSize = DEFAULT_BATCH_SIZE,
    leaseSeconds = DEFAULT_LEASE_SECONDS,
    maxAttempts = DEFAULT_MAX_ATTEMPTS,
    requestTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
  } = deps;

  if (req.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: getCorsHeaders(req) });
  }

  if (req.method !== "POST") {
    return jsonResponseWithCors(
      req,
      405,
      { error: "Method not allowed." },
      getCorsHeaders,
    );
  }

  const providedSecret = req.headers.get("x-fcm-worker-secret") ?? "";
  if (providedSecret.trim().length === 0) {
    return jsonResponseWithCors(req, 401, { error: "Unauthorized." }, getCorsHeaders);
  }

  const expectedSecret = getEnv("FCM_WORKER_SECRET")?.trim() ?? "";
  if (!expectedSecret) {
    console.error("process-fcm-deliveries: FCM_WORKER_SECRET is missing.");
    return jsonResponseWithCors(
      req,
      500,
      { error: "Worker configuration error." },
      getCorsHeaders,
    );
  }

  if (!timingSafeEqualString(providedSecret, expectedSecret)) {
    return jsonResponseWithCors(req, 401, { error: "Unauthorized." }, getCorsHeaders);
  }

  let creds: ServiceAccountCredentials;
  let signingKey: CryptoKey;
  try {
    creds = validateFirebaseCredentials(getEnv);
    signingKey = await importServiceAccountKey(creds.privateKeyPem);
  } catch {
    console.error("process-fcm-deliveries: Invalid or missing Firebase configuration.");
    return jsonResponseWithCors(
      req,
      500,
      { error: "Firebase messaging credentials are invalid or not configured." },
      getCorsHeaders,
    );
  }

  const adminClient = createAdminClient();
  const { data: claimedRows, error: claimError } = await adminClient.rpc(
    "claim_fcm_deliveries",
    {
      p_batch_size: batchSize,
      p_lease_seconds: leaseSeconds,
      p_max_attempts: maxAttempts,
    },
  );

  if (claimError) {
    console.error("process-fcm-deliveries: claim_fcm_deliveries RPC failed.");
    return jsonResponseWithCors(
      req,
      500,
      { error: "Failed to claim pending FCM deliveries." },
      getCorsHeaders,
    );
  }

  const deliveries = Array.isArray(claimedRows)
    ? (claimedRows as ClaimedFcmDelivery[])
    : [];

  const summary = {
    claimed: deliveries.length,
    sent: 0,
    retry_scheduled: 0,
    failed: 0,
    skipped: 0,
  };

  if (deliveries.length === 0) {
    return jsonResponseWithCors(req, 200, summary, getCorsHeaders);
  }

  const eligibleDeliveries: ClaimedFcmDelivery[] = [];
  for (const delivery of deliveries) {
    const ineligibilityCode = getEligibilityErrorCode(delivery);
    if (ineligibilityCode) {
      const { error: skipError } = await adminClient.rpc(
        "complete_fcm_delivery_attempt",
        {
          p_delivery_id: delivery.delivery_id,
          p_claim_token: delivery.claim_token,
          p_outcome: "skipped",
          p_provider_message_id: null,
          p_error_code: ineligibilityCode,
          p_retry_after_seconds: null,
          p_max_attempts: maxAttempts,
          p_deactivate_device: false,
        },
      );
      if (skipError) {
        console.error(
          `process-fcm-deliveries: failed recording skip for delivery ${delivery.delivery_id}`,
        );
      } else {
        summary.skipped += 1;
      }
      continue;
    }
    eligibleDeliveries.push(delivery);
  }

  if (eligibleDeliveries.length === 0) {
    return jsonResponseWithCors(req, 200, summary, getCorsHeaders);
  }

  const tokenResult = await fetchFirebaseAccessToken(
    creds,
    signingKey,
    fetchFn,
    nowMs,
    requestTimeoutMs,
  );
  if (!tokenResult.ok) {
    console.error("process-fcm-deliveries: Failed to obtain Firebase OAuth access token.");
    for (const delivery of eligibleDeliveries) {
      await adminClient.rpc("complete_fcm_delivery_attempt", {
        p_delivery_id: delivery.delivery_id,
        p_claim_token: delivery.claim_token,
        p_outcome: "retry",
        p_provider_message_id: null,
        p_error_code: tokenResult.transient ? "oauth_transient_error" : "oauth_auth_error",
        p_retry_after_seconds: computeRetryDelaySeconds(delivery.attempt_count, null, randomFn),
        p_max_attempts: maxAttempts,
        p_deactivate_device: false,
      });
    }
    return jsonResponseWithCors(
      req,
      tokenResult.transient ? 503 : 500,
      { error: "Failed to authenticate with Firebase messaging." },
      getCorsHeaders,
    );
  }

  for (const delivery of eligibleDeliveries) {
    const sendOutcome = await sendSingleFcmDelivery(
      creds.projectId,
      tokenResult.accessToken,
      delivery,
      fetchFn,
      randomFn,
      requestTimeoutMs,
    );

    const { data: completionData, error: completionError } = await adminClient.rpc(
      "complete_fcm_delivery_attempt",
      {
        p_delivery_id: delivery.delivery_id,
        p_claim_token: delivery.claim_token,
        p_outcome: sendOutcome.outcome,
        p_provider_message_id: sendOutcome.providerMessageId ?? null,
        p_error_code: sendOutcome.errorCode ?? null,
        p_retry_after_seconds: sendOutcome.retryAfterSeconds ?? null,
        p_max_attempts: maxAttempts,
        p_deactivate_device: Boolean(sendOutcome.deactivateDevice),
      },
    );

    if (completionError) {
      console.error(
        `process-fcm-deliveries: failed updating delivery ${delivery.delivery_id}`,
      );
      continue;
    }

    const result =
      completionData && typeof completionData === "object"
        ? (completionData as Record<string, unknown>)
        : {};

    if (result.updated === true) {
      if (result.status === "sent") {
        summary.sent += 1;
      } else if (result.status === "retry_scheduled") {
        summary.retry_scheduled += 1;
      } else if (result.status === "failed") {
        summary.failed += 1;
      }
    } else {
      summary.skipped += 1;
    }
  }

  return jsonResponseWithCors(req, 200, summary, getCorsHeaders);
}
