import type { SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.49.1";

export const FIXED_GUARDIAN_RADIUS_METERS = 100;
export const MAX_GUARDIAN_LOCATION_AGE_SECONDS = 300;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;

export type TriggerSource = "manual_sos" | "safe_timer" | "motion_detection";
export type LocationStatus = "live_gps" | "last_known" | "unavailable";

export interface SosLocationInput {
  location_status: LocationStatus;
  latitude?: number | null;
  longitude?: number | null;
  accuracy_meters?: number | null;
  recorded_at?: string | null;
}

export interface CreateSosInput {
  citizenId: string;
  actorRole: "citizen" | "system";
  triggerSource: TriggerSource;
  location: SosLocationInput;
  emergencyContext?: string | null;
  eventMetadata?: Record<string, unknown>;
}

export interface IncidentRecord {
  id: string;
  citizen_id: string;
  status: string;
  trigger_source: TriggerSource;
  location_status: LocationStatus;
  initial_latitude: number | null;
  initial_longitude: number | null;
  initial_accuracy_meters: number | null;
  initial_location_recorded_at: string | null;
  triggered_at: string;
}

export interface CreateSosResult {
  created: boolean;
  duplicatePrevented: boolean;
  incident: IncidentRecord;
  notifiedGuardianCount: number;
  queuedPushCount: number;
  partialFailure: boolean;
  warnings: string[];
}

export class SosValidationError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "SosValidationError";
  }
}

export function validateLocationInput(input: SosLocationInput): SosLocationInput {
  if (input.location_status === "unavailable") {
    return {
      location_status: "unavailable",
      latitude: null,
      longitude: null,
      accuracy_meters: null,
      recorded_at: null,
    };
  }

  const lat = input.latitude;
  const lng = input.longitude;
  if (
    typeof lat !== "number" ||
    typeof lng !== "number" ||
    !Number.isFinite(lat) ||
    !Number.isFinite(lng) ||
    lat < -90 ||
    lat > 90 ||
    lng < -180 ||
    lng > 180
  ) {
    throw new SosValidationError(
      "Valid latitude (-90..90) and longitude (-180..180) are required when location_status is live_gps or last_known",
    );
  }

  let accuracy: number | null = null;
  if (input.accuracy_meters !== undefined && input.accuracy_meters !== null) {
    if (
      typeof input.accuracy_meters !== "number" ||
      !Number.isFinite(input.accuracy_meters) ||
      input.accuracy_meters < 0
    ) {
      throw new SosValidationError("accuracy_meters must be a non-negative number");
    }
    accuracy = input.accuracy_meters;
  }

  let recordedAtIso = new Date().toISOString();
  if (input.recorded_at !== undefined && input.recorded_at !== null) {
    if (typeof input.recorded_at !== "string") {
      throw new SosValidationError("recorded_at must be an ISO timestamp string");
    }
    const parsedMs = Date.parse(input.recorded_at);
    if (Number.isNaN(parsedMs) || parsedMs > Date.now() + MAX_FUTURE_CLOCK_SKEW_MS) {
      throw new SosValidationError("recorded_at must be a valid non-future timestamp");
    }
    recordedAtIso = new Date(parsedMs).toISOString();
  }

  return {
    location_status: input.location_status,
    latitude: lat,
    longitude: lng,
    accuracy_meters: accuracy,
    recorded_at: recordedAtIso,
  };
}

const INCIDENT_SELECT_FIELDS =
  "id, citizen_id, status, trigger_source, location_status, initial_latitude, initial_longitude, initial_accuracy_meters, initial_location_recorded_at, triggered_at";

/**
 * Idempotently creates an active SOS incident (or retrieves the citizen's existing
 * active incident) and completes any missing secondary dispatch operations
 * (initial event, initial location history, 100m Guardian discovery/assignments,
 * and pending FCM delivery queue rows) without duplicating existing records or
 * resending already-sent notifications.
 */
