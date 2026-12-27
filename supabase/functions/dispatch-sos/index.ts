import { getCorsHeaders, jsonResponse } from "../_shared/cors.ts";
import {
  createOrGetActiveSosIncident,
  SosValidationError,
  type LocationStatus,
  type TriggerSource,
} from "../_shared/sosDispatch.ts";
import { AuthError, requireAuthenticatedUser } from "../_shared/supabaseAdmin.ts";

interface DispatchSosRequest {
  action?: "trigger" | "cancel";
  trigger_source?: TriggerSource;
  location_status?: LocationStatus;
  latitude?: number | null;
  longitude?: number | null;
  accuracy_meters?: number | null;
  recorded_at?: string | null;
  emergency_context?: string | null;
  incident_id?: string;
  pin?: string;
}

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

// Safe Timer incidents must be created exclusively via manage-safe-timer after the 30s PIN window.
const ALLOWED_DISPATCH_TRIGGER_SOURCES: ReadonlySet<string> = new Set([
  "manual_sos",
  "motion_detection",
]);

const ALLOWED_LOCATION_STATUSES: ReadonlySet<string> = new Set([
  "live_gps",
  "last_known",
  "unavailable",
]);

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: getCorsHeaders(req) });
  }
  if (req.method !== "POST") {
    return jsonResponse(req, 405, { error: "Method not allowed" });
  }

  let body: DispatchSosRequest;
  try {
    const parsed: unknown = await req.json();
    if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
      return jsonResponse(req, 400, { error: "Request body must be a JSON object" });
    }
    body = parsed as DispatchSosRequest;
  } catch {
    return jsonResponse(req, 400, { error: "Invalid JSON request body" });
  }

  try {
    const { user, adminClient } = await requireAuthenticatedUser(req);
    const action = body.action ?? "trigger";

    if (action !== "trigger" && action !== "cancel") {
      return jsonResponse(req, 400, {
        error: "Unsupported action; must be trigger or cancel",
      });
    }

    if (action === "cancel") {
      if (
        typeof body.incident_id !== "string" ||
        !UUID_REGEX.test(body.incident_id) ||
        typeof body.pin !== "string" ||
        !/^[0-9]{4,6}$/.test(body.pin)
      ) {
        return jsonResponse(req, 400, {
          error: "Valid incident_id UUID and 4-6 digit pin are required",
        });
      }

      const { data: incident, error: incidentErr } = await adminClient
        .from("incidents")
        .select("id, citizen_id, status")
        .eq("id", body.incident_id)
        .eq("citizen_id", user.id)
        .single();

      if (incidentErr || !incident) {
        return jsonResponse(req, 404, { error: "Incident not found" });
      }
      if (incident.status !== "active") {
        return jsonResponse(req, 409, { error: "Incident is no longer active" });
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
        pin_not_set?: boolean;
        locked_until?: string | null;
        remaining_attempts?: number;
      };

      if (check.pin_not_set) {
        return jsonResponse(req, 400, {
          error: "Safety PIN is not configured",
        });
      }

      if (check.rate_limited) {
        await adminClient.from("incident_events").insert({
          incident_id: incident.id,
          actor_id: user.id,
          actor_role: "citizen",
          event_type: "pin_failed",
          metadata: { context: "sos_cancel", rate_limited: true },
        });
        return jsonResponse(req, 429, {
          error: "Too many failed PIN attempts. Try again later.",
          rate_limited: true,
          locked_until: check.locked_until ?? null,
        });
      }

      if (!check.valid) {
        await adminClient.from("incident_events").insert({
          incident_id: incident.id,
          actor_id: user.id,
          actor_role: "citizen",
          event_type: "pin_failed",
          metadata: {
            context: "sos_cancel",
            remaining_attempts: check.remaining_attempts ?? 0,
          },
        });
        return jsonResponse(req, 403, {
          error: "Incorrect Safety PIN",
          remaining_attempts: check.remaining_attempts ?? 0,
        });
      }

      const { data: updated, error: updateErr } = await adminClient
        .from("incidents")
        .update({
          status: "cancelled",
          resolved_by: user.id,
          resolved_at: new Date().toISOString(),
          resolution_note: "Cancelled by citizen after PIN verification",
        })
        .eq("id", incident.id)
        .eq("status", "active")
        .select("*")
        .maybeSingle();

      if (updateErr) {
        console.error("Failed cancelling incident:", updateErr.message);
        return jsonResponse(req, 500, { error: "Unable to cancel incident" });
      }
      if (!updated) {
        return jsonResponse(req, 409, { error: "Incident is no longer active" });
      }

      const { error: eventErr } = await adminClient.from("incident_events").insert([
        {
          incident_id: incident.id,
          actor_id: user.id,
          actor_role: "citizen",
          event_type: "pin_verified",
          metadata: { context: "sos_cancel" },
        },
        {
          incident_id: incident.id,
          actor_id: user.id,
          actor_role: "citizen",
          event_type: "incident_cancelled",
          metadata: {},
        },
      ]);

      if (eventErr) {
        console.error("Failed logging incident cancellation events:", eventErr.message);
      }

      return jsonResponse(req, 200, { cancelled: true, incident: updated });
    }

    const triggerSource = body.trigger_source ?? "manual_sos";
    if (!ALLOWED_DISPATCH_TRIGGER_SOURCES.has(triggerSource)) {
      return jsonResponse(req, 400, {
        error:
          "Invalid trigger_source for dispatch-sos; must be manual_sos or motion_detection (use manage-safe-timer for safe_timer)",
      });
    }

    const locationStatus = body.location_status ?? "unavailable";
    if (!ALLOWED_LOCATION_STATUSES.has(locationStatus)) {
      return jsonResponse(req, 400, {
        error: "Invalid location_status; must be live_gps, last_known, or unavailable",
      });
    }

    let emergencyContext: string | null = null;
    if (body.emergency_context !== undefined && body.emergency_context !== null) {
      if (typeof body.emergency_context !== "string") {
        return jsonResponse(req, 400, { error: "emergency_context must be a string" });
      }
      emergencyContext = body.emergency_context.trim() || null;
    }

    const result = await createOrGetActiveSosIncident(adminClient, {
      citizenId: user.id,
      actorRole: "citizen",
      triggerSource,
      location: {
        location_status: locationStatus,
        latitude: body.latitude ?? null,
        longitude: body.longitude ?? null,
        accuracy_meters: body.accuracy_meters ?? null,
        recorded_at: body.recorded_at ?? null,
      },
      emergencyContext,
    });

    return jsonResponse(req, result.created ? 201 : 200, {
      created: result.created,
      duplicate_prevented: result.duplicatePrevented,
      incident: result.incident,
      notified_guardian_count: result.notifiedGuardianCount,
      queued_push_count: result.queuedPushCount,
      partial_failure: result.partialFailure,
      warnings: result.warnings,
    });
  } catch (err) {
    if (err instanceof AuthError) {
      return jsonResponse(req, err.status, { error: err.message });
    }
    if (err instanceof SosValidationError) {
      return jsonResponse(req, 400, { error: err.message });
    }
    console.error(
      "dispatch-sos unhandled error:",
      err instanceof Error ? err.message : String(err),
    );
    return jsonResponse(req, 500, { error: "Internal server error" });
  }
});
