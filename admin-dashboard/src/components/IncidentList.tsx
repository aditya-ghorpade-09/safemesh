import { useId } from "react";
import { RefreshCw, Search } from "lucide-react";
import {
  formatCoordinates,
  formatRelativeTime,
  formatTimestamp,
  formatTriggerSource,
} from "../lib/formatters";
import type { IncidentRecord, IncidentStatusFilter, SafeProfileRecord } from "../types/safemesh";

interface IncidentListProps {
  incidents: IncidentRecord[];
  profilesById: Record<string, SafeProfileRecord>;
  selectedIncidentId: string | null;
  statusFilter: IncidentStatusFilter;
  searchQuery: string;
  isLoading: boolean;
  onStatusFilterChange: (next: IncidentStatusFilter) => void;
  onSearchQueryChange: (next: string) => void;
  onSelectIncident: (incident: IncidentRecord) => void;
  onRefresh: () => void;
}

const STATUS_OPTIONS: Array<{ value: IncidentStatusFilter; label: string }> = [
  { value: "all", label: "All" },
  { value: "active", label: "Active" },
  { value: "resolved", label: "Resolved" },
  { value: "cancelled", label: "Cancelled" },
];

export function IncidentList({
  incidents,
  profilesById,
  selectedIncidentId,
  statusFilter,
  searchQuery,
  isLoading,
  onStatusFilterChange,
  onSearchQueryChange,
  onSelectIncident,
  onRefresh,
}: IncidentListProps) {
  const captionId = useId();
  const searchInputId = useId();

  const normalizedQuery = searchQuery.trim().toLowerCase();
  const filteredIncidents = incidents.filter((incident) => {
    if (statusFilter !== "all" && incident.status !== statusFilter) {
      return false;
    }
    if (!normalizedQuery) return true;
    const citizen = profilesById[incident.citizen_id];
    const haystack = [
      incident.id,
      incident.citizen_id,
      incident.trigger_source,
      incident.status,
      citizen?.full_name ?? "",
      citizen?.phone_number ?? "",
    ]
      .join(" ")
      .toLowerCase();
    return haystack.includes(normalizedQuery);
  });

  return (
    <section className="rounded-xl border border-slate-800 bg-[#111A2C] overflow-hidden">
      <div className="p-5 border-b border-slate-800 flex flex-col gap-4 lg:flex-row lg:items-center lg:justify-between">
        <div>
          <h2 id={captionId} className="text-base font-semibold text-slate-100">
            SOS Incident Queue
          </h2>
          <p className="text-xs text-slate-400">
            Showing {filteredIncidents.length} of {incidents.length} incidents
          </p>
        </div>

        <div className="flex flex-col sm:flex-row sm:items-center gap-2.5">
          <search className="relative">
            <label htmlFor={searchInputId} className="visually-hidden">
              Search incidents by ID, citizen name, or phone
            </label>
            <Search
              className="h-4 w-4 text-slate-500 absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none"
              aria-hidden="true"
            />
            <input
              id={searchInputId}
              type="search"
              value={searchQuery}
              onChange={(e) => onSearchQueryChange(e.target.value)}
              placeholder="Search ID, citizen, phone..."
              className="w-full sm:w-56 min-h-9 rounded-lg border border-slate-700 bg-[#0D1526] pl-9 pr-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500"
            />
          </search>

          <div
            role="group"
            aria-label="Filter incidents by status"
            className="inline-flex rounded-lg border border-slate-800 bg-[#0D1526] p-1"
          >
            {STATUS_OPTIONS.map((option) => {
              const active = statusFilter === option.value;
              return (
                <button
                  key={option.value}
                  type="button"
                  onClick={() => onStatusFilterChange(option.value)}
                  className={`px-3 py-1.5 text-xs font-semibold rounded-md transition-colors ${
                    active
                      ? option.value === "active"
                        ? "bg-red-600 text-white"
                        : "bg-blue-600 text-white"
                      : "text-slate-400 hover:text-slate-200"
                  }`}
                >
                  {option.label}
                </button>
              );
            })}
          </div>

          <button
            type="button"
            onClick={onRefresh}
            disabled={isLoading}
            className="inline-flex items-center justify-center gap-1.5 min-h-9 rounded-lg border border-slate-700 bg-[#172338] px-3 py-1.5 text-xs font-semibold text-slate-200 hover:bg-slate-800 disabled:opacity-60"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${isLoading ? "animate-spin" : ""}`} aria-hidden="true" />
            Refresh
          </button>
        </div>
      </div>

      {isLoading && incidents.length === 0 ? (
        <div className="p-5 space-y-3" aria-busy="true">
          {Array.from({ length: 5 }).map((_, idx) => (
            <div key={idx} className="h-12 rounded-lg bg-[#172338] animate-pulse" />
          ))}
        </div>
      ) : filteredIncidents.length === 0 ? (
        <div className="p-10 text-center text-xs text-slate-400">
          No incidents match the current filter criteria.
        </div>
      ) : (
        <div tabIndex={0} role="region" aria-labelledby={captionId} className="safemesh-table-wrapper">
          <table className="safemesh-table text-left text-xs">
            <thead className="bg-[#172338] text-slate-400 uppercase tracking-wider border-b border-slate-800">
              <tr>
                <th scope="col" className="px-4 py-3 font-semibold">Status</th>
                <th scope="col" className="px-4 py-3 font-semibold">Incident Ref</th>
                <th scope="col" className="px-4 py-3 font-semibold">Citizen</th>
                <th scope="col" className="px-4 py-3 font-semibold">Trigger &amp; Coordinates</th>
                <th scope="col" className="px-4 py-3 font-semibold">Triggered At</th>
                <th scope="col" className="px-4 py-3 font-semibold text-right">Inspect</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-800/80">
              {filteredIncidents.map((incident) => {
                const citizen = profilesById[incident.citizen_id];
                const selected = incident.id === selectedIncidentId;
                return (
                  <tr
                    key={incident.id}
                    onClick={() => onSelectIncident(incident)}
                    className={`cursor-pointer transition-colors ${
                      selected
                        ? "bg-blue-600/15"
                        : incident.status === "active"
                        ? "bg-red-950/15 hover:bg-red-950/25"
                        : "hover:bg-[#172338]/60"
                    }`}
                  >
                    <td data-label="Status" className="px-4 py-3 whitespace-nowrap">
                      <StatusBadge status={incident.status} />
                    </td>
                    <td data-label="Incident Ref" className="px-4 py-3 font-mono text-slate-300 whitespace-nowrap">
                      {incident.id.slice(0, 8)}...
                    </td>
                    <td data-label="Citizen" className="px-4 py-3">
                      <div className="font-medium text-slate-100">
                        {citizen?.full_name?.trim() || "Unnamed Citizen"}
                      </div>
                      <div className="text-slate-400 font-mono">
                        {citizen?.phone_number || `${incident.citizen_id.slice(0, 8)}...`}
                      </div>
                    </td>
                    <td data-label="Trigger & Coordinates" className="px-4 py-3">
                      <div className="font-medium text-slate-200">
                        {formatTriggerSource(incident.trigger_source)}
                      </div>
                      <div className="text-slate-400 font-mono">
                        {incident.location_status}:{" "}
                        {formatCoordinates(incident.initial_latitude, incident.initial_longitude)}
                      </div>
                    </td>
                    <td data-label="Triggered At" className="px-4 py-3 whitespace-nowrap">
                      <div className="text-slate-200">{formatTimestamp(incident.triggered_at)}</div>
                      <div className="text-slate-400">{formatRelativeTime(incident.triggered_at)}</div>
                    </td>
                    <td data-label="Inspect" className="px-4 py-3 text-right whitespace-nowrap">
                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          onSelectIncident(incident);
                        }}
                        className="rounded-md border border-slate-700 bg-[#0D1526] px-3 py-1.5 text-xs font-semibold text-blue-400 hover:border-blue-500/60"
                      >
                        Open Detail
                      </button>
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

export function StatusBadge({ status }: { status: string }) {
  const styles =
    status === "active"
      ? "bg-red-500/15 text-red-300 border-red-500/40"
      : status === "resolved"
      ? "bg-emerald-500/15 text-emerald-300 border-emerald-500/35"
      : "bg-slate-700/40 text-slate-300 border-slate-600/50";
  const dot =
    status === "active"
      ? "bg-red-400"
      : status === "resolved"
      ? "bg-emerald-400"
      : "bg-slate-400";
  return (
    <span
      className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-xs font-semibold capitalize ${styles}`}
    >
      <span className={`h-1.5 w-1.5 rounded-full ${dot}`} aria-hidden="true" />
      {status}
    </span>
  );
}