export async function createOrGetActiveSosIncident(
  adminClient: SupabaseClient,
  input: CreateSosInput,
): Promise<CreateSosResult> {
  const loc = validateLocationInput(input.location);

  let created = false;
  let duplicatePrevented = false;
  let incident: IncidentRecord | null = null;

  const { data: existing, error: existingErr } = await adminClient
    .from("incidents")
    .select(INCIDENT_SELECT_FIELDS)
    .eq("citizen_id", input.citizenId)
    .eq("status", "active")
    .maybeSingle();

  if (existingErr) {
    console.error("Failed checking active incident:", existingErr.message);
    throw new Error("Failed checking active incident");
  }

  if (existing) {
    incident = existing as IncidentRecord;
    duplicatePrevented = true;
  } else {
    const { data: inserted, error: insertErr } = await adminClient
      .from("incidents")
      .insert({
        citizen_id: input.citizenId,
        status: "active",
        trigger_source: input.triggerSource,
        location_status: loc.location_status,
        initial_latitude: loc.latitude,
        initial_longitude: loc.longitude,
        initial_accuracy_meters: loc.accuracy_meters,
        initial_location_recorded_at: loc.recorded_at,
        emergency_context: input.emergencyContext ?? null,
      })
      .select(INCIDENT_SELECT_FIELDS)
      .single();

    if (insertErr) {
      // Handle concurrent race against uq_incidents_one_active_per_citizen
      if (insertErr.code === "23505") {
        const { data: concurrentActive, error: retryErr } = await adminClient
          .from("incidents")
          .select(INCIDENT_SELECT_FIELDS)
          .eq("citizen_id", input.citizenId)
          .eq("status", "active")
          .single();

        if (retryErr || !concurrentActive) {
          console.error("Concurrent SOS lookup failed:", retryErr?.message ?? "not found");
          throw new Error("Concurrent SOS lookup failed");
        }

        incident = concurrentActive as IncidentRecord;
        duplicatePrevented = true;
      } else {
        console.error("Failed creating incident:", insertErr.message);
        throw new Error("Failed creating incident");
      }
    } else {
      incident = inserted as IncidentRecord;
      created = true;
    }
  }

  const warnings: string[] = [];

  // 1 & 2. Database-safe idempotent creation of initial incident_triggered event
  //        and initial location_updates snapshot (safe under concurrent retries).
  const { error: initialRecordsErr } = await adminClient.rpc(
    "ensure_sos_initial_records",
    {
      p_incident_id: incident.id,
      p_actor_id: input.citizenId,
      p_actor_role: input.actorRole,
      p_event_metadata: input.eventMetadata ?? {},
    },
  );

  if (initialRecordsErr) {
    console.error("Failed ensuring initial SOS records:", initialRecordsErr.message);
    warnings.push("initial_sos_records_failed");
  }

  const hasIncidentCoords =
    incident.location_status !== "unavailable" &&
    incident.initial_latitude !== null &&
    incident.initial_longitude !== null;

  // 3. Load existing FCM delivery records to avoid re-queuing or resending
  const existingDeliveryKeys = new Set<string>();
  const { data: existingDeliveries, error: deliveryLookupErr } = await adminClient
    .from("notification_deliveries")
    .select("idempotency_key, status")
    .eq("incident_id", incident.id)
    .eq("channel", "fcm_push");

  if (deliveryLookupErr) {
    console.error("Failed checking existing notification deliveries:", deliveryLookupErr.message);
    warnings.push("notification_delivery_lookup_failed");
  } else if (Array.isArray(existingDeliveries)) {
    for (const row of existingDeliveries as Array<{ idempotency_key: string }>) {
      existingDeliveryKeys.add(row.idempotency_key);
    }
  }

  const queuedKeysInRun = new Set<string>();
  let notifiedGuardianCount = 0;
  let queuedPushCount = 0;

  // 4. Discover eligible Guardians (100m, <=300s) & recover missing assignments/queues
  if (hasIncidentCoords && incident.initial_latitude !== null && incident.initial_longitude !== null) {
    const assignedGuardianSet = new Set<string>();
    const notifiableGuardianSet = new Set<string>();
    let assignmentsLoaded = false;

    const { data: existingAssignments, error: existingAssignErr } = await adminClient
      .from("guardian_assignments")
      .select("guardian_id, status")
      .eq("incident_id", incident.id);

    if (existingAssignErr) {
      console.error("Failed checking existing guardian_assignments:", existingAssignErr.message);
      warnings.push("guardian_assignment_lookup_failed");
    } else {
      assignmentsLoaded = true;
      for (const row of (existingAssignments ?? []) as Array<{ guardian_id: string; status: string }>) {
        assignedGuardianSet.add(row.guardian_id);
        if (row.status === "notified") {
          notifiableGuardianSet.add(row.guardian_id);
        }
      }
    }

    if (assignmentsLoaded) {
      const { data: nearbyGuardians, error: discoveryErr } = await adminClient.rpc(
        "find_nearby_available_guardians",
        {
          p_latitude: incident.initial_latitude,
          p_longitude: incident.initial_longitude,
          p_exclude_citizen_id: incident.citizen_id,
          p_radius_meters: FIXED_GUARDIAN_RADIUS_METERS,
          p_max_age_seconds: MAX_GUARDIAN_LOCATION_AGE_SECONDS,
        },
      );

      if (discoveryErr) {
        console.error("Guardian discovery RPC failed:", discoveryErr.message);
        warnings.push("guardian_discovery_failed");
      } else if (Array.isArray(nearbyGuardians) && nearbyGuardians.length > 0) {
        const missingGuardians = (
          nearbyGuardians as Array<{ guardian_id: string; distance_meters: number }>
        ).filter((g) => !assignedGuardianSet.has(g.guardian_id));

        if (missingGuardians.length > 0) {
          const assignmentRows = missingGuardians.map((g) => ({
            incident_id: incident.id,
            guardian_id: g.guardian_id,
            status: "notified",
            distance_meters: g.distance_meters,
          }));

          const { data: insertedAssignments, error: assignErr } = await adminClient
            .from("guardian_assignments")
            .upsert(assignmentRows, {
              onConflict: "incident_id,guardian_id",
              ignoreDuplicates: true,
            })
            .select("guardian_id");

          if (assignErr) {
            console.error("Guardian assignment upsert failed:", assignErr.message);
            warnings.push("guardian_assignment_failed");
          } else {
            const newlyAssigned = (insertedAssignments ?? []) as Array<{ guardian_id: string }>;
            notifiedGuardianCount = newlyAssigned.length;

            for (const row of newlyAssigned) {
              notifiableGuardianSet.add(row.guardian_id);
            }

            if (notifiedGuardianCount > 0) {
              const { error: notifyEventErr } = await adminClient.from("incident_events").insert({
                incident_id: incident.id,
                actor_id: null,
                actor_role: "system",
                event_type: "guardian_notified",
                metadata: {
                  notified_guardian_count: notifiedGuardianCount,
                  radius_meters: FIXED_GUARDIAN_RADIUS_METERS,
                  recovery: !created,
                },
              });
              if (notifyEventErr) {
                console.error("Failed recording guardian_notified event:", notifyEventErr.message);
                warnings.push("guardian_notified_event_failed");
              }
            }
          }
        }
      }

      // Queue missing FCM delivery rows for assigned 'notified' Guardians
      const notifiableGuardianIds = Array.from(notifiableGuardianSet);
      if (notifiableGuardianIds.length > 0) {
        const { data: guardianDevices, error: gDevicesErr } = await adminClient
          .from("devices")
          .select("id, user_id")
          .in("user_id", notifiableGuardianIds)
          .eq("is_active", true);

        if (gDevicesErr) {
          console.error("Failed loading guardian devices:", gDevicesErr.message);
          warnings.push("guardian_device_lookup_failed");
        } else if (Array.isArray(guardianDevices) && guardianDevices.length > 0) {
          const deliveryRows = (guardianDevices as Array<{ id: string; user_id: string }>)
            .map((device) => ({
              incident_id: incident.id,
              recipient_user_id: device.user_id,
              device_id: device.id,
              channel: "fcm_push" as const,
              idempotency_key: `fcm_push:${incident.id}:${device.id}`,
              status: "pending" as const,
            }))
            .filter((row) => {
              if (existingDeliveryKeys.has(row.idempotency_key) || queuedKeysInRun.has(row.idempotency_key)) {
                return false;
              }
              queuedKeysInRun.add(row.idempotency_key);
              return true;
            });

          if (deliveryRows.length > 0) {
            const { data: queuedGuardianPushes, error: queueErr } = await adminClient
              .from("notification_deliveries")
              .upsert(deliveryRows, {
                onConflict: "idempotency_key",
                ignoreDuplicates: true,
              })
              .select("id");

            if (queueErr) {
              for (const row of deliveryRows) {
                queuedKeysInRun.delete(row.idempotency_key);
              }
              console.error("Failed queuing guardian notification deliveries:", queueErr.message);
              warnings.push("guardian_push_queue_failed");
            } else {
              queuedPushCount += queuedGuardianPushes?.length ?? 0;
            }
          }
        }
      }
    }
  }

  // 5. Queue missing FCM deliveries for emergency contacts with notify_via_push = true
  const { data: pushContacts, error: contactsErr } = await adminClient
    .from("emergency_contacts")
    .select("id, linked_profile_id")
    .eq("user_id", incident.citizen_id)
    .eq("notify_via_push", true)
    .not("linked_profile_id", "is", null)
    .order("priority_order", { ascending: true });

  if (contactsErr) {
    console.error("Failed loading push-enabled emergency contacts:", contactsErr.message);
    warnings.push("emergency_contact_lookup_failed");
  } else if (Array.isArray(pushContacts) && pushContacts.length > 0) {
    const linkedIds = pushContacts
      .map((c: { linked_profile_id: string | null }) => c.linked_profile_id)
      .filter((id): id is string => Boolean(id));

    if (linkedIds.length > 0) {
      const { data: contactDevices, error: cDevicesErr } = await adminClient
        .from("devices")
        .select("id, user_id")
        .in("user_id", linkedIds)
        .eq("is_active", true);

      if (cDevicesErr) {
        console.error("Failed loading emergency contact devices:", cDevicesErr.message);
        warnings.push("emergency_contact_device_lookup_failed");
      } else if (Array.isArray(contactDevices) && contactDevices.length > 0) {
        const contactByProfile = new Map<string, string>();
        for (const c of pushContacts as Array<{ id: string; linked_profile_id: string }>) {
          contactByProfile.set(c.linked_profile_id, c.id);
        }

        const contactPushRows = (contactDevices as Array<{ id: string; user_id: string }>)
          .map((device) => ({
            incident_id: incident.id,
            recipient_user_id: device.user_id,
            emergency_contact_id: contactByProfile.get(device.user_id) ?? null,
            device_id: device.id,
            channel: "fcm_push" as const,
            idempotency_key: `fcm_push:${incident.id}:${device.id}`,
            status: "pending" as const,
          }))
          .filter((row) => {
            if (existingDeliveryKeys.has(row.idempotency_key) || queuedKeysInRun.has(row.idempotency_key)) {
              return false;
            }
            queuedKeysInRun.add(row.idempotency_key);
            return true;
          });

        if (contactPushRows.length > 0) {
          const { data: queuedContactPushes, error: cQueueErr } = await adminClient
            .from("notification_deliveries")
            .upsert(contactPushRows, {
              onConflict: "idempotency_key",
              ignoreDuplicates: true,
            })
            .select("id");

          if (cQueueErr) {
            for (const row of contactPushRows) {
              queuedKeysInRun.delete(row.idempotency_key);
            }
            console.error("Failed queuing contact notification deliveries:", cQueueErr.message);
            warnings.push("emergency_contact_push_queue_failed");
          } else {
            queuedPushCount += queuedContactPushes?.length ?? 0;
          }
        }
      }
    }
  }

  // Note: Actual FCM HTTP v1 transport is NOT implemented in this task;
  // rows remain in `pending` until an FCM transport worker sends them.

  return {
    created,
    duplicatePrevented,
    incident,
    notifiedGuardianCount,
    queuedPushCount,
    partialFailure: warnings.length > 0,
    warnings,
  };
}
