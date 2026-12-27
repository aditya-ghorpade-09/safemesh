import { useState, type FormEvent } from "react";
import {
  AlertCircle,
  ArrowLeft,
  CheckCircle2,
  Phone,
  RefreshCw,
  ShieldAlert,
} from "lucide-react";
import {
  formatCoordinates,
  formatTimestamp,
  formatTriggerSource,
} from "../lib/formatters";
import type {
  AdminEmergencyContactRecord,
  IncidentDetailData,
  IncidentRecord,
  SafeProfileRecord,
} from "../types/safemesh";
import { ConfirmActionDialog, type ConfirmDialogRequest } from "./ConfirmActionDialog";
import { StatusBadge } from "./IncidentList";
import { IncidentMap } from "./IncidentMap";

interface IncidentDetailPanelProps {
  incident: IncidentRecord;
  citizen: SafeProfileRecord | undefined;
  profilesById: Record<string, SafeProfileRecord>;
  detail: IncidentDetailData | null;
  isLoading: boolean;
  errorMessage: string | null;
  emergencyContacts: AdminEmergencyContactRecord[] | null;
  contactsError: string | null;
  isActionBusy: boolean;
  actionFeedback: string | null;
  actionError: string | null;
  onRefreshDetail: () => void;
  onLoadEmergencyContacts: () => Promise<void>;
  onAddAdminNote: (note: string) => Promise<void>;
  onCloseIncident: (action: "resolve" | "cancel", note: string) => Promise<void>;
  onBackToList: () => void;
}

type PendingSensitiveAction =
  | { kind: "resolve"; note: string }
  | { kind: "cancel"; note: string }
  | { kind: "contacts" };

