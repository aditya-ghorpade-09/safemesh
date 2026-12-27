import { useEffect, useMemo, useRef, useState } from "react";
import L from "leaflet";
import { ExternalLink, MapPinOff } from "lucide-react";
import { buildGoogleMapsUrl, formatCoordinates, formatTimestamp } from "../lib/formatters";
import type { IncidentRecord, LocationUpdateRecord } from "../types/safemesh";

interface IncidentMapProps {
  incident: IncidentRecord;
  locationUpdates: LocationUpdateRecord[];
}

interface MapPoint {
  lat: number;
  lng: number;
  accuracy: number | null;
  label: string;
  recordedAt: string;
  isLatest: boolean;
}

export function IncidentMap({ incident, locationUpdates }: IncidentMapProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const mapRef = useRef<L.Map | null>(null);
  const overlayLayerRef = useRef<L.LayerGroup | null>(null);
  const [tileError, setTileError] = useState(false);

  const points: MapPoint[] = useMemo(() => {
    const nextPoints: MapPoint[] = [];
    if (
      typeof incident.initial_latitude === "number" &&
      typeof incident.initial_longitude === "number"
    ) {
      nextPoints.push({
        lat: incident.initial_latitude,
        lng: incident.initial_longitude,
        accuracy: incident.initial_accuracy_meters,
        label: "Initial SOS",
        recordedAt: incident.initial_location_recorded_at ?? incident.triggered_at,
        isLatest: locationUpdates.length === 0,
      });
    }

    locationUpdates.forEach((loc, index) => {
      nextPoints.push({
        lat: loc.latitude,
        lng: loc.longitude,
        accuracy: loc.accuracy_meters,
        label: loc.is_initial ? "Initial Snapshot" : `Live Update #${index + 1}`,
        recordedAt: loc.recorded_at,
        isLatest: index === locationUpdates.length - 1,
      });
    });

    return nextPoints;
  }, [
    incident.initial_latitude,
    incident.initial_longitude,
    incident.initial_accuracy_meters,
    incident.initial_location_recorded_at,
    incident.triggered_at,
    locationUpdates,
  ]);

  const hasPoints = points.length > 0;
  const latestPoint = hasPoints ? points[points.length - 1] : null;

  // Initialize Leaflet map and tile layer once per incident (or when map container mounts)
  useEffect(() => {
    const container = containerRef.current;
    if (!container || !hasPoints) return;

    setTileError(false);

    if (mapRef.current) {
      mapRef.current.remove();
      mapRef.current = null;
      overlayLayerRef.current = null;
    }

    const initialPoint = points[points.length - 1];
    const map = L.map(container, {
      center: [initialPoint.lat, initialPoint.lng],
      zoom: 16,
      scrollWheelZoom: false,
    });
    mapRef.current = map;

    const tileLayer = L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
      attribution:
        '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
      maxZoom: 19,
    });
    tileLayer.on("tileerror", () => {
      setTileError(true);
    });
    tileLayer.addTo(map);

    overlayLayerRef.current = L.layerGroup().addTo(map);

    return () => {
      map.remove();
      mapRef.current = null;
      overlayLayerRef.current = null;
    };
    // Intentionally initialize only when incident.id or map mount availability changes
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [incident.id, hasPoints]);

  // Update markers, accuracy circles, polylines, and bounds when location updates change
  useEffect(() => {
    const map = mapRef.current;
    const layerGroup = overlayLayerRef.current;
    if (!map || !layerGroup || points.length === 0) return;

    layerGroup.clearLayers();

    if (points.length > 1) {
      L.polyline(
        points.map((p) => [p.lat, p.lng] as [number, number]),
        {
          color: "#3B82F6",
          weight: 3,
          opacity: 0.9,
        },
      ).addTo(layerGroup);
    }

    for (const pt of points) {
      const marker = L.circleMarker([pt.lat, pt.lng], {
        radius: pt.isLatest ? 9 : 5,
        color: "#ffffff",
        weight: 2,
        fillColor: pt.isLatest ? "#EF4444" : "#3B82F6",
        fillOpacity: 0.95,
      }).addTo(layerGroup);

      marker.bindTooltip(`${pt.label} (${formatTimestamp(pt.recordedAt)})`);

      if (pt.isLatest && pt.accuracy && pt.accuracy > 0) {
        L.circle([pt.lat, pt.lng], {
          radius: pt.accuracy,
          color: "#EF4444",
          weight: 1,
          fillColor: "#EF4444",
          fillOpacity: 0.14,
        }).addTo(layerGroup);
      }
    }

    if (points.length > 1) {
      const bounds = L.latLngBounds(points.map((p) => [p.lat, p.lng] as [number, number]));
      map.fitBounds(bounds, { padding: [32, 32], maxZoom: 17 });
    } else {
      map.setView([points[0].lat, points[0].lng], 16);
    }
  }, [points]);

  if (!latestPoint) {
    return (
      <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-8 text-center">
        <MapPinOff className="h-7 w-7 text-slate-500 mx-auto mb-2" aria-hidden="true" />
        <p className="text-sm font-medium text-slate-200">No GPS coordinates captured</p>
        <p className="text-xs text-slate-400 mt-1">
          Incident reported location status:{" "}
          <code className="font-mono text-slate-300">{incident.location_status}</code>.
        </p>
      </div>
    );
  }

  return (
    <div className="space-y-3">
      <div className="relative rounded-lg overflow-hidden border border-slate-700 bg-[#0D1526]">
        <div
          ref={containerRef}
          aria-label="Incident location map"
          className="h-80 sm:h-96 w-full z-0"
        />
        {tileError && (
          <div className="border-t border-amber-500/30 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-200">
            Map tiles could not load in this environment; exact coordinates and Google Maps link remain available below.
          </div>
        )}
      </div>

      <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-slate-800 bg-[#0D1526] px-4 py-2.5 text-xs">
        <div className="flex flex-wrap items-center gap-3">
          <span>
            <span className="font-semibold text-slate-400">Latest Position: </span>
            <span className="font-mono text-slate-100">
              {formatCoordinates(latestPoint.lat, latestPoint.lng)}
            </span>
          </span>
          {latestPoint.accuracy !== null && (
            <span className="text-slate-400">±{Math.round(latestPoint.accuracy)}m accuracy</span>
          )}
        </div>

        <a
          href={buildGoogleMapsUrl(latestPoint.lat, latestPoint.lng)}
          target="_blank"
          rel="noopener noreferrer"
          className="inline-flex items-center gap-1 font-semibold text-blue-400 hover:text-blue-300 hover:underline"
        >
          Open in Google Maps
          <ExternalLink className="h-3.5 w-3.5" aria-hidden="true" />
        </a>
      </div>
    </div>
  );
}
