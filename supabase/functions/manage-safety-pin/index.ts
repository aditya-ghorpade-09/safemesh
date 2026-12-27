import { getCorsHeaders, jsonResponse } from "../_shared/cors.ts";
import { AuthError, requireAuthenticatedUser } from "../_shared/supabaseAdmin.ts";

interface PinRequest {
  action?: "set" | "verify";
  pin?: string;
  current_pin?: string;
}

interface PinCheckResult {
  valid: boolean;
  rate_limited: boolean;
  locked_until?: string | null;
  remaining_attempts?: number;
  pin_not_set?: boolean;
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
    const body = (await req.json()) as PinRequest;

    if (!body.pin || !/^[0-9]{4,6}$/.test(body.pin)) {
      return jsonResponse(req, 400, {
        error: "Safety PIN must be 4 to 6 numeric digits",
      });
    }

    if (body.action === "set") {
      // Read boolean flag only — never read safety_pin_hash
      const { data: profile, error: profileErr } = await adminClient
        .from("profiles")
        .select("has_safety_pin")
        .eq("id", user.id)
        .single();

      if (profileErr || !profile) {
        return jsonResponse(req, 404, { error: "Profile not found" });
      }

      if (profile.has_safety_pin) {
        if (!body.current_pin) {
          return jsonResponse(req, 400, {
            error: "current_pin is required to update an existing Safety PIN",
          });
        }

        const { data: checkData, error: verifyErr } = await adminClient.rpc(
          "verify_safety_pin_checked",
          {
            p_user_id: user.id,
            p_raw_pin: body.current_pin,
          },
        );

        if (verifyErr) {
          return jsonResponse(req, 500, { error: "PIN verification failed" });
        }

        const check = checkData as PinCheckResult;
        if (check.rate_limited) {
          return jsonResponse(req, 429, {
            error: "Too many failed PIN attempts. Try again later.",
            rate_limited: true,
            locked_until: check.locked_until ?? null,
          });
        }
        if (!check.valid) {
          return jsonResponse(req, 403, {
            error: "Current Safety PIN is incorrect",
            remaining_attempts: check.remaining_attempts ?? 0,
          });
        }
      }

      const { error: setErr } = await adminClient.rpc("set_safety_pin", {
        p_user_id: user.id,
        p_raw_pin: body.pin,
      });

      if (setErr) {
        return jsonResponse(req, 400, { error: setErr.message });
      }

      return jsonResponse(req, 200, { success: true, has_safety_pin: true });
    }

    if (body.action === "verify") {
      const { data: checkData, error: verifyErr } = await adminClient.rpc(
        "verify_safety_pin_checked",
        {
          p_user_id: user.id,
          p_raw_pin: body.pin,
        },
      );

      if (verifyErr) {
        return jsonResponse(req, 500, { error: "PIN verification failed" });
      }

      const check = checkData as PinCheckResult;
      if (check.rate_limited) {
        return jsonResponse(req, 429, {
          valid: false,
          rate_limited: true,
          locked_until: check.locked_until ?? null,
          error: "Too many failed PIN attempts. Try again later.",
        });
      }

      return jsonResponse(req, 200, {
        valid: check.valid === true,
        rate_limited: false,
        remaining_attempts: check.remaining_attempts ?? 0,
      });
    }

    return jsonResponse(req, 400, { error: "Unsupported action; use set or verify" });
  } catch (err) {
    if (err instanceof AuthError) {
      return jsonResponse(req, err.status, { error: err.message });
    }
    const message = err instanceof Error ? err.message : "Internal server error";
    return jsonResponse(req, 500, { error: message });
  }
});
