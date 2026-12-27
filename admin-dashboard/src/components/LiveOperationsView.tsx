import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import L from "leaflet";
import {
  AlertTriangle,
  ExternalLink,
  MapPinOff,
  Radio,
  RefreshCw,
  ShieldCheck,
  X,
} from "lucide-react";
import { fetchLiveOperationsSnapshot } from "../lib/adminApi";
import {
  buildGoogleMapsUrl,
  formatCoordinates,
  formatTimestamp,
  formatTriggerSource,
} from "../lib/formatters";
import {
  applyIncidentUpsert,
  buildActiveMapItems,
  findLatestLocationTimestamp,
  mergeLocationUpdate,
  removeIncidentLocations,
  type LiveConnectionStatus,
  type LiveIncidentMapItem,
} from "../lib/liveOperationsState";
import { getSupabaseClient } from "../lib/supabase";
import type {
  IncidentRecord,
  LocationUpdateRecord,
  SafeProfileRecord,
} from "../types/safemesh";
import { StatusBadge } from "./IncidentList";

interface LiveOperationsViewProps {
  initialIncidents: IncidentRecord[];
  initialProfilesById: Record<string, SafeProfileRecord>;
  onInspectIncidentDetail: (incident: IncidentRecord) => void;
  onActiveIncidentsSynced: (
    activeIncidents: IncidentRecord[],
    profilesById: Record<string, SafeProfileRecord>,
  ) => void;
}

const POLL_INTERVAL_MS = 5_000;

function formatElapsedAge(iso: string | null | undefined, nowMs: number): string {
  if (!iso) return "Unavailable";
  const ts = Date.parse(iso);
  if (!Number.isFinite(ts)) return "Unavailable";
  const diffSec = Math.max(0, Math.floor((nowMs - ts) / 1000));
  if (diffSec < 60) return `${diffSec}s ago`;
  const mins = Math.floor(diffSec / 60);
  const remSec = diffSec % 60;
  if (mins < 60) return `${mins}m ${remSec}s ago`;
  const hrs = Math.floor(mins / 60);
  const remMin = mins % 60;
  if (hrs < 24) return `${hrs}h ${remMin}m ago`;
  return `${Math.floor(hrs / 24)}d ago`;
}

