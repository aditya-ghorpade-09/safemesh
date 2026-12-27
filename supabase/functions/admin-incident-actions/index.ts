import { getCorsHeaders, jsonResponse } from "../_shared/cors.ts";
import { AuthError, requireActiveAdmin } from "../_shared/supabaseAdmin.ts";

interface AdminIncidentRequest {
  action?: "resolve" | "cancel" | "get_emergency_contacts" | "add_note";
  incident_id?: string;
  resolution_note?: string;
  note?: string;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: getCorsHeaders(req) });
  }
  if (req.method !== "POST") {
    return jsonResponse(req, 405, { error: "Method not allowed" });
  }

  try {
    const { user, adminClient } = await requireActiveAdmin(req);
    const body = (await req.json()) as AdminIncidentRequest;

    if (!body.incident_id) {
      return jsonResponse(req, 400, { error: "incident_id is required" });
    }

    if (body.action === "get_emergency_contacts") {
      const { data: contacts, error: contactsErr } = await adminClient.rpc(
        "admin_get_active_incident_emergency_contacts",
        {
          p_incident_id: body.incident_id,
          p_admin_user_id: user.id,
        },
      );

      if (contactsErr) {
        const status = contactsErr.message.includes("only be accessed")
          ? 403
          : contactsErr.message.includes("not found")
          ? 404
          : 400;
        return jsonResponse(req, status, { error: contactsErr.message });
      }

      return jsonResponse(req, 200, { emergency_contacts: contacts ?? [] });
    }

    if (body.action === "resolve" || body.action === "cancel") {
      const nextStatus = body.action === "resolve" ? "resolved" : "cancelled";
      const { data: updated, error: closeErr } = await adminClient.rpc(
        "admin_close_incident",
        {
          p_incident_id: body.incident_id,
          p_next_status: nextStatus,
          p_resolution_note: body.resolution_note?.trim() || null,
          p_admin_user_id: user.id,
        },
      );

      if (closeErr) {
        const status = closeErr.message.includes("already closed")
          ? 409
          : closeErr.message.includes("not found")
          ? 404
          : 400;
        return jsonResponse(req, status, { error: closeErr.message });
      }

      return jsonResponse(req, 200, { incident: updated });
    }

    if (body.action === "add_note") {
      if (!body.note?.trim()) {
        return jsonResponse(req, 400, { error: "note is required" });
      }

      const { data: incident, error: incidentErr } = await adminClient
        .from("incidents")
        .select("id")
        .eq("id", body.incident_id)
        .single();

      if (incidentErr || !incident) {
        return jsonResponse(req, 404, { error: "Incident not found" });
      }

      await adminClient.from("incident_events").insert({
        incident_id: incident.id,
        actor_id: user.id,
        actor_role: "admin",
        event_type: "admin_note",
        metadata: { note: body.note.trim() },
      });

      return jsonResponse(req, 201, { added: true });
    }

    return jsonResponse(req, 400, { error: "Unsupported admin action" });
  } catch (err) {
    if (err instanceof AuthError) {
      return jsonResponse(req, err.status, { error: err.message });
    }
    const message = err instanceof Error ? err.message : "Internal server error";
    return jsonResponse(req, 500, { error: message });
  }
});
