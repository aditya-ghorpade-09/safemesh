import { useCallback, useEffect, useState } from "react";
import { AlertCircle, LogOut, Menu, RefreshCw } from "lucide-react";
import { ActivityView } from "./components/ActivityView";
import { IncidentDetailPanel } from "./components/IncidentDetailPanel";
import { IncidentList } from "./components/IncidentList";
import { LiveOperationsView } from "./components/LiveOperationsView";
import { LoginForm } from "./components/LoginForm";
import { OverviewView } from "./components/OverviewView";
import { PersonnelView } from "./components/PersonnelView";
import { Sidebar, type CommandSection } from "./components/Sidebar";
import {
  fetchDashboardSnapshot,
  fetchIncidentDetail,
  invokeAdminIncidentAction,
  signInAsAdmin,
  signOutAdmin,
  verifyActiveAdminSession,
} from "./lib/adminApi";
import { formatTimestamp } from "./lib/formatters";
import { getSupabaseClient, isSupabaseConfigured } from "./lib/supabase";
import type {
  AdminEmergencyContactRecord,
  AdminUserRecord,
  DashboardSnapshot,
  IncidentDetailData,
  IncidentRecord,
  IncidentStatusFilter,
} from "./types/safemesh";

const SECTION_META: Record<CommandSection, { title: string; subtitle: string }> = {
  live: {
    title: "Live Operations Map",
    subtitle: "Real-time active SOS tracking, movement trails, and immediate dispatch focus",
  },
  overview: {
    title: "Operations Overview",
    subtitle: "Real-time SOS posture, status distribution, and recent audit activity",
  },
  incidents: {
    title: "SOS Incidents",
    subtitle: "Emergency queue inspection, location trail mapping, and dispatch actions",
  },
  personnel: {
    title: "Personnel & Guardians",
    subtitle: "Community Guardian availability and RLS-compliant assignment status",
  },
  activity: {
    title: "Activity & Audit Log",
    subtitle: "Immutable operational trail across SOS, Safe Timer, and Admin actions",
  },
};

