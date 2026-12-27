import { Activity, AlertTriangle, LayoutDashboard, Lock, Map, Shield, Users, X } from "lucide-react";

export type CommandSection = "live" | "overview" | "incidents" | "personnel" | "activity";

interface SidebarProps {
  activeSection: CommandSection;
  activeIncidentsCount: number;
  totalIncidentsCount: number;
  guardiansCount: number;
  eventsCount: number;
  mobileOpen: boolean;
  onCloseMobile: () => void;
  onSelectSection: (section: CommandSection) => void;
}

export function Sidebar({
  activeSection,
  activeIncidentsCount,
  totalIncidentsCount,
  guardiansCount,
  eventsCount,
  mobileOpen,
  onCloseMobile,
  onSelectSection,
}: SidebarProps) {
  const navItems: Array<{
    id: CommandSection;
    label: string;
    icon: typeof LayoutDashboard;
    badge?: string | number;
    badgeEmergency?: boolean;
  }> = [
    {
      id: "live",
      label: "Live Operations",
      icon: Map,
      badge: activeIncidentsCount > 0 ? `${activeIncidentsCount} live` : undefined,
      badgeEmergency: activeIncidentsCount > 0,
    },
    {
      id: "overview",
      label: "Overview",
      icon: LayoutDashboard,
    },
    {
      id: "incidents",
      label: "SOS Incidents",
      icon: AlertTriangle,
      badge: activeIncidentsCount > 0 ? `${activeIncidentsCount} active` : totalIncidentsCount,
      badgeEmergency: activeIncidentsCount > 0,
    },
    {
      id: "personnel",
      label: "Personnel & Guardians",
      icon: Users,
      badge: guardiansCount,
    },
    {
      id: "activity",
      label: "Activity / Audit",
      icon: Activity,
      badge: eventsCount,
    },
  ];

  const sidebarContent = (
    <div className="flex h-full flex-col bg-[#111A2C] border-r border-slate-800">
      <div className="flex items-center justify-between px-5 h-16 border-b border-slate-800">
        <div className="flex items-center gap-3">
          <div className="h-9 w-9 rounded-lg bg-blue-600 text-white flex items-center justify-center shrink-0">
            <Shield className="h-5 w-5" aria-hidden="true" />
          </div>
          <div>
            <p className="text-sm font-bold tracking-tight text-slate-100">SafeMesh</p>
            <p className="text-[11px] font-medium text-slate-400">Dispatch Command</p>
          </div>
        </div>
        <button
          type="button"
          onClick={onCloseMobile}
          aria-label="Close navigation menu"
          className="lg:hidden rounded-lg p-1.5 text-slate-400 hover:text-slate-100 hover:bg-slate-800"
        >
          <X className="h-4 w-4" aria-hidden="true" />
        </button>
      </div>

      <nav aria-label="Primary navigation" className="flex-1 px-3 py-4 space-y-1">
        {navItems.map((item) => {
          const Icon = item.icon;
          const active = activeSection === item.id;
          return (
            <button
              key={item.id}
              type="button"
              aria-current={active ? "page" : undefined}
              onClick={() => {
                onSelectSection(item.id);
                onCloseMobile();
              }}
              className={`w-full flex items-center justify-between gap-2.5 rounded-lg px-3 py-2.5 text-sm font-medium transition-colors ${
                active
                  ? "bg-blue-600/15 text-blue-300 border border-blue-500/30"
                  : "text-slate-300 hover:bg-slate-800/70 hover:text-slate-100 border border-transparent"
              }`}
            >
              <span className="flex items-center gap-2.5 min-w-0">
                <Icon
                  className={`h-4 w-4 shrink-0 ${active ? "text-blue-400" : "text-slate-400"}`}
                  aria-hidden="true"
                />
                <span className="truncate">{item.label}</span>
              </span>

              {item.badge !== undefined && (
                <span
                  className={`shrink-0 rounded-md px-2 py-0.5 text-[11px] font-semibold tabular-nums ${
                    item.badgeEmergency
                      ? "bg-red-500/20 text-red-300 border border-red-500/30"
                      : "bg-slate-800 text-slate-300"
                  }`}
                >
                  {item.badge}
                </span>
              )}
            </button>
          );
        })}
      </nav>

      <div className="p-4 border-t border-slate-800">
        <div className="rounded-lg border border-slate-800 bg-[#0D1526] p-3 text-xs space-y-1">
          <div className="flex items-center gap-1.5 font-semibold text-slate-200">
            <Lock className="h-3.5 w-3.5 text-emerald-400" aria-hidden="true" />
            RLS Enforced
          </div>
          <p className="text-[11px] text-slate-400 leading-relaxed">
            Authenticated via <code className="font-mono text-slate-300">admin_users</code>.
            Guardian coordinates remain server-only.
          </p>
        </div>
      </div>
    </div>
  );

  return (
    <>
      <aside className="hidden lg:block lg:w-64 lg:fixed lg:inset-y-0 lg:left-0 z-30">
        {sidebarContent}
      </aside>

      {mobileOpen && (
        <div className="fixed inset-0 z-40 lg:hidden flex">
          <div
            className="fixed inset-0 bg-black/70"
            onClick={onCloseMobile}
            aria-hidden="true"
          />
          <div className="relative w-72 max-w-[82vw] h-full z-10">{sidebarContent}</div>
        </div>
      )}
    </>
  );
}
