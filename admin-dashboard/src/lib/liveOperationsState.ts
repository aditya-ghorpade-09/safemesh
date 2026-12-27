import type { IncidentRecord, LocationUpdateRecord } from "../types/safemesh";

export const MAX_TRAIL_POINTS_PER_INCIDENT = 100;

export interface LiveIncidentMapItem {
  incident: IncidentRecord;
  trail: LocationUpdateRecord[];
  latestPosition: {
    latitude: number;
    longitude: number;
    accuracyMeters: number | null;
    recordedAt: string;
    sourceLabel: string;
  } | null;
}

export type LiveConnectionStatus = "LIVE" | "RECONNECTING" | "OFFLINE";

function compareLocationsChronological(a: LocationUpdateRecord, b: LocationUpdateRecord): number {
  const recDiff = Date.parse(a.recorded_at) - Date.parse(b.recorded_at);
  if (Number.isFinite(recDiff) && recDiff !== 0) return recDiff;
  const createdDiff = Date.parse(a.created_at) - Date.parse(b.created_at);
  if (Number.isFinite(createdDiff) && createdDiff !== 0) return createdDiff;
  return a.id.localeCompare(b.id);
}

/**
 * Merges an incoming location update into an incident's chronological trail without
 * duplicates or letting delayed out-of-order packets overwrite a newer position.
 */
export function mergeLocationUpdate(
  existing: LocationUpdateRecord[],
  incoming: LocationUpdateRecord,
  maxPoints: number = MAX_TRAIL_POINTS_PER_INCIDENT,
): LocationUpdateRecord[] {
  if (
    !Number.isFinite(incoming.latitude) ||
    !Number.isFinite(incoming.longitude) ||
    incoming.latitude < -90 ||
    incoming.latitude > 90 ||
    incoming.longitude < -180 ||
    incoming.longitude > 180
  ) {
    return existing;
  }

  if (existing.some((item) => item.id === incoming.id)) {
    return existing;
  }

  const next = [...existing, incoming].sort(compareLocationsChronological);
  if (next.length > maxPoints) {
    return next.slice(next.length - maxPoints);
  }
  return next;
}

/**
 * Applies an incident INSERT or UPDATE strictly keeping only `status === "active"` incidents.
 * Resolved or cancelled incidents are removed immediately.
 */
export function applyIncidentUpsert(
  activeIncidents: IncidentRecord[],
  incoming: IncidentRecord,
): IncidentRecord[] {
  const withoutCurrent = activeIncidents.filter((inc) => inc.id !== incoming.id);
  if (incoming.status !== "active") {
    return withoutCurrent;
  }
  return [incoming, ...withoutCurrent].sort(
    (a, b) => Date.parse(b.triggered_at) - Date.parse(a.triggered_at),
  );
}

/**
 * Removes an incident and its trail when deleted or resolved/cancelled.
 */
export function removeIncidentLocations(
  locationsByIncident: Record<string, LocationUpdateRecord[]>,
  incidentId: string,
): Record<string, LocationUpdateRecord[]> {
  if (!(incidentId in locationsByIncident)) return locationsByIncident;
  const copy = { ...locationsByIncident };
  delete copy[incidentId];
  return copy;
}

/**
 * Builds active-only map items pairing each active SOS incident with its ordered trail and latest position.
 */
export function buildActiveMapItems(
  incidents: IncidentRecord[],
  locationsByIncident: Record<string, LocationUpdateRecord[]>,
): LiveIncidentMapItem[] {
  return incidents
    .filter((inc) => inc.status === "active")
    .map((incident) => {
      const trail = locationsByIncident[incident.id] ?? [];
      const latestStream = trail.length > 0 ? trail[trail.length - 1] : null;
      const latestPosition = latestStream
        ? {
            latitude: latestStream.latitude,
            longitude: latestStream.longitude,
            accuracyMeters: latestStream.accuracy_meters,
            recordedAt: latestStream.recorded_at,
            sourceLabel: latestStream.is_initial ? "initial_snapshot" : latestStream.location_source,
          }
        : typeof incident.initial_latitude === "number" &&
          typeof incident.initial_longitude === "number"
        ? {
            latitude: incident.initial_latitude,
            longitude: incident.initial_longitude,
            accuracyMeters: incident.initial_accuracy_meters,
            recordedAt: incident.initial_location_recorded_at ?? incident.triggered_at,
            sourceLabel: incident.location_status,
          }
        : null;

      return {
        incident,
        trail,
        latestPosition,
      };
    });
}

/**
 * Returns the ISO timestamp of the newest received location update across all active incidents.
 */
export function findLatestLocationTimestamp(items: LiveIncidentMapItem[]): string | null {
  let latestMs = -1;
  let latestIso: string | null = null;
  for (const item of items) {
    const iso = item.latestPosition?.recordedAt;
    if (!iso) continue;
    const ms = Date.parse(iso);
    if (Number.isFinite(ms) && ms > latestMs) {
      latestMs = ms;
      latestIso = iso;
    }
  }
  return latestIso;
}