export function IncidentDetailPanel({
  incident,
  citizen,
  profilesById,
  detail,
  isLoading,
  errorMessage,
  emergencyContacts,
  contactsError,
  isActionBusy,
  actionFeedback,
  actionError,
  onRefreshDetail,
  onLoadEmergencyContacts,
  onAddAdminNote,
  onCloseIncident,
  onBackToList,
}: IncidentDetailPanelProps) {
  const [noteInput, setNoteInput] = useState("");
  const [resolutionNote, setResolutionNote] = useState("");
  const [pendingAction, setPendingAction] = useState<PendingSensitiveAction | null>(null);

  async function handleNoteSubmit(e: FormEvent) {
    e.preventDefault();
    if (!noteInput.trim() || isActionBusy) return;
    await onAddAdminNote(noteInput.trim());
    setNoteInput("");
  }

  const confirmDialogRequest: ConfirmDialogRequest | null = (() => {
    if (!pendingAction) return null;
    if (pendingAction.kind === "resolve") {
      return {
        title: "Resolve Active SOS Incident?",
        description:
          "This marks the incident as resolved, ends live location sharing acceptance, and writes an immutable admin audit event.",
        confirmLabel: "Confirm Resolve",
        tone: "success",
        detailSummary: `Incident: ${incident.id}${pendingAction.note ? ` | Note: ${pendingAction.note}` : ""}`,
      };
    }
    if (pendingAction.kind === "cancel") {
      return {
        title: "Cancel Active SOS Incident?",
        description:
          "This closes the emergency alert as cancelled and writes an immutable admin cancellation record.",
        confirmLabel: "Confirm Cancel SOS",
        tone: "danger",
        detailSummary: `Incident: ${incident.id}${pendingAction.note ? ` | Note: ${pendingAction.note}` : ""}`,
      };
    }
    return {
      title: "Access Citizen Emergency Contacts?",
      description:
        "Accessing emergency contacts is restricted to active SOS incidents and writes an audited access entry to incident_events.",
      confirmLabel: "Load Contacts",
      tone: "primary",
      detailSummary: `Incident: ${incident.id}`,
    };
  })();

  async function handleConfirmAction() {
    if (!pendingAction) return;
    const action = pendingAction;
    setPendingAction(null);
    if (action.kind === "contacts") {
      await onLoadEmergencyContacts();
    } else {
      await onCloseIncident(action.kind, action.note);
    }
  }

  return (
    <div className="space-y-5">
      {/* Top detail command bar */}
      <div className="rounded-xl border border-slate-800 bg-[#111A2C] px-5 py-4 flex flex-wrap items-center justify-between gap-4">
        <div className="flex items-center gap-3.5 min-w-0">
          <button
            type="button"
            onClick={onBackToList}
            className="inline-flex items-center gap-1.5 rounded-lg border border-slate-700 bg-[#172338] px-3 py-1.5 text-xs font-semibold text-slate-200 hover:bg-slate-800 shrink-0"
          >
            <ArrowLeft className="h-3.5 w-3.5" aria-hidden="true" />
            All Incidents
          </button>
          <div className="min-w-0">
            <div className="flex items-center gap-2.5 flex-wrap">
              <h2 className="text-base font-semibold text-slate-100">
                Incident Dispatch Detail
              </h2>
              <StatusBadge status={incident.status} />
            </div>
            <p className="text-xs font-mono text-slate-400 truncate">{incident.id}</p>
          </div>
        </div>

        <button
          type="button"
          onClick={onRefreshDetail}
          disabled={isLoading}
          className="inline-flex items-center gap-1.5 rounded-lg border border-slate-700 bg-[#172338] px-3 py-1.5 text-xs font-semibold text-slate-200 hover:bg-slate-800 disabled:opacity-60"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${isLoading ? "animate-spin" : ""}`} aria-hidden="true" />
          Refresh Detail
        </button>
      </div>

      {errorMessage && (
        <div role="alert" className="rounded-xl border border-red-500/35 bg-red-500/10 p-3.5 text-xs text-red-200">
          {errorMessage}
        </div>
      )}

      {/* Main 12-column detail workspace */}
      <div className="grid grid-cols-1 xl:grid-cols-12 gap-6 items-start">
        {/* Left 7 cols: Map + Coordinate History */}
        <div className="xl:col-span-7 space-y-6">
          <section className="rounded-xl border border-slate-800 bg-[#111A2C] p-5 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <h3 className="text-sm font-semibold text-slate-100">
                  Live Map &amp; Incident Location Trail
                </h3>
                <p className="text-xs text-slate-400">
                  Initial SOS capture plus streamed citizen updates ({detail?.locationUpdates.length ?? 0} points)
                </p>
              </div>
              <span className="rounded-md border border-slate-700 bg-[#0D1526] px-2.5 py-1 text-xs font-mono text-slate-300">
                {incident.location_status}
              </span>
            </div>

            {isLoading && !detail ? (
              <div className="h-80 sm:h-96 rounded-lg bg-[#172338] animate-pulse" />
            ) : (
              <IncidentMap incident={incident} locationUpdates={detail?.locationUpdates ?? []} />
            )}
          </section>

          <section className="rounded-xl border border-slate-800 bg-[#111A2C] overflow-hidden">
            <div className="px-5 py-3.5 border-b border-slate-800">
              <h3 className="text-sm font-semibold text-slate-100">
                Location History ({detail?.locationUpdates.length ?? 0})
              </h3>
            </div>
            {!detail || detail.locationUpdates.length === 0 ? (
              <p className="p-5 text-xs text-slate-400">
                No streaming location updates recorded for this incident.
              </p>
            ) : (
              <div className="max-h-64 overflow-auto">
                <table className="w-full text-left text-xs">
                  <thead className="bg-[#172338] text-slate-400 uppercase tracking-wider sticky top-0 border-b border-slate-800">
                    <tr>
                      <th className="px-4 py-2.5 font-semibold">Recorded At</th>
                      <th className="px-4 py-2.5 font-semibold">Source</th>
                      <th className="px-4 py-2.5 font-semibold">Coordinates</th>
                      <th className="px-4 py-2.5 font-semibold">Accuracy</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-800/80">
                    {[...detail.locationUpdates].reverse().map((loc) => (
                      <tr key={loc.id} className="hover:bg-[#172338]/40">
                        <td className="px-4 py-2.5 whitespace-nowrap text-slate-200">
                          {formatTimestamp(loc.recorded_at)}
                        </td>
                        <td className="px-4 py-2.5 font-mono text-slate-300">
                          {loc.location_source}
                          {loc.is_initial ? " (initial)" : ""}
                        </td>
                        <td className="px-4 py-2.5 font-mono text-slate-200">
                          {formatCoordinates(loc.latitude, loc.longitude)}
                        </td>
                        <td className="px-4 py-2.5 text-slate-400">
                          {loc.accuracy_meters !== null ? `±${Math.round(loc.accuracy_meters)}m` : "—"}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </section>
        </div>

        {/* Right 5 cols: Citizen, Dispatch Controls, Guardian Assignments, Timeline */}
        <div className="xl:col-span-5 space-y-6">
          <section className="rounded-xl border border-slate-800 bg-[#111A2C] p-5 space-y-4">
            <h3 className="text-sm font-semibold text-slate-100">Citizen &amp; Incident Summary</h3>
            <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-4 space-y-2.5 text-xs">
              <div>
                <p className="text-slate-400 uppercase tracking-wider text-[11px] font-semibold">
                  Citizen
                </p>
                <p className="text-sm font-semibold text-slate-100 mt-0.5">
                  {citizen?.full_name?.trim() || "Unnamed Citizen"}
                </p>
                <p className="font-mono text-slate-400">
                  {citizen?.phone_number || "No phone registered"}
                </p>
              </div>
              {citizen?.emergency_notes && (
                <div className="pt-2 border-t border-slate-800">
                  <p className="text-slate-400 uppercase tracking-wider text-[11px] font-semibold">
                    Medical / Emergency Notes
                  </p>
                  <p className="text-slate-200 mt-0.5">{citizen.emergency_notes}</p>
                </div>
              )}
              <div className="pt-2 border-t border-slate-800 grid grid-cols-1 gap-1.5">
                <p>
                  <span className="text-slate-400">Trigger Source: </span>
                  <span className="text-slate-100 font-medium">
                    {formatTriggerSource(incident.trigger_source)}
                  </span>
                </p>
                <p>
                  <span className="text-slate-400">Triggered At: </span>
                  <span className="text-slate-100">{formatTimestamp(incident.triggered_at)}</span>
                </p>
                {incident.resolved_at && (
                  <p>
                    <span className="text-slate-400">Closed At: </span>
                    <span className="text-slate-100">{formatTimestamp(incident.resolved_at)}</span>
                  </p>
                )}
                {incident.resolution_note && (
                  <p>
                    <span className="text-slate-400">Resolution Note: </span>
                    <span className="text-slate-100">{incident.resolution_note}</span>
                  </p>
                )}
              </div>
            </div>
          </section>

          <section className="rounded-xl border border-slate-800 bg-[#111A2C] p-5 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <h3 className="text-sm font-semibold text-slate-100">Admin Dispatch Controls</h3>
                <p className="text-xs text-slate-400">
                  Audited via <code className="font-mono text-slate-300">admin-incident-actions</code>
                </p>
              </div>
              {incident.status === "active" && (
                <button
                  type="button"
                  onClick={() => setPendingAction({ kind: "contacts" })}
                  disabled={isActionBusy}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-slate-700 bg-[#172338] px-3 py-1.5 text-xs font-semibold text-blue-400 hover:border-blue-500/60 disabled:opacity-50"
                >
                  <Phone className="h-3.5 w-3.5" aria-hidden="true" />
                  Emergency Contacts
                </button>
              )}
            </div>

            {actionFeedback && (
              <div className="flex items-center gap-2 rounded-lg border border-emerald-500/35 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-200">
                <CheckCircle2 className="h-4 w-4 shrink-0 text-emerald-400" aria-hidden="true" />
                <span>{actionFeedback}</span>
              </div>
            )}

            {(actionError || contactsError) && (
              <div
                role="alert"
                className="flex items-center gap-2 rounded-lg border border-red-500/35 bg-red-500/10 px-3 py-2 text-xs text-red-200"
              >
                <AlertCircle className="h-4 w-4 shrink-0 text-red-400" aria-hidden="true" />
                <span>{actionError || contactsError}</span>
              </div>
            )}

            {emergencyContacts && (
              <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-3.5 space-y-2">
                <p className="text-xs font-semibold text-slate-200">
                  Citizen Emergency Contacts ({emergencyContacts.length})
                </p>
                {emergencyContacts.length === 0 ? (
                  <p className="text-xs text-slate-400">No emergency contacts registered.</p>
                ) : (
                  emergencyContacts.map((contact) => (
                    <div key={contact.id} className="text-xs flex justify-between gap-2 text-slate-300">
                      <span>
                        #{contact.priority_order} <strong className="text-slate-100">{contact.name}</strong>
                        {contact.relationship ? ` (${contact.relationship})` : ""}
                      </span>
                      <span className="font-mono text-slate-200">{contact.phone_number}</span>
                    </div>
                  ))
                )}
              </div>
            )}

            <form onSubmit={handleNoteSubmit} className="flex flex-col sm:flex-row gap-2">
              <input
                type="text"
                value={noteInput}
                onChange={(e) => setNoteInput(e.target.value)}
                placeholder="Add immutable audit note..."
                className="flex-1 min-h-10 rounded-lg border border-slate-700 bg-[#0D1526] px-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500"
              />
              <button
                type="submit"
                disabled={isActionBusy || !noteInput.trim()}
                className="min-h-10 rounded-lg border border-slate-700 bg-[#172338] px-4 py-1.5 text-xs font-semibold text-slate-100 hover:bg-slate-800 disabled:opacity-50"
              >
                Add Note
              </button>
            </form>

            {incident.status === "active" && (
              <div className="pt-3 border-t border-slate-800 space-y-2.5">
                <input
                  type="text"
                  value={resolutionNote}
                  onChange={(e) => setResolutionNote(e.target.value)}
                  placeholder="Optional resolution or cancellation note..."
                  className="w-full min-h-10 rounded-lg border border-slate-700 bg-[#0D1526] px-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500"
                />
                <div className="flex flex-wrap gap-2.5">
                  <button
                    type="button"
                    disabled={isActionBusy}
                    onClick={() => setPendingAction({ kind: "resolve", note: resolutionNote })}
                    className="inline-flex items-center gap-1.5 rounded-lg bg-emerald-600 px-4 py-2 text-xs font-semibold text-white hover:bg-emerald-500 disabled:opacity-50"
                  >
                    <ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
                    Resolve Incident
                  </button>
                  <button
                    type="button"
                    disabled={isActionBusy}
                    onClick={() => setPendingAction({ kind: "cancel", note: resolutionNote })}
                    className="inline-flex items-center gap-1.5 rounded-lg bg-red-600 px-4 py-2 text-xs font-semibold text-white hover:bg-red-500 disabled:opacity-50"
                  >
                    Cancel Incident
                  </button>
                </div>
              </div>
            )}
          </section>

          <section className="rounded-xl border border-slate-800 bg-[#111A2C] p-5 space-y-3">
            <h3 className="text-sm font-semibold text-slate-100">
              Guardian Assignments ({detail?.assignments.length ?? 0})
            </h3>
            {!detail || detail.assignments.length === 0 ? (
              <p className="text-xs text-slate-400">No nearby Guardians were assigned to this incident.</p>
            ) : (
              <div className="space-y-2">
                {detail.assignments.map((assignment) => {
                  const guardian = profilesById[assignment.guardian_id];
                  return (
                    <div
                      key={assignment.id}
                      className="flex items-center justify-between gap-3 rounded-lg border border-slate-800 bg-[#0D1526] px-3.5 py-2.5 text-xs"
                    >
                      <div>
                        <p className="font-semibold text-slate-100">
                          {guardian?.full_name?.trim() || `${assignment.guardian_id.slice(0, 8)}...`}
                        </p>
                        <p className="text-slate-400">
                          Notified {formatTimestamp(assignment.notified_at)}
                          {assignment.distance_meters !== null
                            ? ` • ${Math.round(assignment.distance_meters)}m at trigger`
                            : ""}
                        </p>
                      </div>
                      <span className="rounded-full border border-slate-700 bg-[#172338] px-2.5 py-0.5 font-semibold capitalize text-slate-200">
                        {assignment.status}
                      </span>
                    </div>
                  );
                })}
              </div>
            )}
          </section>

          <section className="rounded-xl border border-slate-800 bg-[#111A2C] p-5 space-y-3">
            <h3 className="text-sm font-semibold text-slate-100">
              Audit Timeline ({detail?.events.length ?? 0})
            </h3>
            {!detail || detail.events.length === 0 ? (
              <p className="text-xs text-slate-400">No audit timeline entries recorded.</p>
            ) : (
              <ol className="space-y-2 max-h-64 overflow-auto pr-1">
                {detail.events.map((ev) => (
                  <li
                    key={ev.id}
                    className="rounded-lg border border-slate-800 bg-[#0D1526] px-3 py-2 text-xs flex flex-wrap justify-between gap-2"
                  >
                    <div>
                      <span className="font-mono font-semibold text-slate-200">{ev.event_type}</span>
                      <span className="text-slate-400"> by {ev.actor_role}</span>
                    </div>
                    <span className="text-slate-400">{formatTimestamp(ev.created_at)}</span>
                  </li>
                ))}
              </ol>
            )}
          </section>
        </div>
      </div>

      <ConfirmActionDialog
        request={confirmDialogRequest}
        isBusy={isActionBusy}
        onCancel={() => setPendingAction(null)}
        onConfirm={() => void handleConfirmAction()}
      />
    </div>
  );
}
