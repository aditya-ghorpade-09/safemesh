export type IncidentStatus = "active" | "resolved" | "cancelled";
export type IncidentStatusFilter = "all" | IncidentStatus;

export interface AdminUserRecord {
  id: string;
  user_id: string;
  email: string;
  full_name: string;
  is_active: boolean;
  granted_at: string;
}

export interface SafeProfileRecord {
  id: string;
  full_name: string;
  phone_number: string | null;
  avatar_url: string | null;
  emergency_notes: string | null;
  is_guardian_mode_enabled: boolean;
  guardian_availability: "available" | "unavailable";
  has_safety_pin: boolean;
  pin_updated_at: string | null;
  created_at: string;
  updated_at: string;
}

export interface IncidentRecord {
  id: string;
  citizen_id: string;
  status: IncidentStatus;
  trigger_source: "manual_sos" | "safe_timer" | "motion_detection";
  location_status: "live_gps" | "last_known" | "unavailable";
  initial_latitude: number | null;
  initial_longitude: number | null;
  initial_accuracy_meters: number | null;
  initial_location_recorded_at: string | null;
  emergency_context: string | null;
  resolved_by: string | null;
  resolution_note: string | null;
  triggered_at: string;
  resolved_at: string | null;
  created_at: string;
  updated_at: string;
}

export interface LocationUpdateRecord {
  id: string;
  incident_id: string;
  citizen_id: string;
  location_source: "live_gps" | "last_known";
  latitude: number;
  longitude: number;
  accuracy_meters: number | null;
  speed_mps: number | null;
  heading_degrees: number | null;
  battery_level: number | null;
  recorded_at: string;
  created_at: string;
  is_initial: boolean;
}

export interface GuardianAssignmentRecord {
  id: string;
  incident_id: string;
  guardian_id: string;
  status: "notified" | "accepted" | "rejected" | "withdrawn" | "expired";
  distance_meters: number | null;
  notified_at: string;
  responded_at: string | null;
  created_at: string;
  updated_at: string;
}

export interface IncidentEventRecord {
  id: string;
  incident_id: string;
  actor_id: string | null;
  actor_role: "citizen" | "guardian" | "admin" | "system";
  event_type: string;
  metadata: Record<string, unknown>;
  created_at: string;
}

export interface AdminEmergencyContactRecord {
  id: string;
  name: string;
  phone_number: string;
  relationship: string | null;
  priority_order: number;
  notify_via_sms: boolean;
  notify_via_push: boolean;
}

export interface DashboardSnapshot {
  incidents: IncidentRecord[];
  profilesById: Record<string, SafeProfileRecord>;
  guardians: SafeProfileRecord[];
  assignments: GuardianAssignmentRecord[];
  recentEvents: IncidentEventRecord[];
  refreshedAtIso: string;
}

export interface IncidentDetailData {
  locationUpdates: LocationUpdateRecord[];
  assignments: GuardianAssignmentRecord[];
  events: IncidentEventRecord[];
}
