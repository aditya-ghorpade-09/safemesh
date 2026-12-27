import { useId, useState } from "react";
import { Lock, RefreshCw, Search } from "lucide-react";
import { formatRelativeTime, formatTimestamp } from "../lib/formatters";
import type { GuardianAssignmentRecord, SafeProfileRecord } from "../types/safemesh";

interface PersonnelViewProps {
  guardians: SafeProfileRecord[];
  assignments: GuardianAssignmentRecord[];
  isLoading: boolean;
  onRefresh: () => void;
}

type AvailabilityFilter = "all" | "available" | "unavailable";

export function PersonnelView({
  guardians,
  assignments,
  isLoading,
  onRefresh,
}: PersonnelViewProps) {
  const captionId = useId();
  const searchId = useId();
  const [availabilityFilter, setAvailabilityFilter] = useState<AvailabilityFilter>("all");
  const [query, setQuery] = useState("");

  const latestAssignmentByGuardian: Record<string, GuardianAssignmentRecord> = {};
  for (const assignment of assignments) {
    if (!latestAssignmentByGuardian[assignment.guardian_id]) {
      latestAssignmentByGuardian[assignment.guardian_id] = assignment;
    }
  }

  const normalized = query.trim().toLowerCase();
  const filteredGuardians = guardians.filter((guardian) => {
    if (availabilityFilter !== "all" && guardian.guardian_availability !== availabilityFilter) {
      return false;
    }
    if (!normalized) return true;
    const haystack = [
      guardian.id,
      guardian.full_name ?? "",
      guardian.phone_number ?? "",
      guardian.guardian_availability,
    ]
      .join(" ")
      .toLowerCase();
    return haystack.includes(normalized);
  });

  return (
    <section className="rounded-xl border border-slate-800 bg-[#111A2C] overflow-hidden">
      <div className="p-5 border-b border-slate-800 flex flex-col gap-4 lg:flex-row lg:items-center lg:justify-between">
        <div>
          <h2 id={captionId} className="text-base font-semibold text-slate-100">
            Personnel &amp; Community Guardians
          </h2>
          <p className="text-xs text-slate-400">
            Showing {filteredGuardians.length} of {guardians.length} Guardian Mode-enabled profiles from{" "}
            <code className="font-mono text-slate-300">public.safe_profiles</code>
          </p>
        </div>

        <div className="flex flex-col sm:flex-row sm:items-center gap-2.5">
          <search className="relative">
            <label htmlFor={searchId} className="visually-hidden">
              Search guardians by name, phone, or ID
            </label>
            <Search
              className="h-4 w-4 text-slate-500 absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none"
              aria-hidden="true"
            />
            <input
              id={searchId}
              type="search"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder="Search guardian..."
              className="w-full sm:w-52 min-h-9 rounded-lg border border-slate-700 bg-[#0D1526] pl-9 pr-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500"
            />
          </search>

          <div
            role="group"
            aria-label="Filter guardians by availability"
            className="inline-flex rounded-lg border border-slate-800 bg-[#0D1526] p-1"
          >
            {(["all", "available", "unavailable"] as const).map((status) => {
              const active = availabilityFilter === status;
              return (
                <button
                  key={status}
                  type="button"
                  onClick={() => setAvailabilityFilter(status)}
                  className={`px-3 py-1.5 text-xs font-semibold rounded-md capitalize transition-colors ${
                    active
                      ? status === "available"
                        ? "bg-emerald-600 text-white"
                        : "bg-blue-600 text-white"
                      : "text-slate-400 hover:text-slate-200"
                  }`}
                >
                  {status}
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

      <div className="mx-5 mt-4 flex items-start gap-2.5 rounded-lg border border-blue-500/30 bg-blue-950/30 p-3.5 text-xs text-slate-300">
        <Lock className="h-4 w-4 text-blue-400 shrink-0 mt-0.5" aria-hidden="true" />
        <p>
          <strong className="text-slate-100">RLS Privacy Boundary:</strong> Live Guardian coordinates in{" "}
          <code className="font-mono text-blue-300">public.guardian_discovery_locations</code> have{" "}
          <code className="font-mono text-blue-300">REVOKE ALL</code> for authenticated clients (including admins)
          and remain strictly server-side for 100m SOS discovery.
        </p>
      </div>

      {isLoading && guardians.length === 0 ? (
        <div className="p-5 space-y-3" aria-busy="true">
          {Array.from({ length: 4 }).map((_, idx) => (
            <div key={idx} className="h-12 rounded-lg bg-[#172338] animate-pulse" />
          ))}
        </div>
      ) : filteredGuardians.length === 0 ? (
        <div className="p-10 text-center text-xs text-slate-400">
          No Guardian profiles match the current filter.
        </div>
      ) : (
        <div tabIndex={0} role="region" aria-labelledby={captionId} className="safemesh-table-wrapper mt-4">
          <table className="safemesh-table text-left text-xs">
            <thead className="bg-[#172338] text-slate-400 uppercase tracking-wider border-y border-slate-800">
              <tr>
                <th scope="col" className="px-4 py-3 font-semibold">Guardian</th>
                <th scope="col" className="px-4 py-3 font-semibold">Availability</th>
                <th scope="col" className="px-4 py-3 font-semibold">Last Known Location</th>
                <th scope="col" className="px-4 py-3 font-semibold">Recent Assignment</th>
                <th scope="col" className="px-4 py-3 font-semibold">Profile Updated</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-800/80">
              {filteredGuardians.map((guardian) => {
                const isAvailable = guardian.guardian_availability === "available";
                const recentAssignment = latestAssignmentByGuardian[guardian.id];
                return (
                  <tr key={guardian.id} className="hover:bg-[#172338]/50">
                    <td data-label="Guardian" className="px-4 py-3">
                      <div className="font-medium text-slate-100">
                        {guardian.full_name?.trim() || "Unnamed Guardian"}
                      </div>
                      <div className="text-slate-400 font-mono">
                        {guardian.phone_number || `${guardian.id.slice(0, 8)}...`}
                      </div>
                    </td>
                    <td data-label="Availability" className="px-4 py-3 whitespace-nowrap">
                      <span
                        className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-xs font-semibold capitalize ${
                          isAvailable
                            ? "bg-emerald-500/15 text-emerald-300 border-emerald-500/35"
                            : "bg-slate-700/40 text-slate-300 border-slate-600/50"
                        }`}
                      >
                        <span
                          className={`h-1.5 w-1.5 rounded-full ${
                            isAvailable ? "bg-emerald-400" : "bg-slate-400"
                          }`}
                          aria-hidden="true"
                        />
                        {guardian.guardian_availability}
                      </span>
                    </td>
                    <td data-label="Last Known Location" className="px-4 py-3 text-slate-400">
                      Protected by RLS (server-side only)
                    </td>
                    <td data-label="Recent Assignment" className="px-4 py-3">
                      {recentAssignment ? (
                        <div>
                          <span className="font-semibold capitalize text-slate-200">
                            {recentAssignment.status}
                          </span>
                          {recentAssignment.distance_meters !== null && (
                            <span className="text-slate-400">
                              {" "}
                              ({Math.round(recentAssignment.distance_meters)}m)
                            </span>
                          )}
                          <div className="text-slate-400">
                            {formatRelativeTime(recentAssignment.notified_at)}
                          </div>
                        </div>
                      ) : (
                        <span className="text-slate-500">None</span>
                      )}
                    </td>
                    <td data-label="Profile Updated" className="px-4 py-3 whitespace-nowrap">
                      <div className="text-slate-200">{formatTimestamp(guardian.updated_at)}</div>
                      <div className="text-slate-400">{formatRelativeTime(guardian.updated_at)}</div>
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
