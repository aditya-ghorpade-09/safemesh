import { getCorsHeaders, jsonResponse } from "../_shared/cors.ts";
import { AuthError, requireAuthenticatedUser } from "../_shared/supabaseAdmin.ts";

interface UpdateGuardianLocationRequest {
  latitude?: number;
  longitude?: number;
  accuracy_meters?: number | null;
  recorded_at?: string;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: getCorsHeaders(req) });
  }
  if (req.method !== "POST") {
    return jsonResponse(req, 405, { error: "Method not allowed" });
  }

  try {
    const { user, adminClient } = await requireAuthenticatedUser(req);
    const body = (await req.json()) as UpdateGuardianLocationRequest;

    if (
      typeof body.latitude !== "number" ||
      typeof body.longitude !== "number" ||
      !Number.isFinite(body.latitude) ||
      !Number.isFinite(body.longitude) ||
      body.latitude < -90 ||
      body.latitude > 90 ||
      body.longitude < -180 ||
      body.longitude > 180
    ) {
      return jsonResponse(req, 400, { error: "Valid latitude and longitude are required" });
    }

    if (
      body.accuracy_meters !== undefined &&
      body.accuracy_meters !== null &&
      (typeof body.accuracy_meters !== "number" ||
        !Number.isFinite(body.accuracy_meters) ||
        body.accuracy_meters < 0)
    ) {
      return jsonResponse(req, 400, { error: "accuracy_meters must be >= 0" });
    }

    // Clamp / reject future-spoofed recorded_at timestamps (> 60s ahead of server time)
    let recordedAtIso = new Date().toISOString();
    if (body.recorded_at) {
      const parsedMs = Date.parse(body.recorded_at);
      if (Number.isNaN(parsedMs) || parsedMs > Date.now() + 60_000) {
        return jsonResponse(req, 400, { error: "Invalid or future recorded_at timestamp" });
      }
      recordedAtIso = new Date(parsedMs).toISOString();
    }

    const { data: profile, error: profileErr } = await adminClient
      .from("profiles")
      .select("is_guardian_mode_enabled, guardian_availability")
      .eq("id", user.id)
      .single();

    if (profileErr || !profile) {
      return jsonResponse(req, 404, { error: "Profile not found" });
    }

    if (!profile.is_guardian_mode_enabled || profile.guardian_availability !== "available") {
      // Ensure no stale discovery record remains when not actively available
      await adminClient
        .from("guardian_discovery_locations")
        .delete()
        .eq("guardian_id", user.id);

      return jsonResponse(req, 403, {
        error: "Discovery location can only be updated when Guardian Mode is enabled and availability is available",
      });
    }

    const { error: upsertErr } = await adminClient
      .from("guardian_discovery_locations")
      .upsert(
        {
          guardian_id: user.id,
          latitude: body.latitude,
          longitude: body.longitude,
          accuracy_meters: body.accuracy_meters ?? null,
          recorded_at: recordedAtIso,
        },
        { onConflict: "guardian_id" },
      );

    if (upsertErr) {
      return jsonResponse(req, 400, { error: upsertErr.message });
    }

    return jsonResponse(req, 200, { updated: true });
  } catch (err) {
    if (err instanceof AuthError) {
      return jsonResponse(req, err.status, { error: err.message });
    }
    const message = err instanceof Error ? err.message : "Internal server error";
    return jsonResponse(req, 500, { error: message });
  }
});
