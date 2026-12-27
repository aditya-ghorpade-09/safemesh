import { getCorsHeaders, jsonResponse } from "../_shared/cors.ts";
import {
  AuthError,
  createServiceRoleClient,
  requireAuthenticatedUser,
} from "../_shared/supabaseAdmin.ts";

interface SafeTimerRequest {
  action?:
    | "start"
    | "extend"
    | "enter_expiry_pending"
    | "cancel"
    | "trigger"
    | "reconcile"
    | "backup_tick";
  timer_id?: string;
  duration_seconds?: number;
  extra_seconds?: number;
  pin?: string;
  latitude?: number | null;
  longitude?: number | null;
  accuracy_meters?: number | null;
  recorded_at?: string | null;
}

interface AtomicTriggerResult {
  outcome: string;
  triggered: boolean;
  entered_expiry_pending?: boolean;
  duplicate_prevented?: boolean;
  incident_created?: boolean;
  recovered?: boolean;
  active_incident_conflict?: boolean;
  historical_incident_conflict?: boolean;
  conflicting_incident_id?: string | null;
  conflicting_incident_status?: string | null;
  conflict_recorded_at?: string | null;
  notified_guardian_count?: number;
  queued_push_count?: number;
  server_now?: string;
  timer?: Record<string, unknown> | null;
  incident?: Record<string, unknown> | null;
}

interface ParsedLocationResult {
  latitude: number | null;
  longitude: number | null;
  accuracy_meters: number | null;
  recorded_at: string | null;
}

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const MAX_PG_INT32 = 2_147_483_647;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;

function timingSafeEqualString(a: string, b: string): boolean {
  const encoder = new TextEncoder();
  const aBytes = encoder.encode(a);
  const bBytes = encoder.encode(b);
  const maxLen = Math.max(aBytes.length, bBytes.length);
  let diff = aBytes.length ^ bBytes.length;
  for (let i = 0; i < maxLen; i++) {
    diff |= (aBytes[i] ?? 0) ^ (bBytes[i] ?? 0);
  }
  return diff === 0;
}

