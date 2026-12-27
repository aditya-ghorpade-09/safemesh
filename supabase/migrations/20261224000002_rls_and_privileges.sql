-- ============================================================================
-- SafeMesh V1 — Migration 002: Row Level Security (RLS) & Table Privileges
-- ============================================================================

-- ----------------------------------------------------------------------------
-- Enable and force RLS across all tables
-- ----------------------------------------------------------------------------
ALTER TABLE public.profiles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.profiles FORCE ROW LEVEL SECURITY;

ALTER TABLE public.guardian_discovery_locations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.guardian_discovery_locations FORCE ROW LEVEL SECURITY;

ALTER TABLE public.emergency_contacts ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.emergency_contacts FORCE ROW LEVEL SECURITY;

ALTER TABLE public.devices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.devices FORCE ROW LEVEL SECURITY;

ALTER TABLE public.incidents ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.incidents FORCE ROW LEVEL SECURITY;

ALTER TABLE public.safe_timers ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.safe_timers FORCE ROW LEVEL SECURITY;

ALTER TABLE public.incident_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.incident_events FORCE ROW LEVEL SECURITY;

ALTER TABLE public.guardian_assignments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.guardian_assignments FORCE ROW LEVEL SECURITY;

ALTER TABLE public.location_updates ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.location_updates FORCE ROW LEVEL SECURITY;

ALTER TABLE public.notification_deliveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.notification_deliveries FORCE ROW LEVEL SECURITY;

ALTER TABLE public.admin_users ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.admin_users FORCE ROW LEVEL SECURITY;

-- ----------------------------------------------------------------------------
-- Helper functions for RLS (SECURITY DEFINER prevents recursive RLS evaluation)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.is_active_admin()
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.admin_users au
        WHERE au.user_id = auth.uid()
          AND au.is_active = TRUE
    );
$$;

CREATE OR REPLACE FUNCTION public.is_accepted_guardian(p_incident_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.guardian_assignments ga
        WHERE ga.incident_id = p_incident_id
          AND ga.guardian_id = auth.uid()
          AND ga.status = 'accepted'
    );
$$;

REVOKE ALL ON FUNCTION public.is_active_admin() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.is_active_admin() TO authenticated;

