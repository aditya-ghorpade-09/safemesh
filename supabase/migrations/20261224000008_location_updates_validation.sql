-- ============================================================================
-- SafeMesh V1 — Migration 008: Live Location Update Validation Hardening
-- ============================================================================
-- Hardens public.location_updates for direct authenticated inserts and server
-- inserts without weakening RLS, privileges, or initial-location protections:
-- 1. Rejects recorded_at timestamps more than 60 seconds in the future.
-- 2. Rejects stale live_gps updates older than 120 seconds (streaming rows).
-- 3. Preserves legitimate historical last_known updates (still future-bounded).
-- 4. Preserves ownership, active-incident, and server-only is_initial guards.
-- 5. Adds concurrency-safe per-incident rate limiting (max 12 streaming
--    updates per 60 seconds), compatible with the planned Foreground Service
--    and existing batch recovery/migration tests.

CREATE INDEX IF NOT EXISTS idx_location_updates_incident_streaming_created
    ON public.location_updates (incident_id, created_at DESC)
    WHERE is_initial = FALSE;

CREATE OR REPLACE FUNCTION public.validate_citizen_location_update()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
DECLARE
    v_citizen_id UUID;
    v_status TEXT;
    v_now TIMESTAMPTZ := NOW();
    v_recent_count INTEGER;
    v_max_future_skew CONSTANT INTERVAL := INTERVAL '60 seconds';
    v_max_live_gps_age CONSTANT INTERVAL := INTERVAL '120 seconds';
    v_rate_window CONSTANT INTERVAL := INTERVAL '60 seconds';
    v_max_streaming_per_window CONSTANT INTEGER := 12;
BEGIN
    IF NEW.is_initial = TRUE
       AND (
           auth.uid() IS NOT NULL
           OR COALESCE(auth.role(), current_user) NOT IN ('service_role', 'postgres', 'supabase_admin')
       ) THEN
        RAISE EXCEPTION 'Only server-side SOS dispatch may set is_initial = TRUE';
    END IF;

    SELECT citizen_id, status
    INTO v_citizen_id, v_status
    FROM public.incidents
    WHERE id = NEW.incident_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Incident % not found', NEW.incident_id;
    END IF;

    IF v_citizen_id <> NEW.citizen_id THEN
        RAISE EXCEPTION 'Only the incident citizen may upload location_updates';
    END IF;

    IF v_status <> 'active' THEN
        RAISE EXCEPTION 'Location updates are only accepted while incident is active';
    END IF;

    IF NEW.recorded_at IS NULL THEN
        RAISE EXCEPTION 'recorded_at cannot be null'
            USING ERRCODE = 'not_null_violation';
    END IF;

    -- Reject future-spoofed timestamps beyond a 60-second clock-skew tolerance.
    IF NEW.recorded_at > v_now + v_max_future_skew THEN
        RAISE EXCEPTION 'Location update recorded_at cannot be more than 60 seconds in the future'
            USING ERRCODE = 'check_violation';
    END IF;

    -- Streaming updates (is_initial = FALSE) enforce live freshness & burst caps.
    -- Server-only initial snapshot recovery (is_initial = TRUE) is exempt so delayed
    -- partial-dispatch recovery preserves the incident's original initial timestamp.
    IF NEW.is_initial = FALSE THEN
        IF NEW.location_source = 'live_gps'
           AND NEW.recorded_at < v_now - v_max_live_gps_age THEN
            RAISE EXCEPTION 'Stale live_gps location updates older than 120 seconds are rejected'
                USING ERRCODE = 'check_violation';
        END IF;

        -- Force authoritative server insertion timestamp so clients cannot bypass
        -- rate limiting by supplying a backdated created_at.
        NEW.created_at := v_now;

        -- Serialize concurrent streaming inserts per incident via transaction-scoped
        -- advisory lock (avoids requiring UPDATE privilege on public.incidents).
        PERFORM pg_advisory_xact_lock(
            hashtextextended('location_updates:' || NEW.incident_id::TEXT, 0)
        );

        SELECT COUNT(*)
        INTO v_recent_count
        FROM public.location_updates lu
        WHERE lu.incident_id = NEW.incident_id
          AND lu.is_initial = FALSE
          AND lu.created_at >= v_now - v_rate_window;

        IF v_recent_count >= v_max_streaming_per_window THEN
            RAISE EXCEPTION 'Location update rate limit exceeded (max % updates per 60 seconds per active incident)',
                v_max_streaming_per_window
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;
