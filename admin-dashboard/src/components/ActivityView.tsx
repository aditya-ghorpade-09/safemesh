import { useId, useState } from "react";
import { RefreshCw } from "lucide-react";
import { formatRelativeTime, formatTimestamp } from "../lib/formatters";
import type { IncidentEventRecord, IncidentRecord } from "../types/safemesh";

interface ActivityViewProps {
  events: IncidentEventRecord[];
  incidentsById: Record<string, IncidentRecord>;
  isLoading: boolean;
  onRefresh: () => void;
  onInspectIncident: (incident: IncidentRecord) => void;
}

type EventCategory = "all" | "admin" | "sos_timer" | "guardian";

export function ActivityView({
  events,
  incidentsById,
  isLoading,
  onRefresh,
  onInspectIncident,
}: ActivityViewProps) {
  const headingId = useId();
  const [category, setCategory] = useState<EventCategory>("all");

  const filtered = events.filter((ev) => {
    if (category === "all") return true;
    if (category === "admin") return ev.actor_role === "admin";
    if (category === "guardian") {
      return ev.actor_role === "guardian" || ev.event_type.startsWith("guardian_");
    }
    return (
      ev.event_type.startsWith("incident_") ||
      ev.event_type.startsWith("safe_timer_") ||
      ev.event_type.startsWith("pin_") ||
      ev.event_type === "location_shared"
    );
  });

  const categories: Array<{ id: EventCategory; label: string }> = [
    { id: "all", label: "All Events" },
    { id: "admin", label: "Admin Actions" },
    { id: "sos_timer", label: "SOS & Timers" },
    { id: "guardian", label: "Guardian Events" },
  ];

  return (
    <section className="rounded-xl border border-slate-800 bg-[#111A2C] overflow-hidden">
      <div className="p-5 border-b border-slate-800 flex flex-col gap-3 lg:flex-row lg:items-center lg:justify-between">
        <div>
          <h2 id={headingId} className="text-base font-semibold text-slate-100">
            Activity &amp; Immutable Audit Log
          </h2>
          <p className="text-xs text-slate-400">
            Showing {filtered.length} of {events.length} recent records from{" "}
            <code className="font-mono text-slate-300">public.incident_events</code>
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2.5">
          <div
            role="group"
            aria-label="Filter audit events"
            className="inline-flex rounded-lg border border-slate-800 bg-[#0D1526] p-1"
          >
            {categories.map((item) => {
              const active = category === item.id;
              return (
                <button
                  key={item.id}
                  type="button"
                  onClick={() => setCategory(item.id)}
                  className={`px-3 py-1.5 rounded-md text-xs font-semibold transition-colors ${
                    active ? "bg-blue-600 text-white" : "text-slate-400 hover:text-slate-200"
                  }`}
                >
                  {item.label}
                </button>
              );
            })}
          </div>

          <button
            type="button"
            onClick={onRefresh}
            disabled={isLoading}
            className="inline-flex items-center gap-1.5 rounded-lg border border-slate-700 bg-[#172338] px-3 py-2 text-xs font-semibold text-slate-200 hover:bg-slate-800 disabled:opacity-60"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${isLoading ? "animate-spin" : ""}`} aria-hidden="true" />
            Refresh
          </button>
        </div>
      </div>

      {filtered.length === 0 ? (
        <div className="p-10 text-center text-xs text-slate-400">
          No audit events match the selected category.
        </div>
      ) : (
        <div tabIndex={0} role="region" aria-labelledby={headingId} className="safemesh-table-wrapper">
          <table className="safemesh-table text-left text-xs">
            <thead className="bg-[#172338] text-slate-400 uppercase tracking-wider border-b border-slate-800">
              <tr>
                <th scope="col" className="px-4 py-3 font-semibold">Event Type</th>
                <th scope="col" className="px-4 py-3 font-semibold">Actor Role</th>
                <th scope="col" className="px-4 py-3 font-semibold">Incident</th>
                <th scope="col" className="px-4 py-3 font-semibold">Metadata</th>
                <th scope="col" className="px-4 py-3 font-semibold">Recorded At</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-800/80">
              {filtered.map((ev) => {
                const incident = incidentsById[ev.incident_id];
                const metaText =
                  ev.metadata && Object.keys(ev.metadata).length > 0
                    ? JSON.stringify(ev.metadata)
                    : "—";
                return (
                  <tr key={ev.id} className="hover:bg-[#172338]/50">
                    <td data-label="Event Type" className="px-4 py-3 whitespace-nowrap">
                      <span className="rounded bg-[#172338] border border-slate-700 px-2 py-0.5 font-mono text-slate-200">
                        {ev.event_type}
                      </span>
                    </td>
                    <td data-label="Actor Role" className="px-4 py-3 capitalize text-slate-300">
                      {ev.actor_role}
                    </td>
                    <td data-label="Incident" className="px-4 py-3 whitespace-nowrap">
                      {incident ? (
                        <button
                          type="button"
                          onClick={() => onInspectIncident(incident)}
                          className="font-mono text-blue-400 hover:underline"
                        >
                          {ev.incident_id.slice(0, 8)}... ({incident.status})
                        </button>
                      ) : (
                        <span className="font-mono text-slate-400">{ev.incident_id.slice(0, 8)}...</span>
                      )}
                    </td>
                    <td data-label="Metadata" className="px-4 py-3 font-mono text-slate-400 max-w-xs truncate">
                      {metaText}
                    </td>
                    <td data-label="Recorded At" className="px-4 py-3 whitespace-nowrap text-slate-300">
                      <div>{formatTimestamp(ev.created_at)}</div>
                      <div className="text-slate-500">{formatRelativeTime(ev.created_at)}</div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
