import { getSupabaseClient } from "./supabase";
import type {
  AdminEmergencyContactRecord,
  AdminUserRecord,
  DashboardSnapshot,
  GuardianAssignmentRecord,
  IncidentDetailData,
  IncidentEventRecord,
  IncidentRecord,
  LocationUpdateRecord,
  SafeProfileRecord,
} from "../types/safemesh";

export async function verifyActiveAdminSession(): Promise<AdminUserRecord | null> {
  const supabase = getSupabaseClient();
  const { data: userData, error: userErr } = await supabase.auth.getUser();
  if (userErr || !userData.user) {
    return null;
  }

  const { data: adminRow, error: adminErr } = await supabase
    .from("admin_users")
    .select("id, user_id, email, full_name, is_active, granted_at")
    .eq("user_id", userData.user.id)
    .eq("is_active", true)
    .maybeSingle<AdminUserRecord>();

  if (adminErr) {
    throw new Error(adminErr.message || "Failed to verify active admin authorization.");
  }

  return adminRow ?? null;
}

export async function signInAsAdmin(email: string, password: string): Promise<AdminUserRecord> {
  const supabase = getSupabaseClient();
  const { data, error } = await supabase.auth.signInWithPassword({
    email: email.trim(),
    password,
  });

  if (error || !data.user) {
    throw new Error(error?.message ?? "Invalid sign-in credentials.");
  }

  const adminRecord = await verifyActiveAdminSession().catch(async (err) => {
    await supabase.auth.signOut();
    throw err;
  });

  if (!adminRecord) {
    await supabase.auth.signOut();
    throw new Error(
      "Access denied: this account does not have an active record in public.admin_users.",
    );
  }

  return adminRecord;
}

export async function signOutAdmin(): Promise<void> {
  const supabase = getSupabaseClient();
  await supabase.auth.signOut();
}

export async function fetchDashboardSnapshot(): Promise<DashboardSnapshot> {
  const supabase = getSupabaseClient();

  const [incidentsRes, profilesRes, assignmentsRes, eventsRes] = await Promise.all([
    supabase
      .from("incidents")
      .select(
        "id, citizen_id, status, trigger_source, location_status, initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at, emergency_context, resolved_by, resolution_note, triggered_at, resolved_at, created_at, updated_at",
      )
      .order("triggered_at", { ascending: false })
      .limit(200),
    supabase
      .from("safe_profiles")
      .select(
        "id, full_name, phone_number, avatar_url, emergency_notes, is_guardian_mode_enabled, guardian_availability, has_safety_pin, pin_updated_at, created_at, updated_at",
      )
      .order("updated_at", { ascending: false })
      .limit(500),
    supabase
      .from("guardian_assignments")
      .select(
        "id, incident_id, guardian_id, status, distance_meters, notified_at, responded_at, created_at, updated_at",
      )
      .order("created_at", { ascending: false })
      .limit(200),
    supabase
      .from("incident_events")
      .select("id, incident_id, actor_id, actor_role, event_type, metadata, created_at")
      .order("created_at", { ascending: false })
      .limit(80),
  ]);

  if (incidentsRes.error) {
    throw new Error(`Unable to load incidents: ${incidentsRes.error.message}`);
  }
  if (profilesRes.error) {
    throw new Error(`Unable to load profiles: ${profilesRes.error.message}`);
  }
  if (assignmentsRes.error) {
    throw new Error(`Unable to load guardian assignments: ${assignmentsRes.error.message}`);
  }
  if (eventsRes.error) {
    throw new Error(`Unable to load audit events: ${eventsRes.error.message}`);
  }

  const profiles = (profilesRes.data ?? []) as SafeProfileRecord[];
  const profilesById: Record<string, SafeProfileRecord> = {};
  for (const profile of profiles) {
    profilesById[profile.id] = profile;
  }

  const guardians = profiles
    .filter((p) => p.is_guardian_mode_enabled)
    .sort((a, b) => {
      if (a.guardian_availability !== b.guardian_availability) {
        return a.guardian_availability === "available" ? -1 : 1;
      }
      return Date.parse(b.updated_at) - Date.parse(a.updated_at);
    });

  return {
    incidents: (incidentsRes.data ?? []) as IncidentRecord[],
    profilesById,
    guardians,
    assignments: (assignmentsRes.data ?? []) as GuardianAssignmentRecord[],
    recentEvents: (eventsRes.data ?? []) as IncidentEventRecord[],
    refreshedAtIso: new Date().toISOString(),
  };
}