function validateOptionalLocation(
  body: SafeTimerRequest,
): { ok: true; location: ParsedLocationResult } | { ok: false; error: string } {
  const hasLat = body.latitude !== undefined && body.latitude !== null;
  const hasLng = body.longitude !== undefined && body.longitude !== null;

  if (!hasLat && !hasLng) {
    return {
      ok: true,
      location: {
        latitude: null,
        longitude: null,
        accuracy_meters: null,
        recorded_at: null,
      },
    };
  }

  if (
    !hasLat ||
    !hasLng ||
    typeof body.latitude !== "number" ||
    typeof body.longitude !== "number" ||
    !Number.isFinite(body.latitude) ||
    !Number.isFinite(body.longitude) ||
    body.latitude < -90 ||
    body.latitude > 90 ||
    body.longitude < -180 ||
    body.longitude > 180
  ) {
    return {
      ok: false,
      error: "latitude (-90..90) and longitude (-180..180) must both be valid numbers",
    };
  }

  let accuracy: number | null = null;
  if (body.accuracy_meters !== undefined && body.accuracy_meters !== null) {
    if (
      typeof body.accuracy_meters !== "number" ||
      !Number.isFinite(body.accuracy_meters) ||
      body.accuracy_meters < 0
    ) {
      return {
        ok: false,
        error: "accuracy_meters must be a non-negative number",
      };
    }
    accuracy = body.accuracy_meters;
  }

  let recordedAtIso: string | null = null;
  if (body.recorded_at !== undefined && body.recorded_at !== null) {
    if (typeof body.recorded_at !== "string") {
      return { ok: false, error: "recorded_at must be an ISO timestamp string" };
    }
    const parsedMs = Date.parse(body.recorded_at);
    if (Number.isNaN(parsedMs) || parsedMs > Date.now() + MAX_FUTURE_CLOCK_SKEW_MS) {
      return { ok: false, error: "recorded_at must be a valid non-future timestamp" };
    }
    recordedAtIso = new Date(parsedMs).toISOString();
  }

  return {
    ok: true,
    location: {
      latitude: body.latitude,
      longitude: body.longitude,
      accuracy_meters: accuracy,
      recorded_at: recordedAtIso,
    },
  };
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: getCorsHeaders(req) });
  }
  if (req.method !== "POST") {
    return jsonResponse(req, 405, { error: "Method not allowed" });
  }

  let body: SafeTimerRequest;
  try {
    const parsed: unknown = await req.json();
    if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
      return jsonResponse(req, 400, { error: "Request body must be a JSON object" });
    }
    body = parsed as SafeTimerRequest;
  } catch {
    return jsonResponse(req, 400, { error: "Invalid JSON request body" });
  }

  try {
    // Best-effort scheduled backup path (invoked only by trusted server scheduler if configured)
    if (body.action === "backup_tick") {
      const cronSecret = Deno.env.get("CRON_SECRET")?.trim() ?? "";
      const providedSecret = req.headers.get("x-cron-secret")?.trim() ?? "";
      if (!cronSecret || !providedSecret || !timingSafeEqualString(providedSecret, cronSecret)) {
        return jsonResponse(req, 401, { error: "Unauthorized backup tick" });
      }

      const adminClient = createServiceRoleClient();
      const { data: tickRes, error: tickErr } = await adminClient.rpc(
        "backup_tick_safe_timers",
      );

      if (tickErr) {
        console.error("backup_tick_safe_timers failed:", tickErr.message);
        return jsonResponse(req, 500, { error: "Safe Timer backup tick failed" });
      }

      return jsonResponse(req, 200, (tickRes ?? {}) as Record<string, unknown>);
    }

    const { user, adminClient } = await requireAuthenticatedUser(req);

    // Reconcile local timer & active incident state after app kill or reboot
    if (body.action === "reconcile") {
      const { data: reconcileRes, error: reconcileErr } = await adminClient.rpc(
        "reconcile_safe_timer_state",
        { p_citizen_id: user.id },
      );

      if (reconcileErr) {
        console.error("reconcile_safe_timer_state failed:", reconcileErr.message);
        return jsonResponse(req, 500, { error: "Failed to reconcile Safe Timer state" });
      }

      return jsonResponse(
        req,
        200,
        (reconcileRes ?? {}) as Record<string, unknown>,
      );
    }

    if (body.action === "start") {
      const duration = body.duration_seconds;
      if (
        typeof duration !== "number" ||
        !Number.isInteger(duration) ||
        duration <= 0 ||
        duration > MAX_PG_INT32
      ) {
        return jsonResponse(req, 400, {
          error: "duration_seconds must be a positive integer",
        });
      }

      const locCheck = validateOptionalLocation(body);
      if (!locCheck.ok) {
        return jsonResponse(req, 400, { error: locCheck.error });
      }

      const { data: timer, error: insertErr } = await adminClient.rpc(
        "start_safe_timer",
        {
          p_citizen_id: user.id,
          p_duration_seconds: duration,
          p_latitude: locCheck.location.latitude,
          p_longitude: locCheck.location.longitude,
          p_accuracy_meters: locCheck.location.accuracy_meters,
          p_recorded_at: locCheck.location.recorded_at,
        },
      );

      if (insertErr) {
        if (insertErr.code === "23505") {
          return jsonResponse(req, 409, {
            error: "An active or expiry-pending Safe Timer already exists",
          });
        }
        console.error("start_safe_timer failed:", insertErr.message);
        return jsonResponse(req, 400, { error: "Unable to start Safe Timer" });
      }

      return jsonResponse(req, 201, {
        server_now: new Date().toISOString(),
        timer,
      });
    }

    if (typeof body.timer_id !== "string" || !UUID_REGEX.test(body.timer_id)) {
      return jsonResponse(req, 400, { error: "Valid timer_id UUID is required" });
    }

    const { data: timer, error: timerErr } = await adminClient
      .from("safe_timers")
      .select("*")
      .eq("id", body.timer_id)
      .eq("citizen_id", user.id)
      .single();

    if (timerErr || !timer) {
      return jsonResponse(req, 404, { error: "Safe Timer not found" });
    }

    if (body.action === "extend") {
      const extraSeconds = body.extra_seconds;
      if (
        typeof extraSeconds !== "number" ||
        !Number.isInteger(extraSeconds) ||
        extraSeconds <= 0 ||
        extraSeconds > MAX_PG_INT32
      ) {
        return jsonResponse(req, 400, {
          error: "extra_seconds must be a positive integer",
        });
      }

      const locCheck = validateOptionalLocation(body);
      if (!locCheck.ok) {
        return jsonResponse(req, 400, { error: locCheck.error });
      }

      const { data: updated, error: updateErr } = await adminClient.rpc(
        "extend_safe_timer",
        {
          p_timer_id: timer.id,
          p_citizen_id: user.id,
          p_extra_seconds: extraSeconds,
          p_latitude: locCheck.location.latitude,
          p_longitude: locCheck.location.longitude,
          p_accuracy_meters: locCheck.location.accuracy_meters,
          p_recorded_at: locCheck.location.recorded_at,
        },
      );

      if (updateErr) {
        const isStateConflict = updateErr.message.includes("cannot be extended");
        if (!isStateConflict) {
          console.error("extend_safe_timer failed:", updateErr.message);
        }
        return jsonResponse(req, isStateConflict ? 409 : 400, {
          error: isStateConflict
            ? "Safe Timer can only be extended while active and before expiration"
            : "Unable to extend Safe Timer",
        });
      }

      return jsonResponse(req, 200, {
        server_now: new Date().toISOString(),
        timer: updated,
      });
    }

    if (body.action === "enter_expiry_pending") {
      if (timer.status === "expiry_pending") {
        // Idempotent response for duplicate/delayed alarms
        return jsonResponse(req, 200, {
          server_now: new Date().toISOString(),
          timer,
        });
      }

      if (timer.status !== "active") {
        return jsonResponse(req, 409, {
          error: `Timer cannot enter expiry_pending from status ${timer.status}`,
          timer,
        });
      }

      const { data: updated, error: updateErr } = await adminClient
        .from("safe_timers")
        .update({ status: "expiry_pending" })
        .eq("id", timer.id)
        .eq("status", "active")
        .select("*")
        .maybeSingle();

      if (updateErr) {
        const isBeforeExpiry = updateErr.message.includes("before expires_at");
        if (!isBeforeExpiry) {
          console.error("enter_expiry_pending failed:", updateErr.message);
        }
        return jsonResponse(req, isBeforeExpiry ? 409 : 400, {
          error: isBeforeExpiry
            ? "Safe Timer has not reached expires_at yet"
            : "Unable to enter expiry_pending state",
          server_now: new Date().toISOString(),
          timer,
        });
      }

      if (!updated) {
        // Handle concurrent transition safely
        const { data: latest } = await adminClient
          .from("safe_timers")
          .select("*")
          .eq("id", timer.id)
          .eq("citizen_id", user.id)
          .maybeSingle();

        if (latest?.status === "expiry_pending") {
          return jsonResponse(req, 200, {
            server_now: new Date().toISOString(),
            timer: latest,
          });
        }

        return jsonResponse(req, 409, {
          error: "Safe Timer state changed concurrently",
          server_now: new Date().toISOString(),
          timer: latest ?? timer,
        });
      }

      return jsonResponse(req, 200, {
        server_now: new Date().toISOString(),
        timer: updated,
      });
    }

    if (body.action === "cancel") {
      if (typeof body.pin !== "string" || !/^[0-9]{4,6}$/.test(body.pin)) {
        return jsonResponse(req, 400, { error: "Valid 4-6 digit PIN is required" });
      }

      const { data: checkData, error: verifyErr } = await adminClient.rpc(
        "verify_safety_pin_checked",
        {
          p_user_id: user.id,
          p_raw_pin: body.pin,
        },
      );

      if (verifyErr) {
        console.error("verify_safety_pin_checked failed:", verifyErr.message);
        return jsonResponse(req, 500, { error: "PIN verification failed" });
      }

      const check = checkData as {
        valid: boolean;
        rate_limited: boolean;
        already_locked?: boolean;
        pin_not_set?: boolean;
        locked_until?: string | null;
        remaining_attempts?: number;
      };

      if (check.pin_not_set && timer.status !== "expiry_pending") {
        return jsonResponse(req, 400, {
          cancelled: false,
          triggered: false,
          error: "Safety PIN is not configured",
        });
      }

      if (check.rate_limited && timer.status !== "expiry_pending") {
        return jsonResponse(req, 429, {
          cancelled: false,
          triggered: false,
          rate_limited: true,
          locked_until: check.locked_until ?? null,
          error: "Too many failed PIN attempts. Try again later.",
        });
      }

      if (check.already_locked && timer.status === "expiry_pending") {
        return jsonResponse(req, 429, {
          cancelled: false,
          triggered: false,
          rate_limited: true,
          locked_until: check.locked_until ?? null,
          error:
            "PIN entry is temporarily locked. Wait for the 30-second deadline or lockout expiry.",
        });
      }

      if (check.valid === true) {
        const { data: cancelled, error: cancelErr } = await adminClient
          .from("safe_timers")
          .update({ status: "cancelled" })
          .eq("id", timer.id)
          .in("status", ["active", "expiry_pending"])
          .select("*")
          .maybeSingle();

        if (cancelErr) {
          const isWindowExpired = cancelErr.message.includes("window has expired");
          if (!isWindowExpired) {
            console.error("safe_timers cancel failed:", cancelErr.message);
          }
          return jsonResponse(req, isWindowExpired ? 409 : 400, {
            cancelled: false,
            error: isWindowExpired
              ? "Safe Timer 30-second PIN cancellation window has expired"
              : "Unable to cancel Safe Timer",
          });
        }
        if (!cancelled) {
          return jsonResponse(req, 409, {
            cancelled: false,
            error: "Timer can no longer be cancelled",
          });
        }

        return jsonResponse(req, 200, {
          cancelled: true,
          triggered: false,
          timer: cancelled,
        });
      }

      // Incorrect PIN during expiry_pending triggers SOS atomically in PostgreSQL
      if (timer.status === "expiry_pending") {
        const { data: atomicRes, error: atomicErr } = await adminClient.rpc(
          "trigger_safe_timer_atomic",
          {
            p_timer_id: timer.id,
            p_citizen_id: user.id,
            p_trigger_reason: "incorrect_pin",
            p_is_backup_tick: false,
          },
        );

        if (atomicErr || !atomicRes) {
          console.error(
            "trigger_safe_timer_atomic (incorrect_pin) failed:",
            atomicErr?.message ?? "empty response",
          );
          return jsonResponse(req, 500, {
            error: "Unable to process Safe Timer trigger",
          });
        }

        const res = atomicRes as AtomicTriggerResult;
        if (res.outcome === "already_cancelled") {
          return jsonResponse(req, 409, {
            cancelled: false,
            triggered: false,
            error: "Timer was already cancelled",
            timer: res.timer ?? null,
          });
        }

        return jsonResponse(req, 200, {
          cancelled: false,
          triggered: res.triggered,
          pin_valid: false,
          duplicate_prevented: res.duplicate_prevented ?? false,
          recovered: res.recovered ?? false,
          active_incident_conflict: res.active_incident_conflict ?? false,
          historical_incident_conflict: res.historical_incident_conflict ?? false,
          conflicting_incident_id: res.conflicting_incident_id ?? null,
          conflicting_incident_status: res.conflicting_incident_status ?? null,
          conflict_recorded_at: res.conflict_recorded_at ?? null,
          timer: res.timer ?? null,
          incident: res.incident ?? null,
        });
      }

      return jsonResponse(req, 403, {
        cancelled: false,
        triggered: false,
        pin_valid: false,
        remaining_attempts: check.remaining_attempts ?? 0,
        error: "Incorrect Safety PIN",
      });
    }

    if (body.action === "trigger") {
      const { data: atomicRes, error: atomicErr } = await adminClient.rpc(
        "trigger_safe_timer_atomic",
        {
          p_timer_id: timer.id,
          p_citizen_id: user.id,
          p_trigger_reason: "pin_window_timeout",
          p_is_backup_tick: false,
        },
      );

      if (atomicErr || !atomicRes) {
        console.error(
          "trigger_safe_timer_atomic (pin_window_timeout) failed:",
          atomicErr?.message ?? "empty response",
        );
        return jsonResponse(req, 500, {
          error: "Unable to trigger Safe Timer",
        });
      }

      const res = atomicRes as AtomicTriggerResult;

      if (res.outcome === "not_expired_yet") {
        return jsonResponse(req, 409, {
          triggered: false,
          error: "Safe Timer has not reached expires_at yet",
          server_now: res.server_now,
          timer: res.timer ?? null,
        });
      }

      if (res.outcome === "entered_expiry_pending") {
        return jsonResponse(req, 200, {
          triggered: false,
          entered_expiry_pending: true,
          server_now: res.server_now,
          timer: res.timer ?? null,
        });
      }

      if (res.outcome === "pin_window_active") {
        return jsonResponse(req, 409, {
          triggered: false,
          error: "Safe Timer 30-second PIN cancellation window has not elapsed yet",
          server_now: res.server_now,
          timer: res.timer ?? null,
        });
      }

      if (res.outcome === "already_cancelled") {
        return jsonResponse(req, 409, {
          triggered: false,
          error: "Safe Timer is already cancelled",
          timer: res.timer ?? null,
        });
      }

      return jsonResponse(req, 200, {
        triggered: true,
        duplicate_prevented: res.duplicate_prevented ?? false,
        recovered: res.recovered ?? false,
        active_incident_conflict: res.active_incident_conflict ?? false,
        historical_incident_conflict: res.historical_incident_conflict ?? false,
        conflicting_incident_id: res.conflicting_incident_id ?? null,
        conflicting_incident_status: res.conflicting_incident_status ?? null,
        conflict_recorded_at: res.conflict_recorded_at ?? null,
        timer: res.timer ?? null,
        incident: res.incident ?? null,
        notified_guardian_count: res.notified_guardian_count ?? 0,
        queued_push_count: res.queued_push_count ?? 0,
      });
    }

    return jsonResponse(req, 400, { error: "Unsupported Safe Timer action" });
  } catch (err) {
    if (err instanceof AuthError) {
      return jsonResponse(req, err.status, { error: err.message });
    }
    console.error(
      "manage-safe-timer unhandled error:",
      err instanceof Error ? err.message : String(err),
    );
    return jsonResponse(req, 500, { error: "Internal server error" });
  }
});