export function App() {
  const [authChecked, setAuthChecked] = useState(false);
  const [adminUser, setAdminUser] = useState<AdminUserRecord | null>(null);
  const [authBusy, setAuthBusy] = useState(false);
  const [authError, setAuthError] = useState<string | null>(null);

  const [activeSection, setActiveSection] = useState<CommandSection>("live");
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const [snapshot, setSnapshot] = useState<DashboardSnapshot | null>(null);
  const [dashboardBusy, setDashboardBusy] = useState(false);
  const [dashboardError, setDashboardError] = useState<string | null>(null);

  const [statusFilter, setStatusFilter] = useState<IncidentStatusFilter>("all");
  const [searchQuery, setSearchQuery] = useState("");
  const [selectedIncidentId, setSelectedIncidentId] = useState<string | null>(null);
  const [incidentDetail, setIncidentDetail] = useState<IncidentDetailData | null>(null);
  const [detailBusy, setDetailBusy] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);

  const [emergencyContacts, setEmergencyContacts] = useState<AdminEmergencyContactRecord[] | null>(null);
  const [contactsError, setContactsError] = useState<string | null>(null);
  const [actionBusy, setActionBusy] = useState(false);
  const [actionFeedback, setActionFeedback] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);

  const loadSnapshot = useCallback(async () => {
    setDashboardBusy(true);
    setDashboardError(null);
    try {
      const next = await fetchDashboardSnapshot();
      setSnapshot(next);
    } catch (err) {
      setDashboardError(err instanceof Error ? err.message : "Failed to load dashboard data.");
    } finally {
      setDashboardBusy(false);
    }
  }, []);

  const loadSelectedDetail = useCallback(async (incidentId: string) => {
    setDetailBusy(true);
    setDetailError(null);
    try {
      const detail = await fetchIncidentDetail(incidentId);
      setIncidentDetail(detail);
    } catch (err) {
      setDetailError(err instanceof Error ? err.message : "Failed to load incident details.");
    } finally {
      setDetailBusy(false);
    }
  }, []);

  useEffect(() => {
    let active = true;
    if (!isSupabaseConfigured) {
      setAuthChecked(true);
      return;
    }

    (async () => {
      try {
        const verified = await verifyActiveAdminSession();
        if (!active) return;
        setAdminUser(verified);
        if (verified) {
          await loadSnapshot();
        }
      } catch (err) {
        if (!active) return;
        setAuthError(err instanceof Error ? err.message : "Unable to verify session.");
      } finally {
        if (active) setAuthChecked(true);
      }
    })();

    const supabase = getSupabaseClient();
    const {
      data: { subscription },
    } = supabase.auth.onAuthStateChange((event) => {
      if (event === "SIGNED_OUT") {
        setAdminUser(null);
        setSnapshot(null);
        setSelectedIncidentId(null);
        setIncidentDetail(null);
        setEmergencyContacts(null);
      }
    });

    return () => {
      active = false;
      subscription.unsubscribe();
    };
  }, [loadSnapshot]);

  async function handleSignIn(email: string, password: string) {
    setAuthBusy(true);
    setAuthError(null);
    try {
      const verifiedAdmin = await signInAsAdmin(email, password);
      setAdminUser(verifiedAdmin);
      await loadSnapshot();
    } catch (err) {
      setAuthError(err instanceof Error ? err.message : "Sign-in failed.");
    } finally {
      setAuthBusy(false);
    }
  }

  async function handleSignOut() {
    await signOutAdmin();
    setAdminUser(null);
    setSnapshot(null);
    setSelectedIncidentId(null);
    setIncidentDetail(null);
    setEmergencyContacts(null);
    setActionFeedback(null);
    setActionError(null);
  }

  function handleSelectIncident(incident: IncidentRecord) {
    setActiveSection("incidents");
    setSelectedIncidentId(incident.id);
    setEmergencyContacts(null);
    setContactsError(null);
    setActionFeedback(null);
    setActionError(null);
    void loadSelectedDetail(incident.id);
  }

  async function handleLoadEmergencyContacts() {
    if (!selectedIncidentId) return;
    setActionBusy(true);
    setContactsError(null);
    setActionError(null);
    try {
      const res = await invokeAdminIncidentAction({
        action: "get_emergency_contacts",
        incident_id: selectedIncidentId,
      });
      setEmergencyContacts(res.emergency_contacts ?? []);
    } catch (err) {
      setContactsError(
        err instanceof Error ? err.message : "Unable to load emergency contacts.",
      );
    } finally {
      setActionBusy(false);
    }
  }

  async function handleAddAdminNote(note: string) {
    if (!selectedIncidentId) return;
    setActionBusy(true);
    setActionError(null);
    setActionFeedback(null);
    try {
      await invokeAdminIncidentAction({
        action: "add_note",
        incident_id: selectedIncidentId,
        note,
      });
      setActionFeedback("Admin audit note recorded.");
      await Promise.all([loadSnapshot(), loadSelectedDetail(selectedIncidentId)]);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : "Unable to add note.");
    } finally {
      setActionBusy(false);
    }
  }

  async function handleCloseIncident(action: "resolve" | "cancel", note: string) {
    if (!selectedIncidentId) return;
    setActionBusy(true);
    setActionError(null);
    setActionFeedback(null);
    try {
      await invokeAdminIncidentAction({
        action,
        incident_id: selectedIncidentId,
        resolution_note: note,
      });
      setActionFeedback(
        action === "resolve" ? "Incident marked as resolved." : "Incident marked as cancelled.",
      );
      await Promise.all([loadSnapshot(), loadSelectedDetail(selectedIncidentId)]);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : "Unable to update incident status.");
    } finally {
      setActionBusy(false);
    }
  }

  const handleActiveIncidentsSynced = useCallback(
    (
      activeIncidents: IncidentRecord[],
      syncedProfiles: Record<string, import("./types/safemesh").SafeProfileRecord>,
    ) => {
      let closedIncidentDetected = false;
      setSnapshot((prev) => {
        if (!prev) return prev;
        const activeById: Record<string, IncidentRecord> = {};
        for (const inc of activeIncidents) {
          activeById[inc.id] = inc;
        }
        closedIncidentDetected = prev.incidents.some(
          (inc) => inc.status === "active" && !activeById[inc.id],
        );
        const updatedList = prev.incidents.map((inc) => activeById[inc.id] ?? inc);
        for (const inc of activeIncidents) {
          if (!updatedList.some((existing) => existing.id === inc.id)) {
            updatedList.unshift(inc);
          }
        }
        return {
          ...prev,
          incidents: updatedList,
          profilesById: { ...prev.profilesById, ...syncedProfiles },
        };
      });
      if (closedIncidentDetected) {
        void loadSnapshot();
      }
    },
    [loadSnapshot],
  );

  if (!authChecked) {
    return (
      <div className="min-h-screen flex items-center justify-center bg-[#0B111E] text-sm text-slate-400">
        Verifying SafeMesh administrator session...
      </div>
    );
  }

  if (!adminUser) {
    return (
      <LoginForm
        isConfigured={isSupabaseConfigured}
        isSubmitting={authBusy}
        errorMessage={authError}
        onSubmit={handleSignIn}
      />
    );
  }

  const incidents = snapshot?.incidents ?? [];
  const profilesById = snapshot?.profilesById ?? {};
  const guardians = snapshot?.guardians ?? [];
  const assignments = snapshot?.assignments ?? [];
  const recentEvents = snapshot?.recentEvents ?? [];

  const incidentsById: Record<string, IncidentRecord> = {};
  for (const inc of incidents) {
    incidentsById[inc.id] = inc;
  }

  const activeIncidentsCount = incidents.filter((inc) => inc.status === "active").length;
  const selectedIncident = incidents.find((inc) => inc.id === selectedIncidentId) ?? null;
  const sectionHeader = SECTION_META[activeSection];

  return (
    <div className="min-h-screen bg-[#0B111E] text-slate-100">
      <Sidebar
        activeSection={activeSection}
        activeIncidentsCount={activeIncidentsCount}
        totalIncidentsCount={incidents.length}
        guardiansCount={guardians.length}
        eventsCount={recentEvents.length}
        mobileOpen={mobileMenuOpen}
        onCloseMobile={() => setMobileMenuOpen(false)}
        onSelectSection={(section) => {
          setActiveSection(section);
          if (section !== "incidents") {
            setSelectedIncidentId(null);
          }
        }}
      />

      <div className="lg:pl-64 flex flex-col min-h-screen">
        {/* Top Command Header */}
        <header className="sticky top-0 z-20 h-16 bg-[#111A2C]/95 backdrop-blur border-b border-slate-800 px-4 sm:px-6 flex items-center justify-between gap-4">
          <div className="flex items-center gap-3 min-w-0">
            <button
              type="button"
              onClick={() => setMobileMenuOpen(true)}
              aria-label="Open navigation menu"
              className="lg:hidden rounded-lg border border-slate-700 bg-[#172338] p-2 text-slate-200 hover:bg-slate-800"
            >
              <Menu className="h-4 w-4" aria-hidden="true" />
            </button>
            <div className="min-w-0">
              <h1 className="text-sm sm:text-base font-semibold text-slate-100 truncate">
                {sectionHeader.title}
              </h1>
              <p className="hidden sm:block text-xs text-slate-400 truncate">
                {sectionHeader.subtitle}
              </p>
            </div>
          </div>

          <div className="flex items-center gap-2.5 shrink-0">
            <div className="hidden md:flex items-center gap-2 rounded-lg border border-slate-800 bg-[#0D1526] px-3 py-1.5 text-xs">
              <span
                className={`h-2 w-2 rounded-full ${
                  dashboardError
                    ? "bg-amber-400"
                    : dashboardBusy
                    ? "bg-blue-400"
                    : "bg-emerald-400"
                }`}
                aria-hidden="true"
              />
              <span className="text-slate-300">
                {dashboardBusy
                  ? "Syncing..."
                  : snapshot
                  ? `Synced ${formatTimestamp(snapshot.refreshedAtIso)}`
                  : "Connected"}
              </span>
            </div>

            <button
              type="button"
              onClick={() => void loadSnapshot()}
              disabled={dashboardBusy}
              aria-label="Refresh operational data"
              className="inline-flex items-center gap-1.5 rounded-lg border border-slate-700 bg-[#172338] px-3 py-1.5 text-xs font-semibold text-slate-200 hover:bg-slate-800 disabled:opacity-60"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${dashboardBusy ? "animate-spin" : ""}`} aria-hidden="true" />
              <span className="hidden sm:inline">Sync</span>
            </button>

            <div className="hidden sm:block text-right px-2">
              <p className="text-xs font-semibold text-slate-100 leading-tight">
                {adminUser.full_name}
              </p>
              <p className="text-[11px] text-slate-400 leading-tight">{adminUser.email}</p>
            </div>

            <button
              type="button"
              onClick={handleSignOut}
              className="inline-flex items-center gap-1.5 rounded-lg border border-slate-700 bg-[#172338] px-3 py-1.5 text-xs font-semibold text-slate-200 hover:bg-slate-800"
            >
              <LogOut className="h-3.5 w-3.5" aria-hidden="true" />
              <span className="hidden sm:inline">Sign Out</span>
            </button>
          </div>
        </header>

        <main className="flex-1 p-4 sm:p-6 max-w-7xl w-full mx-auto space-y-6">
          {dashboardError && (
            <div
              role="alert"
              className="flex items-start gap-2.5 rounded-xl border border-red-500/35 bg-red-500/10 p-4 text-xs text-red-200"
            >
              <AlertCircle className="h-4 w-4 mt-0.5 shrink-0 text-red-400" aria-hidden="true" />
              <span>{dashboardError}</span>
            </div>
          )}

          {activeSection === "live" && (
            <LiveOperationsView
              initialIncidents={incidents}
              initialProfilesById={profilesById}
              onInspectIncidentDetail={handleSelectIncident}
              onActiveIncidentsSynced={handleActiveIncidentsSynced}
            />
          )}

          {activeSection === "overview" && (
            <OverviewView
              incidents={incidents}
              profilesById={profilesById}
              guardians={guardians}
              recentEvents={recentEvents}
              isLoading={dashboardBusy}
              onInspectIncident={handleSelectIncident}
              onOpenIncidents={() => {
                setSelectedIncidentId(null);
                setActiveSection("incidents");
              }}
              onOpenActiveIncidents={() => {
                setSelectedIncidentId(null);
                setStatusFilter("active");
                setActiveSection("incidents");
              }}
              onOpenActivity={() => setActiveSection("activity")}
            />
          )}

          {activeSection === "incidents" &&
            (selectedIncident ? (
              <IncidentDetailPanel
                incident={selectedIncident}
                citizen={profilesById[selectedIncident.citizen_id]}
                profilesById={profilesById}
                detail={incidentDetail}
                isLoading={detailBusy}
                errorMessage={detailError}
                emergencyContacts={emergencyContacts}
                contactsError={contactsError}
                isActionBusy={actionBusy}
                actionFeedback={actionFeedback}
                actionError={actionError}
                onRefreshDetail={() => void loadSelectedDetail(selectedIncident.id)}
                onLoadEmergencyContacts={handleLoadEmergencyContacts}
                onAddAdminNote={handleAddAdminNote}
                onCloseIncident={handleCloseIncident}
                onBackToList={() => setSelectedIncidentId(null)}
              />
            ) : (
              <IncidentList
                incidents={incidents}
                profilesById={profilesById}
                selectedIncidentId={selectedIncidentId}
                statusFilter={statusFilter}
                searchQuery={searchQuery}
                isLoading={dashboardBusy}
                onStatusFilterChange={setStatusFilter}
                onSearchQueryChange={setSearchQuery}
                onSelectIncident={handleSelectIncident}
                onRefresh={() => void loadSnapshot()}
              />
            ))}

          {activeSection === "personnel" && (
            <PersonnelView
              guardians={guardians}
              assignments={assignments}
              isLoading={dashboardBusy}
              onRefresh={() => void loadSnapshot()}
            />
          )}

          {activeSection === "activity" && (
            <ActivityView
              events={recentEvents}
              incidentsById={incidentsById}
              isLoading={dashboardBusy}
              onRefresh={() => void loadSnapshot()}
              onInspectIncident={handleSelectIncident}
            />
          )}
        </main>
      </div>
    </div>
  );
}

export default App;