export async function fetchIncidentDetail(incidentId: string): Promise<IncidentDetailData> {
  const supabase = getSupabaseClient();

  const [locationsRes, assignmentsRes, eventsRes] = await Promise.all([
    supabase
      .from("location_updates")
      .select(
        "id, incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, speed_mps, heading_degrees, battery_level, recorded_at, created_at, is_initial",
      )
      .eq("incident_id", incidentId)
      .order("recorded_at", { ascending: true }),
    supabase
      .from("guardian_assignments")
      .select(
        "id, incident_id, guardian_id, status, distance_meters, notified_at, responded_at, created_at, updated_at",
      )
      .eq("incident_id", incidentId)
      .order("notified_at", { ascending: true }),
    supabase
      .from("incident_events")
      .select("id, incident_id, actor_id, actor_role, event_type, metadata, created_at")
      .eq("incident_id", incidentId)
      .order("created_at", { ascending: true }),
  ]);

  if (locationsRes.error) {
    throw new Error(`Unable to load location updates: ${locationsRes.error.message}`);
  }
  if (assignmentsRes.error) {
    throw new Error(`Unable to load guardian assignments: ${assignmentsRes.error.message}`);
  }
  if (eventsRes.error) {
    throw new Error(`Unable to load incident timeline: ${eventsRes.error.message}`);
  }

  return {
    locationUpdates: (locationsRes.data ?? []) as LocationUpdateRecord[],
    assignments: (assignmentsRes.data ?? []) as GuardianAssignmentRecord[],
    events: (eventsRes.data ?? []) as IncidentEventRecord[],
  };
}

export async function fetchLiveOperationsSnapshot(): Promise<{
  activeIncidents: IncidentRecord[];
  locationsByIncident: Record<string, LocationUpdateRecord[]>;
  profilesById: Record<string, SafeProfileRecord>;
}> {
  const supabase = getSupabaseClient();

  const { data: activeData, error: activeErr } = await supabase
    .from("incidents")
    .select(
      "id, citizen_id, status, trigger_source, location_status, initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at, emergency_context, resolved_by, resolution_note, triggered_at, resolved_at, created_at, updated_at",
    )
    .eq("status", "active")
    .order("triggered_at", { ascending: false })
    .limit(100);

  if (activeErr) {
    throw new Error(`Unable to load active incidents: ${activeErr.message}`);
  }

  const activeIncidents = (activeData ?? []) as IncidentRecord[];
  if (activeIncidents.length === 0) {
    return {
      activeIncidents: [],
      locationsByIncident: {},
      profilesById: {},
    };
  }

  const incidentIds = activeIncidents.map((inc) => inc.id);
  const citizenIds = Array.from(new Set(activeIncidents.map((inc) => inc.citizen_id)));

  const [locationsRes, profilesRes] = await Promise.all([
    supabase
      .from("location_updates")
      .select(
        "id, incident_id, citizen_id, location_source, latitude, longitude, accuracy_meters, speed_mps, heading_degrees, battery_level, recorded_at, created_at, is_initial",
      )
      .in("incident_id", incidentIds)
      .order("recorded_at", { ascending: true })
      .limit(1000),
    supabase
      .from("safe_profiles")
      .select(
        "id, full_name, phone_number, avatar_url, emergency_notes, is_guardian_mode_enabled, guardian_availability, has_safety_pin, pin_updated_at, created_at, updated_at",
      )
      .in("id", citizenIds),
  ]);

  if (locationsRes.error) {
    throw new Error(`Unable to load live location updates: ${locationsRes.error.message}`);
  }
  if (profilesRes.error) {
    throw new Error(`Unable to load citizen profiles: ${profilesRes.error.message}`);
  }

  const locationsByIncident: Record<string, LocationUpdateRecord[]> = {};
  for (const row of (locationsRes.data ?? []) as LocationUpdateRecord[]) {
    if (!locationsByIncident[row.incident_id]) {
      locationsByIncident[row.incident_id] = [];
    }
    locationsByIncident[row.incident_id].push(row);
  }

  const profilesById: Record<string, SafeProfileRecord> = {};
  for (const profile of (profilesRes.data ?? []) as SafeProfileRecord[]) {
    profilesById[profile.id] = profile;
  }

  return {
    activeIncidents,
    locationsByIncident,
    profilesById,
  };
}

export async function invokeAdminIncidentAction(payload: {
  action: "resolve" | "cancel" | "get_emergency_contacts" | "add_note";
  incident_id: string;
  resolution_note?: string;
  note?: string;
}): Promise<{
  incident?: IncidentRecord;
  emergency_contacts?: AdminEmergencyContactRecord[];
  added?: boolean;
}> {
  const supabase = getSupabaseClient();
  const { data, error } = await supabase.functions.invoke("admin-incident-actions", {
    body: payload,
  });

  if (error) {
    throw new Error(error.message || "Admin incident action failed.");
  }

  return (data ?? {}) as {
    incident?: IncidentRecord;
    emergency_contacts?: AdminEmergencyContactRecord[];
    added?: boolean;
  };
}