export function LiveOperationsView({
  initialIncidents,
  initialProfilesById,
  onInspectIncidentDetail,
  onActiveIncidentsSynced,
}: LiveOperationsViewProps) {
  const [activeIncidents, setActiveIncidents] = useState<IncidentRecord[]>(() =>
    initialIncidents.filter((inc) => inc.status === "active"),
  );
  const [locationsByIncident, setLocationsByIncident] = useState<
    Record<string, LocationUpdateRecord[]>
  >({});
  const [profilesById, setProfilesById] =
    useState<Record<string, SafeProfileRecord>>(initialProfilesById);

  const [selectedIncidentId, setSelectedIncidentId] = useState<string | null>(null);
  const [connectionStatus, setConnectionStatus] = useState<LiveConnectionStatus>(
    typeof navigator !== "undefined" && !navigator.onLine ? "OFFLINE" : "RECONNECTING",
  );
  const [realtimeStatusText, setRealtimeStatusText] = useState<string>(
    "5s polling active",
  );
  const [isRefreshing, setIsRefreshing] = useState(false);
  const [syncError, setSyncError] = useState<string | null>(null);
  const [tileError, setTileError] = useState(false);
  const [nowMs, setNowMs] = useState(() => Date.now());

  const mapContainerRef = useRef<HTMLDivElement | null>(null);
  const mapRef = useRef<L.Map | null>(null);
  const overlayLayerRef = useRef<L.LayerGroup | null>(null);
  const hasFittedInitialBoundsRef = useRef(false);
  const activeIncidentsRef = useRef<IncidentRecord[]>(activeIncidents);
  const realtimeEventsCountRef = useRef(0);
  const consecutivePollFailuresRef = useRef(0);

  activeIncidentsRef.current = activeIncidents;

  const mapItems = useMemo(
    () => buildActiveMapItems(activeIncidents, locationsByIncident),
    [activeIncidents, locationsByIncident],
  );

  const latestLocationIso = useMemo(
    () => findLatestLocationTimestamp(mapItems),
    [mapItems],
  );

  const selectedItem: LiveIncidentMapItem | null = useMemo(
    () => mapItems.find((item) => item.incident.id === selectedIncidentId) ?? null,
    [mapItems, selectedIncidentId],
  );

  const pollLiveState = useCallback(
    async (showSpinner: boolean) => {
      if (typeof navigator !== "undefined" && !navigator.onLine) {
        setConnectionStatus("OFFLINE");
        setSyncError("Browser is offline. Retrying automatically when connection returns.");
        return;
      }

      if (showSpinner) setIsRefreshing(true);
      try {
        const snapshot = await fetchLiveOperationsSnapshot();
        consecutivePollFailuresRef.current = 0;

        setActiveIncidents(snapshot.activeIncidents);
        setLocationsByIncident((prev) => {
          const next: Record<string, LocationUpdateRecord[]> = {};
          for (const inc of snapshot.activeIncidents) {
            const fetched = snapshot.locationsByIncident[inc.id] ?? [];
            const existing = prev[inc.id] ?? [];
            let merged = fetched;
            for (const row of existing) {
              merged = mergeLocationUpdate(merged, row);
            }
            next[inc.id] = merged;
          }
          return next;
        });

        setProfilesById((prev) => ({ ...prev, ...snapshot.profilesById }));
        onActiveIncidentsSynced(snapshot.activeIncidents, snapshot.profilesById);

        setSyncError(null);
        setConnectionStatus("LIVE");
        setRealtimeStatusText(
          realtimeEventsCountRef.current > 0
            ? "Realtime + 5s sync"
            : "5s poll fallback",
        );
      } catch (err) {
        consecutivePollFailuresRef.current += 1;
        const msg = err instanceof Error ? err.message : "Unable to refresh live operations.";
        setSyncError(msg);
        setConnectionStatus(consecutivePollFailuresRef.current >= 3 ? "OFFLINE" : "RECONNECTING");
      } finally {
        if (showSpinner) setIsRefreshing(false);
      }
    },
    [onActiveIncidentsSynced],
  );

  // Clear selection if selected incident resolved or cancelled
  useEffect(() => {
    if (
      selectedIncidentId &&
      !activeIncidents.some((inc) => inc.id === selectedIncidentId)
    ) {
      setSelectedIncidentId(null);
    }
  }, [activeIncidents, selectedIncidentId]);

  // 1-second/5-second clock ticker for live elapsed time labels
  useEffect(() => {
    const ticker = window.setInterval(() => {
      setNowMs(Date.now());
    }, 5_000);
    return () => window.clearInterval(ticker);
  }, []);

  // Realtime subscription + 5s polling fallback + browser online/offline listeners
  useEffect(() => {
    let mounted = true;
    const supabase = getSupabaseClient();

    void pollLiveState(true);

    const pollTimer = window.setInterval(() => {
      if (mounted) {
        void pollLiveState(false);
      }
    }, POLL_INTERVAL_MS);

    const handleOnline = () => {
      if (!mounted) return;
      setConnectionStatus("RECONNECTING");
      void pollLiveState(true);
    };
    const handleOffline = () => {
      if (!mounted) return;
      setConnectionStatus("OFFLINE");
      setSyncError("Network offline. Live map updates paused.");
    };

    window.addEventListener("online", handleOnline);
    window.addEventListener("offline", handleOffline);

    const channel = supabase
      .channel("safemesh-live-operations")
      .on(
        "postgres_changes",
        { event: "*", schema: "public", table: "incidents" },
        (payload) => {
          if (!mounted) return;
          realtimeEventsCountRef.current += 1;
          setRealtimeStatusText("Realtime + 5s sync");
          setConnectionStatus("LIVE");

          if (payload.eventType === "DELETE") {
            const oldId = (payload.old as { id?: string } | null)?.id;
            if (oldId) {
              setActiveIncidents((prev) => prev.filter((inc) => inc.id !== oldId));
              setLocationsByIncident((prev) => removeIncidentLocations(prev, oldId));
            }
            return;
          }

          const updated = payload.new as IncidentRecord | null;
          if (!updated?.id) return;

          setActiveIncidents((prev) => applyIncidentUpsert(prev, updated));
          if (updated.status !== "active") {
            setLocationsByIncident((prev) => removeIncidentLocations(prev, updated.id));
          } else {
            // Ensure citizen profile & any initial/existing trail points are hydrated for newly triggered SOS
            void pollLiveState(false);
          }
        },
      )
      .on(
        "postgres_changes",
        { event: "INSERT", schema: "public", table: "location_updates" },
        (payload) => {
          if (!mounted) return;
          const loc = payload.new as LocationUpdateRecord | null;
          if (!loc?.id || !loc.incident_id) return;

          const isActiveTarget = activeIncidentsRef.current.some(
            (inc) => inc.id === loc.incident_id && inc.status === "active",
          );
          if (!isActiveTarget) return;

          realtimeEventsCountRef.current += 1;
          setRealtimeStatusText("Realtime + 5s sync");
          setConnectionStatus("LIVE");
          setLocationsByIncident((prev) => ({
            ...prev,
            [loc.incident_id]: mergeLocationUpdate(prev[loc.incident_id] ?? [], loc),
          }));
        },
      )
      .subscribe((status) => {
        if (!mounted) return;
        if (status === "SUBSCRIBED") {
          if (consecutivePollFailuresRef.current === 0) {
            setConnectionStatus("LIVE");
          }
        } else if (status === "CHANNEL_ERROR" || status === "TIMED_OUT" || status === "CLOSED") {
          setRealtimeStatusText("5s poll fallback");
          if (consecutivePollFailuresRef.current > 0) {
            setConnectionStatus("RECONNECTING");
          }
        }
      });

    return () => {
      mounted = false;
      window.clearInterval(pollTimer);
      window.removeEventListener("online", handleOnline);
      window.removeEventListener("offline", handleOffline);
      void supabase.removeChannel(channel);
    };
  }, [pollLiveState]);

  // Initialize Leaflet map once
  useEffect(() => {
    const container = mapContainerRef.current;
    if (!container || mapRef.current) return;

    const map = L.map(container, {
      center: [20.5937, 78.9629],
      zoom: 5,
      zoomControl: true,
    });
    mapRef.current = map;

    const osmTiles = L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
      attribution:
        '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
      maxZoom: 19,
    });
    osmTiles.on("tileerror", () => {
      setTileError(true);
    });
    osmTiles.addTo(map);

    const layerGroup = L.layerGroup().addTo(map);
    overlayLayerRef.current = layerGroup;

    return () => {
      map.remove();
      mapRef.current = null;
      overlayLayerRef.current = null;
      hasFittedInitialBoundsRef.current = false;
    };
  }, []);

  // Redraw active markers, accuracy circles, and trails whenever active data updates
  useEffect(() => {
    const map = mapRef.current;
    const layerGroup = overlayLayerRef.current;
    if (!map || !layerGroup) return;

    layerGroup.clearLayers();
    const boundsPoints: Array<[number, number]> = [];

    for (const item of mapItems) {
      const { incident, trail, latestPosition } = item;
      const trailPoints: Array<[number, number]> = [];

      if (
        typeof incident.initial_latitude === "number" &&
        typeof incident.initial_longitude === "number"
      ) {
        trailPoints.push([incident.initial_latitude, incident.initial_longitude]);
      }

      for (const loc of trail) {
        trailPoints.push([loc.latitude, loc.longitude]);
      }

      if (trailPoints.length > 1) {
        L.polyline(trailPoints, {
          color: "#3B82F6",
          weight: 3,
          opacity: 0.85,
        }).addTo(layerGroup);

        for (let i = 0; i < trailPoints.length - 1; i += 1) {
          L.circleMarker(trailPoints[i], {
            radius: 3.5,
            color: "#93C5FD",
            weight: 1,
            fillColor: "#3B82F6",
            fillOpacity: 0.75,
          }).addTo(layerGroup);
        }
      }

      if (latestPosition) {
        const coords: [number, number] = [latestPosition.latitude, latestPosition.longitude];
        boundsPoints.push(coords);

        if (latestPosition.accuracyMeters && latestPosition.accuracyMeters > 0) {
          L.circle(coords, {
            radius: latestPosition.accuracyMeters,
            color: "#EF4444",
            weight: 1,
            fillColor: "#EF4444",
            fillOpacity: 0.14,
          }).addTo(layerGroup);
        }

        const isSelected = incident.id === selectedIncidentId;

        L.circleMarker(coords, {
          radius: isSelected ? 18 : 15,
          color: "#EF4444",
          weight: isSelected ? 2 : 1,
          opacity: 0.55,
          fillColor: "#EF4444",
          fillOpacity: 0.18,
        }).addTo(layerGroup);

        const coreMarker = L.circleMarker(coords, {
          radius: isSelected ? 10 : 8,
          color: "#FFFFFF",
          weight: 2.5,
          fillColor: "#EF4444",
          fillOpacity: 1,
        }).addTo(layerGroup);

        const citizenName =
          profilesById[incident.citizen_id]?.full_name?.trim() || "Unnamed Citizen";
        coreMarker.bindTooltip(`${citizenName} · ${formatTriggerSource(incident.trigger_source)}`);
        coreMarker.on("click", () => {
          setSelectedIncidentId(incident.id);
        });
      }
    }

    if (boundsPoints.length > 0 && !hasFittedInitialBoundsRef.current) {
      hasFittedInitialBoundsRef.current = true;
      if (boundsPoints.length === 1) {
        map.setView(boundsPoints[0], 16);
      } else {
        map.fitBounds(L.latLngBounds(boundsPoints), { padding: [48, 48], maxZoom: 16 });
      }
    }
  }, [mapItems, profilesById, selectedIncidentId]);

  function handleFocusIncident(item: LiveIncidentMapItem) {
    setSelectedIncidentId(item.incident.id);
    const map = mapRef.current;
    if (map && item.latestPosition) {
      map.flyTo(
        [item.latestPosition.latitude, item.latestPosition.longitude],
        Math.max(map.getZoom(), 16),
        { duration: 0.45 },
      );
    }
  }

  const connectionBadgeStyle =
    connectionStatus === "LIVE"
      ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
      : connectionStatus === "RECONNECTING"
      ? "border-amber-500/40 bg-amber-500/15 text-amber-300"
      : "border-red-500/40 bg-red-500/15 text-red-300";

  const connectionDotStyle =
    connectionStatus === "LIVE"
      ? "bg-emerald-400"
      : connectionStatus === "RECONNECTING"
      ? "bg-amber-400"
      : "bg-red-400";

  return (
    <div className="space-y-4">
      {/* Live Operations Control Strip */}
      <div className="rounded-xl border border-slate-800 bg-[#111A2C] px-4 py-3 flex flex-wrap items-center justify-between gap-3">
        <div className="flex flex-wrap items-center gap-3">
          <span
            className={`inline-flex items-center gap-2 rounded-full border px-3 py-1 text-xs font-bold tracking-wide ${connectionBadgeStyle}`}
          >
            <span className={`h-2 w-2 rounded-full ${connectionDotStyle}`} aria-hidden="true" />
            {connectionStatus}
          </span>

          <span className="text-xs text-slate-300 flex items-center gap-1.5">
            <Radio className="h-3.5 w-3.5 text-slate-400" aria-hidden="true" />
            {realtimeStatusText}
          </span>

          <span className="text-xs text-slate-400">
            Last location update:{" "}
            <strong className="text-slate-200 font-medium">
              {latestLocationIso
                ? `${formatTimestamp(latestLocationIso)} (${formatElapsedAge(latestLocationIso, nowMs)})`
                : "No active GPS fixes"}
            </strong>
          </span>
        </div>

        <button
          type="button"
          onClick={() => void pollLiveState(true)}
          disabled={isRefreshing}
          className="inline-flex items-center gap-1.5 rounded-lg border border-slate-700 bg-[#172338] px-3 py-1.5 text-xs font-semibold text-slate-200 hover:bg-slate-800 disabled:opacity-60"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${isRefreshing ? "animate-spin" : ""}`} aria-hidden="true" />
          Refresh Now
        </button>
      </div>

      {syncError && (
        <div
          role="alert"
          className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-4 py-2.5 text-xs text-amber-200"
        >
          {syncError}
        </div>
      )}

      {/* Main Split: 75% Map + 25% Active Incidents Panel */}
      <div className="grid grid-cols-1 lg:grid-cols-12 gap-4 items-stretch">
        {/* Large Interactive Map (~75-80% area) */}
        <div className="lg:col-span-9 relative rounded-xl border border-slate-800 bg-[#0D1526] overflow-hidden h-[58vh] lg:h-[calc(100vh-12.5rem)] min-h-[440px]">
          <div
            ref={mapContainerRef}
            aria-label="Live operations emergency map"
            className="h-full w-full z-0 safemesh-dark-map"
          />

          {tileError && (
            <div className="absolute top-3 left-14 right-3 z-[450] rounded-lg border border-amber-500/40 bg-[#111A2C]/95 px-3 py-2 text-xs text-amber-200 shadow-lg">
              Map tiles could not load in this environment. Marker positions, coordinate summaries, and Google Maps links remain functional.
            </div>
          )}

          {/* Empty state when zero active SOS incidents exist */}
          {mapItems.length === 0 && (
            <div className="pointer-events-none absolute inset-0 z-[400] flex items-center justify-center p-4">
              <div className="pointer-events-auto rounded-xl border border-slate-700 bg-[#111A2C]/95 px-6 py-5 text-center shadow-xl max-w-sm">
                <ShieldCheck className="h-8 w-8 text-emerald-400 mx-auto mb-2" aria-hidden="true" />
                <p className="text-base font-semibold text-slate-100">No active emergencies</p>
                <p className="mt-1 text-xs text-slate-400">
                  Only active SOS incidents appear on the Live Operations Map. Monitoring continues automatically.
                </p>
              </div>
            </div>
          )}

          {/* Selected Incident Summary Overlay */}
          {selectedItem && (
            <div className="absolute bottom-3 left-3 right-3 sm:right-auto sm:w-96 z-[450] rounded-xl border border-slate-700 bg-[#111A2C]/95 backdrop-blur p-4 shadow-2xl space-y-3">
              <div className="flex items-start justify-between gap-2">
                <div className="min-w-0">
                  <div className="flex items-center gap-2 flex-wrap">
                    <StatusBadge status={selectedItem.incident.status} />
                    <span className="text-xs font-semibold text-slate-200">
                      {formatTriggerSource(selectedItem.incident.trigger_source)}
                    </span>
                  </div>
                  <p className="mt-1 text-sm font-semibold text-slate-100 truncate">
                    {profilesById[selectedItem.incident.citizen_id]?.full_name?.trim() ||
                      "Unnamed Citizen"}
                  </p>
                  <p className="text-[11px] font-mono text-slate-400 truncate">
                    ID: {selectedItem.incident.id}
                  </p>
                </div>

                <button
                  type="button"
                  onClick={() => setSelectedIncidentId(null)}
                  aria-label="Close incident summary"
                  className="rounded-lg border border-slate-700 p-1 text-slate-400 hover:text-slate-100 hover:bg-slate-800"
                >
                  <X className="h-4 w-4" aria-hidden="true" />
                </button>
              </div>

              <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-3 text-xs space-y-1">
                <p>
                  <span className="text-slate-400">SOS Started: </span>
                  <span className="text-slate-200">
                    {formatTimestamp(selectedItem.incident.triggered_at)} (
                    {formatElapsedAge(selectedItem.incident.triggered_at, nowMs)})
                  </span>
                </p>
                {selectedItem.latestPosition ? (
                  <>
                    <p>
                      <span className="text-slate-400">Latest Position: </span>
                      <span className="font-mono text-slate-100">
                        {formatCoordinates(
                          selectedItem.latestPosition.latitude,
                          selectedItem.latestPosition.longitude,
                        )}
                      </span>
                    </p>
                    <p className="text-slate-400">
                      Updated {formatElapsedAge(selectedItem.latestPosition.recordedAt, nowMs)}
                      {selectedItem.latestPosition.accuracyMeters !== null
                        ? ` · ±${Math.round(selectedItem.latestPosition.accuracyMeters)}m accuracy`
                        : ""}
                    </p>
                  </>
                ) : (
                  <p className="text-amber-300 flex items-center gap-1.5">
                    <MapPinOff className="h-3.5 w-3.5" aria-hidden="true" />
                    Location unavailable ({selectedItem.incident.location_status})
                  </p>
                )}
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2">
                {selectedItem.latestPosition ? (
                  <a
                    href={buildGoogleMapsUrl(
                      selectedItem.latestPosition.latitude,
                      selectedItem.latestPosition.longitude,
                    )}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-flex items-center gap-1 text-xs font-semibold text-blue-400 hover:underline"
                  >
                    Google Maps
                    <ExternalLink className="h-3.5 w-3.5" aria-hidden="true" />
                  </a>
                ) : (
                  <span />
                )}

                <button
                  type="button"
                  onClick={() => onInspectIncidentDetail(selectedItem.incident)}
                  className="rounded-lg bg-blue-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-blue-500"
                >
                  Open Dispatch Controls
                </button>
              </div>
            </div>
          )}
        </div>

        {/* Active Incidents Compact Sidebar */}
        <aside
          aria-label="Active SOS incidents list"
          className="lg:col-span-3 rounded-xl border border-slate-800 bg-[#111A2C] flex flex-col overflow-hidden max-h-[58vh] lg:h-[calc(100vh-12.5rem)]"
        >
          <div className="px-4 py-3.5 border-b border-slate-800 flex items-center justify-between gap-2">
            <div className="flex items-center gap-2">
              <AlertTriangle
                className={`h-4 w-4 ${mapItems.length > 0 ? "text-red-400" : "text-slate-500"}`}
                aria-hidden="true"
              />
              <h2 className="text-sm font-semibold text-slate-100">Active SOS</h2>
            </div>
            <span
              className={`rounded-full px-2.5 py-0.5 text-xs font-bold tabular-nums ${
                mapItems.length > 0
                  ? "bg-red-500/20 text-red-300 border border-red-500/35"
                  : "bg-slate-800 text-slate-400"
              }`}
            >
              {mapItems.length}
            </span>
          </div>

          <div className="flex-1 overflow-y-auto p-3 space-y-2.5">
            {mapItems.length === 0 ? (
              <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-4 text-center text-xs text-slate-400">
                No active emergencies at this time.
              </div>
            ) : (
              mapItems.map((item) => {
                const { incident, latestPosition } = item;
                const citizenName =
                  profilesById[incident.citizen_id]?.full_name?.trim() || "Unnamed Citizen";
                const isSelected = incident.id === selectedIncidentId;

                return (
                  <button
                    key={incident.id}
                    type="button"
                    onClick={() => handleFocusIncident(item)}
                    className={`w-full text-left rounded-lg border p-3 transition-colors space-y-2 ${
                      isSelected
                        ? "border-blue-500/60 bg-blue-600/15"
                        : "border-slate-800 bg-[#0D1526] hover:border-red-500/40"
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-xs font-semibold text-slate-100 truncate">
                        {citizenName}
                      </span>
                      <StatusBadge status={incident.status} />
                    </div>

                    <div className="text-[11px] text-slate-400 space-y-1">
                      <div className="flex justify-between gap-2">
                        <span>Trigger:</span>
                        <span className="text-slate-200 font-medium">
                          {formatTriggerSource(incident.trigger_source)}
                        </span>
                      </div>
                      <div className="flex justify-between gap-2">
                        <span>Activated:</span>
                        <span className="text-slate-200 tabular-nums">
                          {formatElapsedAge(incident.triggered_at, nowMs)}
                        </span>
                      </div>
                      <div className="flex justify-between gap-2">
                        <span>Last fix:</span>
                        <span
                          className={`tabular-nums ${
                            latestPosition ? "text-emerald-300" : "text-amber-300"
                          }`}
                        >
                          {latestPosition
                            ? formatElapsedAge(latestPosition.recordedAt, nowMs)
                            : "No GPS fix"}
                        </span>
                      </div>
                    </div>
                  </button>
                );
              })
            )}
          </div>
        </aside>
      </div>
    </div>
  );
}
