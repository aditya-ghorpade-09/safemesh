import { Activity, AlertTriangle, ArrowRight, ShieldCheck, Users } from "lucide-react";
import {
  formatCoordinates,
  formatRelativeTime,
  formatTimestamp,
  formatTriggerSource,
} from "../lib/formatters";
import type {
  IncidentEventRecord,
  IncidentRecord,
  SafeProfileRecord,
} from "../types/safemesh";
import { StatusBadge } from "./IncidentList";

interface OverviewViewProps {
  incidents: IncidentRecord[];
  profilesById: Record<string, SafeProfileRecord>;
  guardians: SafeProfileRecord[];
  recentEvents: IncidentEventRecord[];
  isLoading: boolean;
  onInspectIncident: (incident: IncidentRecord) => void;
  onOpenIncidents: () => void;
  onOpenActiveIncidents: () => void;
  onOpenActivity: () => void;
}

export function OverviewView({
  incidents,
  profilesById,
  guardians,
  recentEvents,
  isLoading,
  onInspectIncident,
  onOpenIncidents,
  onOpenActiveIncidents,
  onOpenActivity,
}: OverviewViewProps) {
  const activeCount = incidents.filter((i) => i.status === "active").length;
  const resolvedCount = incidents.filter((i) => i.status === "resolved").length;
  const cancelledCount = incidents.filter((i) => i.status === "cancelled").length;
  const totalCount = incidents.length;
  const availableGuardiansCount = guardians.filter(
    (g) => g.guardian_availability === "available",
  ).length;

  const pct = (count: number) => (totalCount > 0 ? Math.round((count / totalCount) * 100) : 0);

  if (isLoading && incidents.length === 0 && guardians.length === 0) {
    return (
      <div className="space-y-6" aria-busy="true" aria-label="Loading operations overview">
        <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-4">
          {Array.from({ length: 4 }).map((_, idx) => (
            <div
              key={idx}
              className="h-28 rounded-xl border border-slate-800 bg-[#111A2C] animate-pulse"
            />
          ))}
        </div>
        <div className="h-64 rounded-xl border border-slate-800 bg-[#111A2C] animate-pulse" />
      </div>
    );
  }

  const recentIncidents = incidents.slice(0, 8);
  const topEvents = recentEvents.slice(0, 8);

  return (
    <div className="space-y-6">
      {activeCount > 0 && (
        <div
          role="status"
          className="rounded-xl border border-red-500/40 bg-red-950/35 px-5 py-3.5 flex flex-wrap items-center justify-between gap-3"
        >
          <div className="flex items-center gap-3">
            <span className="h-2.5 w-2.5 rounded-full bg-red-500 shrink-0" aria-hidden="true" />
            <div>
              <p className="text-sm font-semibold text-red-200">
                {activeCount} Active SOS {activeCount === 1 ? "Emergency" : "Emergencies"} Requiring Monitoring
              </p>
              <p className="text-xs text-red-300/80">
                Verify live citizen coordinates, guardian responses, and emergency contacts.
              </p>
            </div>
          </div>
          <button
            type="button"
            onClick={onOpenActiveIncidents}
            className="inline-flex items-center gap-1.5 rounded-lg bg-red-600 px-3.5 py-2 text-xs font-semibold text-white hover:bg-red-500"
          >
            Open Active Queue
            <ArrowRight className="h-3.5 w-3.5" aria-hidden="true" />
          </button>
        </div>
      )}

      {/* KPI Strip */}
      <section aria-label="Key operational metrics" className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-4">
        <div
          className={`rounded-xl border bg-[#111A2C] p-5 ${
            activeCount > 0 ? "border-red-500/50 border-l-4 border-l-red-500" : "border-slate-800"
          }`}
        >
          <div className="flex items-center justify-between">
            <p className="text-xs font-semibold uppercase tracking-wider text-slate-400">
              Active Emergencies
            </p>
            <AlertTriangle
              className={`h-4 w-4 ${activeCount > 0 ? "text-red-400" : "text-slate-500"}`}
              aria-hidden="true"
            />
          </div>
          <p className={`mt-2 text-3xl font-bold tabular-nums ${activeCount > 0 ? "text-red-400" : "text-slate-100"}`}>
            {activeCount}
          </p>
          <p className="mt-1 text-xs text-slate-400">
            {activeCount > 0 ? "Live incident tracking open" : "All reported alerts closed"}
          </p>
        </div>

        <div className="rounded-xl border border-slate-800 bg-[#111A2C] p-5">
          <div className="flex items-center justify-between">
            <p className="text-xs font-semibold uppercase tracking-wider text-slate-400">
              Total Incidents
            </p>
            <Activity className="h-4 w-4 text-blue-400" aria-hidden="true" />
          </div>
          <p className="mt-2 text-3xl font-bold text-slate-100 tabular-nums">{totalCount}</p>
          <p className="mt-1 text-xs text-slate-400">Latest 200 records from dispatch log</p>
        </div>

        <div className="rounded-xl border border-slate-800 bg-[#111A2C] p-5">
          <div className="flex items-center justify-between">
            <p className="text-xs font-semibold uppercase tracking-wider text-slate-400">
              Available Guardians
            </p>
            <ShieldCheck className="h-4 w-4 text-emerald-400" aria-hidden="true" />
          </div>
          <p className="mt-2 text-3xl font-bold text-emerald-400 tabular-nums">
            {availableGuardiansCount}
          </p>
          <p className="mt-1 text-xs text-slate-400">Ready within 100m matching radius</p>
        </div>

        <div className="rounded-xl border border-slate-800 bg-[#111A2C] p-5">
          <div className="flex items-center justify-between">
            <p className="text-xs font-semibold uppercase tracking-wider text-slate-400">
              Guardian Personnel
            </p>
            <Users className="h-4 w-4 text-slate-400" aria-hidden="true" />
          </div>
          <p className="mt-2 text-3xl font-bold text-slate-100 tabular-nums">{guardians.length}</p>
          <p className="mt-1 text-xs text-slate-400">Guardian Mode enabled accounts</p>
        </div>
      </section>

      {/* Status Distribution + Recent Activity */}
      <div className="grid grid-cols-1 lg:grid-cols-12 gap-6">
        <section className="lg:col-span-5 rounded-xl border border-slate-800 bg-[#111A2C] p-5 space-y-4">
          <div>
            <h2 className="text-sm font-semibold text-slate-100">Incident Status Distribution</h2>
            <p className="text-xs text-slate-400 mt-0.5">
              Breakdown across {totalCount} recorded incidents
            </p>
          </div>

          <div className="h-3 w-full rounded-full bg-slate-800 overflow-hidden flex" aria-hidden="true">
            {activeCount > 0 && (
              <div
                className="bg-red-500 h-full"
                style={{ width: `${(activeCount / Math.max(totalCount, 1)) * 100}%` }}
              />
            )}
            {resolvedCount > 0 && (
              <div
                className="bg-emerald-500 h-full"
                style={{ width: `${(resolvedCount / Math.max(totalCount, 1)) * 100}%` }}
              />
            )}
            {cancelledCount > 0 && (
              <div
                className="bg-slate-500 h-full"
                style={{ width: `${(cancelledCount / Math.max(totalCount, 1)) * 100}%` }}
              />
            )}
          </div>

          <dl className="grid grid-cols-3 gap-3 text-xs pt-1">
            <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-3">
              <dt className="text-slate-400 flex items-center gap-1.5">
                <span className="h-2 w-2 rounded-full bg-red-500" aria-hidden="true" />
                Active
              </dt>
              <dd className="mt-1 text-lg font-bold text-slate-100 tabular-nums">
                {activeCount} <span className="text-xs font-normal text-slate-400">({pct(activeCount)}%)</span>
              </dd>
            </div>
            <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-3">
              <dt className="text-slate-400 flex items-center gap-1.5">
                <span className="h-2 w-2 rounded-full bg-emerald-500" aria-hidden="true" />
                Resolved
              </dt>
              <dd className="mt-1 text-lg font-bold text-slate-100 tabular-nums">
                {resolvedCount} <span className="text-xs font-normal text-slate-400">({pct(resolvedCount)}%)</span>
              </dd>
            </div>
            <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-3">
              <dt className="text-slate-400 flex items-center gap-1.5">
                <span className="h-2 w-2 rounded-full bg-slate-500" aria-hidden="true" />
                Cancelled
              </dt>
              <dd className="mt-1 text-lg font-bold text-slate-100 tabular-nums">
                {cancelledCount} <span className="text-xs font-normal text-slate-400">({pct(cancelledCount)}%)</span>
              </dd>
            </div>
          </dl>
        </section>

        <section className="lg:col-span-7 rounded-xl border border-slate-800 bg-[#111A2C] p-5 flex flex-col">
          <div className="flex items-center justify-between gap-3 mb-4">
            <div>
              <h2 className="text-sm font-semibold text-slate-100">Recent Audit Activity</h2>
              <p className="text-xs text-slate-400">Latest immutable events from incident_events</p>
            </div>
            <button
              type="button"
              onClick={onOpenActivity}
              className="text-xs font-semibold text-blue-400 hover:text-blue-300"
            >
              View Full Log
            </button>
          </div>

          {topEvents.length === 0 ? (
            <p className="text-xs text-slate-400 py-6 text-center">No audit events recorded yet.</p>
          ) : (
            <ul className="divide-y divide-slate-800/80 text-xs">
              {topEvents.map((ev) => (
                <li key={ev.id} className="py-2.5 flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2.5 min-w-0">
                    <span className="rounded bg-[#172338] border border-slate-700 px-2 py-0.5 font-mono text-[11px] text-slate-200">
                      {ev.event_type}
                    </span>
                    <span className="text-slate-400 capitalize">{ev.actor_role}</span>
                    <span className="font-mono text-slate-500 truncate">
                      #{ev.incident_id.slice(0, 8)}
                    </span>
                  </div>
                  <span className="text-slate-400 tabular-nums shrink-0">
                    {formatRelativeTime(ev.created_at) || formatTimestamp(ev.created_at)}
                  </span>
                </li>
              ))}
            </ul>
          )}
        </section>
      </div>

      {/* Recent Incidents Compact Table */}
      <section className="rounded-xl border border-slate-800 bg-[#111A2C] overflow-hidden">
        <div className="px-5 py-4 border-b border-slate-800 flex items-center justify-between gap-3">
          <div>
            <h2 className="text-sm font-semibold text-slate-100">Recent SOS Incidents</h2>
            <p className="text-xs text-slate-400">Select an incident to inspect live location and dispatch controls</p>
          </div>
          <button
            type="button"
            onClick={onOpenIncidents}
            className="text-xs font-semibold text-blue-400 hover:text-blue-300"
          >
            View All Incidents
          </button>
        </div>

        {recentIncidents.length === 0 ? (
          <div className="p-8 text-center text-xs text-slate-400">No SOS incidents recorded yet.</div>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-left text-xs">
              <thead className="bg-[#172338] text-slate-400 uppercase tracking-wider border-b border-slate-800">
                <tr>
                  <th className="px-4 py-3 font-semibold">Status</th>
                  <th className="px-4 py-3 font-semibold">Citizen</th>
                  <th className="px-4 py-3 font-semibold">Source &amp; Location</th>
                  <th className="px-4 py-3 font-semibold">Triggered</th>
                  <th className="px-4 py-3 font-semibold text-right">Action</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-800/80">
                {recentIncidents.map((inc) => {
                  const citizen = profilesById[inc.citizen_id];
                  return (
                    <tr
                      key={inc.id}
                      onClick={() => onInspectIncident(inc)}
                      className="hover:bg-[#172338]/60 cursor-pointer transition-colors"
                    >
                      <td className="px-4 py-3 whitespace-nowrap">
                        <StatusBadge status={inc.status} />
                      </td>
                      <td className="px-4 py-3">
                        <p className="font-medium text-slate-100">
                          {citizen?.full_name?.trim() || "Unnamed Citizen"}
                        </p>
                        <p className="text-slate-400 font-mono">
                          {citizen?.phone_number || `${inc.citizen_id.slice(0, 8)}...`}
                        </p>
                      </td>
                      <td className="px-4 py-3">
                        <p className="text-slate-200">{formatTriggerSource(inc.trigger_source)}</p>
                        <p className="text-slate-400 font-mono">
                          {inc.location_status}: {formatCoordinates(inc.initial_latitude, inc.initial_longitude)}
                        </p>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap text-slate-300">
                        <div>{formatTimestamp(inc.triggered_at)}</div>
                        <div className="text-slate-400">{formatRelativeTime(inc.triggered_at)}</div>
                      </td>
                      <td className="px-4 py-3 text-right whitespace-nowrap">
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            onInspectIncident(inc);
                          }}
                          className="rounded-md border border-slate-700 bg-[#0D1526] px-2.5 py-1 text-xs font-semibold text-blue-400 hover:border-blue-500/50"
                        >
                          Inspect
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
    </div>
  );
}