REVOKE ALL ON FUNCTION public.is_accepted_guardian(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.is_accepted_guardian(UUID) TO authenticated;

-- ----------------------------------------------------------------------------
-- Least-privilege table-level grants / revokes (defense-in-depth alongside RLS)
-- ----------------------------------------------------------------------------
REVOKE ALL ON public.guardian_discovery_locations FROM anon, authenticated;

REVOKE SELECT, INSERT, UPDATE, DELETE ON public.profiles FROM anon, authenticated;

GRANT SELECT (
    id,
    full_name,
    phone_number,
    avatar_url,
    emergency_notes,
    is_guardian_mode_enabled,
    guardian_availability,
    has_safety_pin,
    pin_updated_at,
    created_at,
    updated_at
) ON public.profiles TO authenticated;

GRANT UPDATE (
    full_name,
    phone_number,
    avatar_url,
    emergency_notes,
    is_guardian_mode_enabled,
    guardian_availability
) ON public.profiles TO authenticated;

REVOKE DELETE ON
    public.incidents,
    public.safe_timers,
    public.incident_events,
    public.guardian_assignments,
    public.location_updates,
    public.notification_deliveries,
    public.admin_users
FROM anon, authenticated;

REVOKE INSERT ON
    public.incidents,
    public.safe_timers,
    public.incident_events,
    public.guardian_assignments,
    public.notification_deliveries,
    public.admin_users
FROM anon, authenticated;

REVOKE UPDATE ON
    public.incidents,
    public.safe_timers,
    public.incident_events,
    public.guardian_assignments,
    public.location_updates,
    public.notification_deliveries,
    public.admin_users
FROM anon, authenticated;

-- ----------------------------------------------------------------------------
-- 1. profiles & safe_profiles view
--    safety_pin_hash, pin_failed_attempts, and pin_locked_until are never
--    readable by Citizens, Guardians, or Admins.
--    Guardians have NO direct SELECT access to profiles or safe_profiles.
-- ----------------------------------------------------------------------------
CREATE POLICY profiles_select_own_or_admin
    ON public.profiles
    FOR SELECT
    TO authenticated
    USING (auth.uid() = id OR public.is_active_admin());

CREATE POLICY profiles_update_own
    ON public.profiles
    FOR UPDATE
    TO authenticated
    USING (auth.uid() = id)
    WITH CHECK (auth.uid() = id);

CREATE OR REPLACE VIEW public.safe_profiles
WITH (security_invoker = true)
AS
SELECT
    id,
    full_name,
    phone_number,
    avatar_url,
    emergency_notes,
    is_guardian_mode_enabled,
    guardian_availability,
    has_safety_pin,
    pin_updated_at,
    created_at,
    updated_at
FROM public.profiles;

REVOKE ALL ON public.safe_profiles FROM PUBLIC, anon;
GRANT SELECT ON public.safe_profiles TO authenticated;

-- ----------------------------------------------------------------------------
-- 2. guardian_discovery_locations policies
--    Zero policies for anon/authenticated (including Admins).
--    Accessible exclusively via service_role / SECURITY DEFINER server logic.
-- ----------------------------------------------------------------------------

-- ----------------------------------------------------------------------------
-- 3. emergency_contacts policies
--    Owners have full CRUD on their own contacts.
--    Guardians NEVER have access.
--    Admins must use the audited admin_get_active_incident_emergency_contacts()
--    RPC / admin-incident-actions endpoint (active incidents only).
-- ----------------------------------------------------------------------------
CREATE POLICY emergency_contacts_select_own
    ON public.emergency_contacts
    FOR SELECT
    TO authenticated
    USING (auth.uid() = user_id);

CREATE POLICY emergency_contacts_insert_own
    ON public.emergency_contacts
    FOR INSERT
    TO authenticated
    WITH CHECK (auth.uid() = user_id);

CREATE POLICY emergency_contacts_update_own
    ON public.emergency_contacts
    FOR UPDATE
    TO authenticated
    USING (auth.uid() = user_id)
    WITH CHECK (auth.uid() = user_id);

CREATE POLICY emergency_contacts_delete_own
    ON public.emergency_contacts
    FOR DELETE
    TO authenticated
    USING (auth.uid() = user_id);

-- ----------------------------------------------------------------------------
-- 4. devices policies (owner only)
-- ----------------------------------------------------------------------------
CREATE POLICY devices_select_own
    ON public.devices
    FOR SELECT
    TO authenticated
    USING (auth.uid() = user_id);

CREATE POLICY devices_insert_own
    ON public.devices
    FOR INSERT
    TO authenticated
    WITH CHECK (auth.uid() = user_id);

CREATE POLICY devices_update_own
    ON public.devices
    FOR UPDATE
    TO authenticated
    USING (auth.uid() = user_id)
    WITH CHECK (auth.uid() = user_id);

CREATE POLICY devices_delete_own
    ON public.devices
    FOR DELETE
    TO authenticated
    USING (auth.uid() = user_id);

-- ----------------------------------------------------------------------------
-- 5. incidents policies
--    Direct Citizen INSERT/UPDATE/DELETE is prohibited (must use dispatch-sos).
--    Admin updates must go through audited admin_close_incident() / Edge Function.
--    Accepted Guardians may SELECT only while incident is active.
-- ----------------------------------------------------------------------------
CREATE POLICY incidents_select_citizen_accepted_guardian_or_admin
    ON public.incidents
    FOR SELECT
    TO authenticated
    USING (
        auth.uid() = citizen_id
        OR public.is_active_admin()
        OR (status = 'active' AND public.is_accepted_guardian(id))
    );

-- ----------------------------------------------------------------------------
-- 6. safe_timers policies
--    Citizen SELECT own; mutations go through manage-safe-timer / server RPC.
-- ----------------------------------------------------------------------------
CREATE POLICY safe_timers_select_own_or_active_incident_admin
    ON public.safe_timers
    FOR SELECT
    TO authenticated
    USING (
        auth.uid() = citizen_id
        OR (
            public.is_active_admin()
            AND incident_id IS NOT NULL
        )
    );

-- ----------------------------------------------------------------------------
-- 7. incident_events policies (immutable; server-written only)
--    Accepted Guardians see only non-sensitive active incident lifecycle events.
-- ----------------------------------------------------------------------------
CREATE POLICY incident_events_select_authorized
    ON public.incident_events
    FOR SELECT
    TO authenticated
    USING (
        public.is_active_admin()
        OR EXISTS (
            SELECT 1
            FROM public.incidents i
            WHERE i.id = incident_events.incident_id
              AND (
                  i.citizen_id = auth.uid()
                  OR (
                      i.status = 'active'
                      AND public.is_accepted_guardian(i.id)
                      AND incident_events.event_type IN (
                          'incident_triggered',
                          'guardian_accepted',
                          'guardian_withdrawn',
                          'location_shared',
                          'incident_resolved',
                          'incident_cancelled'
                      )
                  )
              )
        )
    );

-- ----------------------------------------------------------------------------
-- 8. guardian_assignments policies
--    Notified Guardians can read their own assignment offer.
--    Mutations occur through validated SECURITY DEFINER RPCs.
-- ----------------------------------------------------------------------------
CREATE POLICY guardian_assignments_select_authorized
    ON public.guardian_assignments
    FOR SELECT
    TO authenticated
    USING (
        auth.uid() = guardian_id
        OR public.is_active_admin()
        OR EXISTS (
            SELECT 1
            FROM public.incidents i
            WHERE i.id = guardian_assignments.incident_id
              AND i.citizen_id = auth.uid()
        )
    );

-- ----------------------------------------------------------------------------
-- 9. location_updates policies (Citizen-only INSERT while active; immutable)
-- ----------------------------------------------------------------------------
CREATE POLICY location_updates_select_authorized
    ON public.location_updates
    FOR SELECT
    TO authenticated
    USING (
        auth.uid() = citizen_id
        OR public.is_active_admin()
        OR (
            public.is_accepted_guardian(incident_id)
            AND EXISTS (
                SELECT 1
                FROM public.incidents i
                WHERE i.id = location_updates.incident_id
                  AND i.status = 'active'
            )
        )
    );

CREATE POLICY location_updates_insert_citizen_active_incident
    ON public.location_updates
    FOR INSERT
    TO authenticated
    WITH CHECK (
        auth.uid() = citizen_id
        AND EXISTS (
            SELECT 1
            FROM public.incidents i
            WHERE i.id = location_updates.incident_id
              AND i.citizen_id = auth.uid()
              AND i.status = 'active'
        )
    );

-- ----------------------------------------------------------------------------
-- 10. notification_deliveries policies (server-written; owner/admin read)
-- ----------------------------------------------------------------------------
CREATE POLICY notification_deliveries_select_owner_or_admin
    ON public.notification_deliveries
    FOR SELECT
    TO authenticated
    USING (
        public.is_active_admin()
        OR EXISTS (
            SELECT 1
            FROM public.incidents i
            WHERE i.id = notification_deliveries.incident_id
              AND i.citizen_id = auth.uid()
        )
    );

-- ----------------------------------------------------------------------------
-- 11. admin_users policies (read-only for active admins; zero client writes)
-- ----------------------------------------------------------------------------
CREATE POLICY admin_users_select_active_admins
    ON public.admin_users
    FOR SELECT
    TO authenticated
    USING (public.is_active_admin());
