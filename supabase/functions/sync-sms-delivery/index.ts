import { getCorsHeaders, jsonResponse } from "../_shared/cors.ts";
import { AuthError, requireAuthenticatedUser } from "../_shared/supabaseAdmin.ts";

type SmsSyncStatus = "attempted" | "sent" | "delivered" | "failed";

interface SmsDeliveryReport {
  incident_id: string;
  emergency_contact_id: string;
  status: SmsSyncStatus;
  attempted_at?: string;
  sent_at?: string;
  delivered_at?: string;
  error_message?: string | null;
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
    const body = (await req.json()) as { deliveries?: SmsDeliveryReport[] };

    if (!Array.isArray(body.deliveries) || body.deliveries.length === 0) {
      return jsonResponse(req, 400, { error: "deliveries array is required" });
    }

    const synced: Array<{ idempotency_key: string; status: string }> = [];

    for (const item of body.deliveries) {
      if (
        !item.incident_id ||
        !item.emergency_contact_id ||
        !["attempted", "sent", "delivered", "failed"].includes(item.status)
      ) {
        return jsonResponse(req, 400, { error: "Invalid SMS delivery item" });
      }

      // Verify ownership of both incident and emergency contact
      const { data: incident } = await adminClient
        .from("incidents")
        .select("id")
        .eq("id", item.incident_id)
        .eq("citizen_id", user.id)
        .maybeSingle();

      const { data: contact } = await adminClient
        .from("emergency_contacts")
        .select("id")
        .eq("id", item.emergency_contact_id)
        .eq("user_id", user.id)
        .maybeSingle();

      if (!incident || !contact) {
        return jsonResponse(req, 403, {
          error: "Incident or emergency contact does not belong to authenticated user",
        });
      }

      const { data: row, error: rpcErr } = await adminClient.rpc(
        "upsert_sms_delivery_status",
        {
          p_incident_id: item.incident_id,
          p_emergency_contact_id: item.emergency_contact_id,
          p_status: item.status,
          p_attempted_at: item.attempted_at ?? null,
          p_sent_at: item.sent_at ?? null,
          p_delivered_at: item.delivered_at ?? null,
          p_error_message: item.error_message ?? null,
        },
      );

      if (rpcErr || !row) {
        return jsonResponse(req, 400, {
          error: rpcErr?.message ?? "Failed to sync SMS delivery status",
        });
      }

      synced.push({
        idempotency_key: (row as { idempotency_key: string }).idempotency_key,
        status: (row as { status: string }).status,
      });
    }

    return jsonResponse(req, 200, { synced });
  } catch (err) {
    if (err instanceof AuthError) {
      return jsonResponse(req, err.status, { error: err.message });
    }
    const message = err instanceof Error ? err.message : "Internal server error";
    return jsonResponse(req, 500, { error: message });
  }
});
