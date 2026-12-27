-- ============================================================================
-- SafeMesh V1 — Migration 003: Integrity Triggers & Security RPCs
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Automatically provision a profile on Supabase Auth signup
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.handle_new_auth_user()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    INSERT INTO public.profiles (id, full_name)
    VALUES (
        NEW.id,
        COALESCE(NULLIF(btrim(NEW.raw_user_meta_data ->> 'full_name'), ''), '')
    )
    ON CONFLICT (id) DO NOTHING;

    RETURN NEW;
END;
$$;

CREATE TRIGGER on_auth_user_created
    AFTER INSERT ON auth.users
    FOR EACH ROW
    EXECUTE FUNCTION public.handle_new_auth_user();

-- ----------------------------------------------------------------------------
-- 2. Protect safety_pin_hash & PIN rate-limit metadata against tampering
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.protect_profile_safety_pin()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
DECLARE
    v_allow TEXT := current_setting('app.allow_pin_update', TRUE);
    v_role TEXT := COALESCE(auth.role(), current_user);
    v_is_privileged BOOLEAN := (
        v_allow = 'true'
        OR v_role IN ('service_role', 'postgres', 'supabase_admin')
    );
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF (
            NEW.safety_pin_hash IS NOT NULL
            OR NEW.has_safety_pin = TRUE
            OR NEW.pin_failed_attempts <> 0
            OR NEW.pin_locked_until IS NOT NULL
        ) AND NOT v_is_privileged THEN
            RAISE EXCEPTION 'Safety PIN fields can only be set server-side via set_safety_pin()';
        END IF;
    ELSIF TG_OP = 'UPDATE' THEN
        IF (
            NEW.safety_pin_hash IS DISTINCT FROM OLD.safety_pin_hash
            OR NEW.has_safety_pin IS DISTINCT FROM OLD.has_safety_pin
            OR NEW.pin_failed_attempts IS DISTINCT FROM OLD.pin_failed_attempts
            OR NEW.pin_locked_until IS DISTINCT FROM OLD.pin_locked_until
            OR NEW.pin_updated_at IS DISTINCT FROM OLD.pin_updated_at
        ) AND NOT v_is_privileged THEN
            RAISE EXCEPTION 'Safety PIN fields can only be updated server-side';
        END IF;

        IF NEW.safety_pin_hash IS DISTINCT FROM OLD.safety_pin_hash THEN
            NEW.pin_updated_at := NOW();
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_profiles_protect_safety_pin
    BEFORE INSERT OR UPDATE ON public.profiles
    FOR EACH ROW
    EXECUTE FUNCTION public.protect_profile_safety_pin();

-- ----------------------------------------------------------------------------
-- 3. Clear Guardian discovery coordinates whenever Guardian Mode is disabled
--    or availability changes to unavailable
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.clear_guardian_discovery_on_unavailable()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    IF NEW.is_guardian_mode_enabled = FALSE OR NEW.guardian_availability = 'unavailable' THEN
        DELETE FROM public.guardian_discovery_locations
        WHERE guardian_id = NEW.id;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_profiles_clear_guardian_discovery
    AFTER UPDATE OF is_guardian_mode_enabled, guardian_availability ON public.profiles
    FOR EACH ROW
    EXECUTE FUNCTION public.clear_guardian_discovery_on_unavailable();

-- ----------------------------------------------------------------------------
-- 4. Concurrency-safe max-5 emergency contacts enforcement
--    Locks the parent profile row (FOR UPDATE) to serialize concurrent inserts.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.enforce_max_emergency_contacts()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_count INTEGER;
BEGIN
    PERFORM 1
    FROM public.profiles
    WHERE id = NEW.user_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Owner profile % does not exist', NEW.user_id
            USING ERRCODE = 'foreign_key_violation';
    END IF;

    SELECT COUNT(*)
    INTO v_count
    FROM public.emergency_contacts
    WHERE user_id = NEW.user_id;

    IF v_count >= 5 THEN
        RAISE EXCEPTION 'Maximum of 5 emergency contacts allowed per citizen'
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_emergency_contacts_enforce_max
    BEFORE INSERT ON public.emergency_contacts
    FOR EACH ROW
    EXECUTE FUNCTION public.enforce_max_emergency_contacts();

CREATE OR REPLACE FUNCTION public.prevent_emergency_contact_reassignment()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    IF NEW.user_id <> OLD.user_id THEN
        RAISE EXCEPTION 'Emergency contact ownership cannot be reassigned';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_emergency_contacts_no_reassign
    BEFORE UPDATE ON public.emergency_contacts
    FOR EACH ROW
    EXECUTE FUNCTION public.prevent_emergency_contact_reassignment();

-- ----------------------------------------------------------------------------
-- 5. Immutability & incident deletion prohibition triggers
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.prevent_row_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    RAISE EXCEPTION 'Table % is immutable; % operations are prohibited', TG_TABLE_NAME, TG_OP;
END;
$$;

CREATE TRIGGER trg_incident_events_immutable
    BEFORE UPDATE OR DELETE ON public.incident_events
    FOR EACH ROW
    EXECUTE FUNCTION public.prevent_row_mutation();

CREATE TRIGGER trg_location_updates_immutable
    BEFORE UPDATE OR DELETE ON public.location_updates
    FOR EACH ROW
    EXECUTE FUNCTION public.prevent_row_mutation();

CREATE OR REPLACE FUNCTION public.prevent_incident_deletion()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    RAISE EXCEPTION 'Incidents cannot be deleted; use resolved or cancelled status instead';
END;
$$;

CREATE TRIGGER trg_incidents_no_delete
    BEFORE DELETE ON public.incidents
    FOR EACH ROW
    EXECUTE FUNCTION public.prevent_incident_deletion();

-- Guard updates on incidents so core fields remain immutable & transitions valid
CREATE OR REPLACE FUNCTION public.guard_incident_updates()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    IF NEW.id <> OLD.id
       OR NEW.citizen_id <> OLD.citizen_id
       OR NEW.trigger_source <> OLD.trigger_source
       OR NEW.location_status <> OLD.location_status
       OR NEW.initial_latitude IS DISTINCT FROM OLD.initial_latitude
       OR NEW.initial_longitude IS DISTINCT FROM OLD.initial_longitude
       OR NEW.initial_accuracy_meters IS DISTINCT FROM OLD.initial_accuracy_meters
       OR NEW.initial_location_recorded_at IS DISTINCT FROM OLD.initial_location_recorded_at
       OR NEW.emergency_context IS DISTINCT FROM OLD.emergency_context
       OR NEW.triggered_at <> OLD.triggered_at
       OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'Immutable incident creation fields cannot be modified';
    END IF;

    IF OLD.status <> 'active' AND NEW.status <> OLD.status THEN
        RAISE EXCEPTION 'Closed incident status (%) cannot be changed', OLD.status;
    END IF;

    IF OLD.status = 'active' AND NEW.status NOT IN ('resolved', 'cancelled') THEN
        RAISE EXCEPTION 'Active incident can only transition to resolved or cancelled';
    END IF;

    IF OLD.status = 'active' AND NEW.status IN ('resolved', 'cancelled') THEN
        NEW.resolved_at := COALESCE(NEW.resolved_at, NOW());
        IF auth.uid() IS NOT NULL THEN
            NEW.resolved_by := auth.uid();
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_incidents_guard_updates
    BEFORE UPDATE ON public.incidents
    FOR EACH ROW
    EXECUTE FUNCTION public.guard_incident_updates();

-- ----------------------------------------------------------------------------
-- 6. Validate citizen-only location_updates belong to an active incident
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.validate_citizen_location_update()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
DECLARE
    v_citizen_id UUID;
    v_status TEXT;
BEGIN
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

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_location_updates_validate_citizen
    BEFORE INSERT ON public.location_updates
    FOR EACH ROW
    EXECUTE FUNCTION public.validate_citizen_location_update();

-- ----------------------------------------------------------------------------
-- 7. Strict Safe Timer state machine: active -> expiry_pending -> triggered
--    Enforces 30-second authoritative server-time PIN cancellation window.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.enforce_safe_timer_transitions()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    IF NEW.id <> OLD.id OR NEW.citizen_id <> OLD.citizen_id THEN
        RAISE EXCEPTION 'Safe Timer ownership and ID are immutable';
    END IF;

    IF OLD.status IN ('cancelled', 'triggered') THEN
        RAISE EXCEPTION 'Safe Timer is already in terminal state %', OLD.status;
    END IF;

    IF OLD.status = 'active' THEN
        IF NEW.status = 'active' THEN
            -- Extension path
            IF NOW() >= OLD.expires_at THEN
                RAISE EXCEPTION 'Cannot extend Safe Timer after expires_at has passed';
            END IF;
            IF NEW.expires_at <= OLD.expires_at THEN
                RAISE EXCEPTION 'Extended expires_at must be later than current expires_at';
            END IF;
            IF NEW.extension_count <> OLD.extension_count + 1 THEN
                RAISE EXCEPTION 'extension_count must increment by 1 on extension';
            END IF;
            NEW.pin_window_expires_at := NULL;

        ELSIF NEW.status = 'expiry_pending' THEN
            IF NOW() < OLD.expires_at THEN
                RAISE EXCEPTION 'Safe Timer cannot enter expiry_pending before expires_at';
            END IF;
            -- Authoritative 30-second server-time PIN cancellation window
            NEW.pin_window_expires_at := NOW() + INTERVAL '30 seconds';

        ELSIF NEW.status = 'cancelled' THEN
            NEW.cancelled_at := COALESCE(NEW.cancelled_at, NOW());
            NEW.pin_window_expires_at := NULL;

        ELSIF NEW.status = 'triggered' THEN
            RAISE EXCEPTION 'Safe Timer cannot transition directly from active to triggered; must pass through expiry_pending';
        END IF;

    ELSIF OLD.status = 'expiry_pending' THEN
        IF NEW.status = 'cancelled' THEN
            IF NOW() > OLD.pin_window_expires_at THEN
                RAISE EXCEPTION 'Safe Timer 30-second PIN cancellation window has expired';
            END IF;
            NEW.cancelled_at := COALESCE(NEW.cancelled_at, NOW());

        ELSIF NEW.status = 'triggered' THEN
            IF NEW.trigger_reason IS NULL THEN
                RAISE EXCEPTION 'trigger_reason is required when triggering Safe Timer';
            END IF;
            IF NEW.trigger_reason <> 'incorrect_pin' AND NOW() < OLD.pin_window_expires_at THEN
                RAISE EXCEPTION 'Safe Timer 30-second PIN cancellation window has not elapsed yet';
            END IF;
            NEW.triggered_at := COALESCE(NEW.triggered_at, NOW());

        ELSE
            RAISE EXCEPTION 'Invalid Safe Timer transition from expiry_pending to %', NEW.status;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_safe_timers_enforce_state_machine
    BEFORE UPDATE ON public.safe_timers
    FOR EACH ROW
    EXECUTE FUNCTION public.enforce_safe_timer_transitions();

-- ----------------------------------------------------------------------------
-- 8. Server-side Safety PIN RPCs with atomic rate limiting (service_role only)
--    Max 5 consecutive failed attempts triggers a 5-minute lockout.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.set_safety_pin(
    p_user_id UUID,
    p_raw_pin TEXT
)
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions
AS $$
BEGIN
    IF p_raw_pin IS NULL OR p_raw_pin !~ '^[0-9]{4,6}$' THEN
        RAISE EXCEPTION 'Safety PIN must be 4 to 6 numeric digits'
            USING ERRCODE = 'check_violation';
    END IF;

    PERFORM set_config('app.allow_pin_update', 'true', TRUE);

    UPDATE public.profiles
    SET safety_pin_hash = crypt(p_raw_pin, gen_salt('bf', 10)),
        has_safety_pin = TRUE,
        pin_failed_attempts = 0,
        pin_locked_until = NULL,
        pin_updated_at = NOW()
    WHERE id = p_user_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Profile not found for user %', p_user_id;
    END IF;

    RETURN TRUE;
END;
$$;

CREATE OR REPLACE FUNCTION public.verify_safety_pin_checked(
    p_user_id UUID,
    p_raw_pin TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions
AS $$
DECLARE
    v_profile RECORD;
    v_is_match BOOLEAN;
    v_next_attempts INTEGER;
    v_locked_until TIMESTAMPTZ;
    v_max_attempts CONSTANT INTEGER := 5;
    v_lock_duration CONSTANT INTERVAL := INTERVAL '5 minutes';
BEGIN
    SELECT safety_pin_hash, pin_failed_attempts, pin_locked_until
    INTO v_profile
    FROM public.profiles
    WHERE id = p_user_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RETURN jsonb_build_object(
            'valid', FALSE,
            'rate_limited', FALSE,
            'pin_not_set', TRUE,
            'remaining_attempts', 0
        );
    END IF;

    IF v_profile.pin_locked_until IS NOT NULL AND v_profile.pin_locked_until > NOW() THEN
        RETURN jsonb_build_object(
            'valid', FALSE,
            'rate_limited', TRUE,
            'already_locked', TRUE,
            'locked_until', v_profile.pin_locked_until,
            'remaining_attempts', 0
        );
    END IF;

    IF v_profile.safety_pin_hash IS NULL THEN
        RETURN jsonb_build_object(
            'valid', FALSE,
            'rate_limited', FALSE,
            'already_locked', FALSE,
            'pin_not_set', TRUE,
            'remaining_attempts', v_max_attempts
        );
    END IF;

    v_is_match := (
        p_raw_pin IS NOT NULL
        AND p_raw_pin ~ '^[0-9]{4,6}$'
        AND v_profile.safety_pin_hash = crypt(p_raw_pin, v_profile.safety_pin_hash)
    );

    PERFORM set_config('app.allow_pin_update', 'true', TRUE);

    IF v_is_match THEN
        UPDATE public.profiles
        SET pin_failed_attempts = 0,
            pin_locked_until = NULL
        WHERE id = p_user_id;

        RETURN jsonb_build_object(
            'valid', TRUE,
            'rate_limited', FALSE,
            'already_locked', FALSE,
            'remaining_attempts', v_max_attempts
        );
    END IF;

    v_next_attempts := v_profile.pin_failed_attempts + 1;

    IF v_next_attempts >= v_max_attempts THEN
        v_locked_until := NOW() + v_lock_duration;
        UPDATE public.profiles
        SET pin_failed_attempts = 0,
            pin_locked_until = v_locked_until
        WHERE id = p_user_id;

        RETURN jsonb_build_object(
            'valid', FALSE,
            'rate_limited', TRUE,
            'already_locked', FALSE,
            'locked_until', v_locked_until,
            'remaining_attempts', 0
        );
    ELSE
        UPDATE public.profiles
        SET pin_failed_attempts = v_next_attempts,
            pin_locked_until = NULL
        WHERE id = p_user_id;

        RETURN jsonb_build_object(
            'valid', FALSE,
            'rate_limited', FALSE,
            'already_locked', FALSE,
            'remaining_attempts', v_max_attempts - v_next_attempts
        );
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION public.verify_safety_pin(
    p_user_id UUID,
    p_raw_pin TEXT
)
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions
AS $$
DECLARE
    v_result JSONB;
BEGIN
    v_result := public.verify_safety_pin_checked(p_user_id, p_raw_pin);
    RETURN COALESCE((v_result ->> 'valid')::BOOLEAN, FALSE);
END;
$$;

REVOKE ALL ON FUNCTION public.set_safety_pin(UUID, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.set_safety_pin(UUID, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.verify_safety_pin_checked(UUID, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.verify_safety_pin_checked(UUID, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.verify_safety_pin(UUID, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.verify_safety_pin(UUID, TEXT) TO service_role;

-- ----------------------------------------------------------------------------
-- 9. Post-acceptance Guardian summary RPC
--    Exposes ONLY citizen name, incident location, and necessary emergency info.
--    Never exposes avatar_url, phone_number, email, or emergency contacts.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.get_accepted_incident_summary(p_incident_id UUID)
RETURNS TABLE (
    incident_id UUID,
    citizen_name TEXT,
    emergency_notes TEXT,
    emergency_context TEXT,
    trigger_source TEXT,
    location_status TEXT,
    initial_latitude DOUBLE PRECISION,
    initial_longitude DOUBLE PRECISION,
    initial_accuracy_meters DOUBLE PRECISION,
    initial_location_recorded_at TIMESTAMPTZ,
    triggered_at TIMESTAMPTZ
)
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    IF auth.uid() IS NULL THEN
        RAISE EXCEPTION 'Authentication required';
    END IF;

    IF NOT public.is_accepted_guardian(p_incident_id) THEN
        RAISE EXCEPTION 'Access denied: Guardian has not accepted this incident';
    END IF;

    RETURN QUERY
    SELECT
        i.id,
        p.full_name,
        p.emergency_notes,
        i.emergency_context,
        i.trigger_source,
        i.location_status,
        i.initial_latitude,
        i.initial_longitude,
        i.initial_accuracy_meters,
        i.initial_location_recorded_at,
        i.triggered_at
    FROM public.incidents i
    JOIN public.profiles p ON p.id = i.citizen_id
    WHERE i.id = p_incident_id
      AND i.status = 'active';
END;
$$;

REVOKE ALL ON FUNCTION public.get_accepted_incident_summary(UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.get_accepted_incident_summary(UUID) TO authenticated;

-- ----------------------------------------------------------------------------
-- 10. Guardian assignment acceptance, rejection & withdrawal RPCs
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.respond_to_guardian_assignment(
    p_incident_id UUID,
    p_decision TEXT,
    p_rejection_reason TEXT DEFAULT NULL,
    p_acknowledge_concurrent BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_uid UUID := auth.uid();
    v_guardian RECORD;
    v_assignment RECORD;
    v_incident_status TEXT;
    v_concurrent_count INTEGER;
BEGIN
    IF v_uid IS NULL THEN
        RAISE EXCEPTION 'Authentication required';
    END IF;

    IF p_decision NOT IN ('accepted', 'rejected') THEN
        RAISE EXCEPTION 'Invalid decision %; expected accepted or rejected', p_decision;
    END IF;

    SELECT is_guardian_mode_enabled, guardian_availability
    INTO v_guardian
    FROM public.profiles
    WHERE id = v_uid;

    IF NOT FOUND OR v_guardian.is_guardian_mode_enabled = FALSE THEN
        RAISE EXCEPTION 'Guardian Mode must be enabled to respond to assignments';
    END IF;

    SELECT status INTO v_incident_status
    FROM public.incidents
    WHERE id = p_incident_id;

    IF NOT FOUND OR v_incident_status <> 'active' THEN
        RAISE EXCEPTION 'Incident is not active';
    END IF;

    SELECT * INTO v_assignment
    FROM public.guardian_assignments
    WHERE incident_id = p_incident_id
      AND guardian_id = v_uid
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'No assignment found for this guardian and incident';
    END IF;

    IF v_assignment.status <> 'notified' THEN
        RAISE EXCEPTION 'Assignment is already in status %', v_assignment.status;
    END IF;

    IF p_decision = 'accepted' THEN
        IF v_guardian.guardian_availability <> 'available' THEN
            RAISE EXCEPTION 'Guardian availability must be available to accept';
        END IF;

        SELECT COUNT(*)
        INTO v_concurrent_count
        FROM public.guardian_assignments ga
        JOIN public.incidents i ON i.id = ga.incident_id
        WHERE ga.guardian_id = v_uid
          AND ga.status = 'accepted'
          AND i.status = 'active'
          AND ga.incident_id <> p_incident_id;

        IF v_concurrent_count > 0 AND p_acknowledge_concurrent = FALSE THEN
            RETURN jsonb_build_object(
                'accepted', FALSE,
                'warning_required', TRUE,
                'concurrent_active_incidents', v_concurrent_count
            );
        END IF;

        UPDATE public.guardian_assignments
        SET status = 'accepted',
            accepted_with_concurrent_warning = (v_concurrent_count > 0),
            responded_at = NOW()
        WHERE id = v_assignment.id;

        INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
        VALUES (
            p_incident_id,
            v_uid,
            'guardian',
            'guardian_accepted',
            jsonb_build_object('accepted_with_concurrent_warning', (v_concurrent_count > 0))
        );

        RETURN jsonb_build_object(
            'accepted', TRUE,
            'warning_required', FALSE,
            'accepted_with_concurrent_warning', (v_concurrent_count > 0)
        );
    ELSE
        UPDATE public.guardian_assignments
        SET status = 'rejected',
            rejection_reason = NULLIF(btrim(p_rejection_reason), ''),
            responded_at = NOW()
        WHERE id = v_assignment.id;

        INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
        VALUES (
            p_incident_id,
            v_uid,
            'guardian',
            'guardian_rejected',
            jsonb_build_object('has_reason', (NULLIF(btrim(p_rejection_reason), '') IS NOT NULL))
        );

        RETURN jsonb_build_object('rejected', TRUE);
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION public.withdraw_from_guardian_assignment(
    p_incident_id UUID,
    p_withdrawal_reason TEXT DEFAULT NULL
)
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_uid UUID := auth.uid();
    v_assignment RECORD;
BEGIN
    IF v_uid IS NULL THEN
        RAISE EXCEPTION 'Authentication required';
    END IF;

    SELECT * INTO v_assignment
    FROM public.guardian_assignments
    WHERE incident_id = p_incident_id
      AND guardian_id = v_uid
    FOR UPDATE;

    IF NOT FOUND OR v_assignment.status <> 'accepted' THEN
        RAISE EXCEPTION 'Only an accepted assignment can be withdrawn';
    END IF;

    UPDATE public.guardian_assignments
    SET status = 'withdrawn',
        withdrawal_reason = NULLIF(btrim(p_withdrawal_reason), ''),
        withdrawn_at = NOW()
    WHERE id = v_assignment.id;

    INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
    VALUES (
        p_incident_id,
        v_uid,
        'guardian',
        'guardian_withdrawn',
        jsonb_build_object('has_reason', (NULLIF(btrim(p_withdrawal_reason), '') IS NOT NULL))
    );

    RETURN TRUE;
END;
$$;

REVOKE ALL ON FUNCTION public.respond_to_guardian_assignment(UUID, TEXT, TEXT, BOOLEAN) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.respond_to_guardian_assignment(UUID, TEXT, TEXT, BOOLEAN) TO authenticated;

REVOKE ALL ON FUNCTION public.withdraw_from_guardian_assignment(UUID, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.withdraw_from_guardian_assignment(UUID, TEXT) TO authenticated;

-- ----------------------------------------------------------------------------
-- 11. Emergency contact atomic priority reordering RPC
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.reorder_emergency_contacts(p_ordered_contact_ids UUID[])
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_uid UUID := auth.uid();
    v_existing_count INTEGER;
    v_matched_count INTEGER;
    v_idx INTEGER;
BEGIN
    IF v_uid IS NULL THEN
        RAISE EXCEPTION 'Authentication required';
    END IF;

    PERFORM 1 FROM public.profiles WHERE id = v_uid FOR UPDATE;

    SELECT COUNT(*) INTO v_existing_count
    FROM public.emergency_contacts
    WHERE user_id = v_uid;

    IF array_length(p_ordered_contact_ids, 1) IS DISTINCT FROM v_existing_count THEN
        RAISE EXCEPTION 'Ordered ID list must include all existing emergency contacts';
    END IF;

    SELECT COUNT(DISTINCT id) INTO v_matched_count
    FROM public.emergency_contacts
    WHERE user_id = v_uid
      AND id = ANY(p_ordered_contact_ids);

    IF v_matched_count <> v_existing_count THEN
        RAISE EXCEPTION 'Invalid or duplicate contact IDs provided';
    END IF;

    FOR v_idx IN 1..v_existing_count LOOP
        UPDATE public.emergency_contacts
        SET priority_order = v_idx
        WHERE id = p_ordered_contact_ids[v_idx]
          AND user_id = v_uid;
    END LOOP;

    RETURN TRUE;
END;
$$;

REVOKE ALL ON FUNCTION public.reorder_emergency_contacts(UUID[]) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.reorder_emergency_contacts(UUID[]) TO authenticated;

-- ----------------------------------------------------------------------------
-- 12. FCM push delivery receipt confirmation RPC (recipient device only)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.record_fcm_delivery_receipt(p_idempotency_key TEXT)
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_uid UUID := auth.uid();
BEGIN
    IF v_uid IS NULL THEN
        RAISE EXCEPTION 'Authentication required';
    END IF;

    UPDATE public.notification_deliveries
    SET status = 'delivered',
        delivered_at = COALESCE(delivered_at, NOW())
    WHERE idempotency_key = p_idempotency_key
      AND recipient_user_id = v_uid
      AND channel = 'fcm_push'
      AND status IN ('attempted', 'sent', 'delivered');

    RETURN FOUND;
END;
$$;

REVOKE ALL ON FUNCTION public.record_fcm_delivery_receipt(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.record_fcm_delivery_receipt(TEXT) TO authenticated;

-- ----------------------------------------------------------------------------
-- 13. Server-only 100m Guardian discovery helper (service_role only)
--     Excludes stale coordinates older than p_max_age_seconds (default 300s).
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.find_nearby_available_guardians(
    p_latitude DOUBLE PRECISION,
    p_longitude DOUBLE PRECISION,
    p_exclude_citizen_id UUID,
    p_radius_meters DOUBLE PRECISION DEFAULT 100,
    p_max_age_seconds INTEGER DEFAULT 300
)
RETURNS TABLE (
    guardian_id UUID,
    distance_meters DOUBLE PRECISION
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    WITH candidates AS (
        SELECT
            gdl.guardian_id,
            6371000.0 * 2.0 * ASIN(
                SQRT(
                    LEAST(
                        1.0,
                        POWER(SIN(RADIANS(gdl.latitude - p_latitude) / 2.0), 2)
                        + COS(RADIANS(p_latitude)) * COS(RADIANS(gdl.latitude))
                        * POWER(SIN(RADIANS(gdl.longitude - p_longitude) / 2.0), 2)
                    )
                )
            ) AS dist_m
        FROM public.guardian_discovery_locations gdl
        JOIN public.profiles p ON p.id = gdl.guardian_id
        WHERE gdl.guardian_id <> p_exclude_citizen_id
          AND p.is_guardian_mode_enabled = TRUE
          AND p.guardian_availability = 'available'
          AND gdl.recorded_at >= NOW() - make_interval(secs => p_max_age_seconds)
          AND gdl.updated_at >= NOW() - make_interval(secs => p_max_age_seconds)
    )
    SELECT guardian_id, dist_m AS distance_meters
    FROM candidates
    WHERE dist_m <= p_radius_meters
    ORDER BY dist_m ASC;
$$;

REVOKE ALL ON FUNCTION public.find_nearby_available_guardians(DOUBLE PRECISION, DOUBLE PRECISION, UUID, DOUBLE PRECISION, INTEGER) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.find_nearby_available_guardians(DOUBLE PRECISION, DOUBLE PRECISION, UUID, DOUBLE PRECISION, INTEGER) TO service_role;


-- ----------------------------------------------------------------------------
-- 14. Atomic Safe Timer start & extension RPCs (authoritative server clock)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.start_safe_timer(
    p_citizen_id UUID,
    p_duration_seconds INTEGER,
    p_latitude DOUBLE PRECISION DEFAULT NULL,
    p_longitude DOUBLE PRECISION DEFAULT NULL,
    p_accuracy_meters DOUBLE PRECISION DEFAULT NULL,
    p_recorded_at TIMESTAMPTZ DEFAULT NULL
)
RETURNS public.safe_timers
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_timer public.safe_timers;
    v_has_coords BOOLEAN := (p_latitude IS NOT NULL AND p_longitude IS NOT NULL);
BEGIN
    IF p_duration_seconds IS NULL OR p_duration_seconds <= 0 THEN
        RAISE EXCEPTION 'duration_seconds must be positive'
            USING ERRCODE = 'check_violation';
    END IF;

    INSERT INTO public.safe_timers (
        citizen_id,
        status,
        duration_seconds,
        expires_at,
        last_known_latitude,
        last_known_longitude,
        last_known_accuracy_meters,
        last_known_recorded_at
    )
    VALUES (
        p_citizen_id,
        'active',
        p_duration_seconds,
        NOW() + make_interval(secs => p_duration_seconds),
        CASE WHEN v_has_coords THEN p_latitude ELSE NULL END,
        CASE WHEN v_has_coords THEN p_longitude ELSE NULL END,
        CASE WHEN v_has_coords THEN p_accuracy_meters ELSE NULL END,
        CASE WHEN v_has_coords THEN COALESCE(p_recorded_at, NOW()) ELSE NULL END
    )
    RETURNING * INTO v_timer;

    RETURN v_timer;
END;
$$;

CREATE OR REPLACE FUNCTION public.extend_safe_timer(
    p_timer_id UUID,
    p_citizen_id UUID,
    p_extra_seconds INTEGER,
    p_latitude DOUBLE PRECISION DEFAULT NULL,
    p_longitude DOUBLE PRECISION DEFAULT NULL,
    p_accuracy_meters DOUBLE PRECISION DEFAULT NULL,
    p_recorded_at TIMESTAMPTZ DEFAULT NULL
)
RETURNS public.safe_timers
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_timer public.safe_timers;
    v_has_coords BOOLEAN := (p_latitude IS NOT NULL AND p_longitude IS NOT NULL);
BEGIN
    IF p_extra_seconds IS NULL OR p_extra_seconds <= 0 THEN
        RAISE EXCEPTION 'extra_seconds must be positive'
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT * INTO v_timer
    FROM public.safe_timers
    WHERE id = p_timer_id
      AND citizen_id = p_citizen_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Safe Timer not found';
    END IF;

    IF v_timer.status <> 'active' OR NOW() >= v_timer.expires_at THEN
        RAISE EXCEPTION 'Safe Timer cannot be extended once expired or in status %', v_timer.status;
    END IF;

    UPDATE public.safe_timers
    SET expires_at = v_timer.expires_at + make_interval(secs => p_extra_seconds),
        extension_count = v_timer.extension_count + 1,
        last_known_latitude = CASE WHEN v_has_coords THEN p_latitude ELSE v_timer.last_known_latitude END,
        last_known_longitude = CASE WHEN v_has_coords THEN p_longitude ELSE v_timer.last_known_longitude END,
        last_known_accuracy_meters = CASE WHEN v_has_coords THEN p_accuracy_meters ELSE v_timer.last_known_accuracy_meters END,
        last_known_recorded_at = CASE WHEN v_has_coords THEN COALESCE(p_recorded_at, NOW()) ELSE v_timer.last_known_recorded_at END
    WHERE id = v_timer.id
    RETURNING * INTO v_timer;

    RETURN v_timer;
END;
$$;

REVOKE ALL ON FUNCTION public.start_safe_timer(UUID, INTEGER, DOUBLE PRECISION, DOUBLE PRECISION, DOUBLE PRECISION, TIMESTAMPTZ) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.start_safe_timer(UUID, INTEGER, DOUBLE PRECISION, DOUBLE PRECISION, DOUBLE PRECISION, TIMESTAMPTZ) TO service_role;

REVOKE ALL ON FUNCTION public.extend_safe_timer(UUID, UUID, INTEGER, DOUBLE PRECISION, DOUBLE PRECISION, DOUBLE PRECISION, TIMESTAMPTZ) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.extend_safe_timer(UUID, UUID, INTEGER, DOUBLE PRECISION, DOUBLE PRECISION, DOUBLE PRECISION, TIMESTAMPTZ) TO service_role;

-- ----------------------------------------------------------------------------
-- 15. Monotonic notification delivery transitions & atomic SMS upsert RPC
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.enforce_notification_delivery_monotonic()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
DECLARE
    v_old_rank INTEGER;
    v_new_rank INTEGER;
BEGIN
    IF NEW.id <> OLD.id
       OR NEW.incident_id <> OLD.incident_id
       OR NEW.channel <> OLD.channel
       OR NEW.idempotency_key <> OLD.idempotency_key THEN
        RAISE EXCEPTION 'Notification delivery identity fields are immutable';
    END IF;

    v_old_rank := CASE OLD.status
        WHEN 'pending' THEN 0
        WHEN 'attempted' THEN 1
        WHEN 'sent' THEN 2
        WHEN 'failed' THEN 2
        WHEN 'delivered' THEN 3
    END;

    v_new_rank := CASE NEW.status
        WHEN 'pending' THEN 0
        WHEN 'attempted' THEN 1
        WHEN 'sent' THEN 2
        WHEN 'failed' THEN 2
        WHEN 'delivered' THEN 3
    END;

    IF OLD.status = 'failed' AND NEW.status <> 'failed' THEN
        RAISE EXCEPTION 'Failed notification delivery cannot transition to %', NEW.status;
    END IF;

    IF OLD.status = 'sent' AND NEW.status NOT IN ('sent', 'delivered') THEN
        RAISE EXCEPTION 'Sent notification delivery can only transition to delivered';
    END IF;

    IF OLD.status = 'delivered' AND NEW.status <> 'delivered' THEN
        RAISE EXCEPTION 'Delivered notification cannot regress to %', NEW.status;
    END IF;

    IF v_new_rank < v_old_rank THEN
        RAISE EXCEPTION 'Notification delivery status cannot regress from % to %', OLD.status, NEW.status;
    END IF;

    NEW.attempted_at := COALESCE(OLD.attempted_at, NEW.attempted_at);
    NEW.sent_at := COALESCE(OLD.sent_at, NEW.sent_at);
    NEW.delivered_at := COALESCE(OLD.delivered_at, NEW.delivered_at);
    NEW.attempt_count := GREATEST(OLD.attempt_count, NEW.attempt_count);

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_notification_deliveries_monotonic
    BEFORE UPDATE ON public.notification_deliveries
    FOR EACH ROW
    EXECUTE FUNCTION public.enforce_notification_delivery_monotonic();

CREATE OR REPLACE FUNCTION public.upsert_sms_delivery_status(
    p_incident_id UUID,
    p_emergency_contact_id UUID,
    p_status TEXT,
    p_attempted_at TIMESTAMPTZ DEFAULT NULL,
    p_sent_at TIMESTAMPTZ DEFAULT NULL,
    p_delivered_at TIMESTAMPTZ DEFAULT NULL,
    p_error_message TEXT DEFAULT NULL
)
RETURNS public.notification_deliveries
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_key TEXT := 'sms:' || p_incident_id::TEXT || ':' || p_emergency_contact_id::TEXT;
    v_row public.notification_deliveries;
    v_existing public.notification_deliveries;
    v_now TIMESTAMPTZ := NOW();
BEGIN
    IF p_status NOT IN ('attempted', 'sent', 'delivered', 'failed') THEN
        RAISE EXCEPTION 'Invalid SMS delivery status %', p_status;
    END IF;

    INSERT INTO public.notification_deliveries (
        incident_id,
        emergency_contact_id,
        channel,
        idempotency_key,
        status,
        attempt_count,
        attempted_at,
        sent_at,
        delivered_at,
        error_message
    )
    VALUES (
        p_incident_id,
        p_emergency_contact_id,
        'sms',
        v_key,
        p_status,
        1,
        COALESCE(p_attempted_at, v_now),
        CASE WHEN p_status IN ('sent', 'delivered') THEN COALESCE(p_sent_at, v_now) ELSE NULL END,
        CASE WHEN p_status = 'delivered' THEN COALESCE(p_delivered_at, v_now) ELSE NULL END,
        CASE WHEN p_status = 'failed' THEN p_error_message ELSE NULL END
    )
    ON CONFLICT (idempotency_key) DO NOTHING
    RETURNING * INTO v_row;

    IF FOUND THEN
        RETURN v_row;
    END IF;

    SELECT * INTO v_existing
    FROM public.notification_deliveries
    WHERE idempotency_key = v_key
    FOR UPDATE;

    -- Ignore duplicate or regressive updates idempotently
    IF (v_existing.status = 'delivered')
       OR (v_existing.status = 'failed')
       OR (v_existing.status = 'sent' AND p_status IN ('attempted', 'sent', 'failed'))
       OR (v_existing.status = 'attempted' AND p_status = 'attempted') THEN
        RETURN v_existing;
    END IF;

    UPDATE public.notification_deliveries
    SET status = p_status,
        attempt_count = GREATEST(v_existing.attempt_count, 1),
        attempted_at = COALESCE(v_existing.attempted_at, p_attempted_at, v_now),
        sent_at = CASE
            WHEN p_status IN ('sent', 'delivered') THEN COALESCE(v_existing.sent_at, p_sent_at, v_now)
            ELSE v_existing.sent_at
        END,
        delivered_at = CASE
            WHEN p_status = 'delivered' THEN COALESCE(v_existing.delivered_at, p_delivered_at, v_now)
            ELSE v_existing.delivered_at
        END,
        error_message = CASE
            WHEN p_status = 'failed' THEN p_error_message
            ELSE v_existing.error_message
        END
    WHERE id = v_existing.id
    RETURNING * INTO v_row;

    RETURN v_row;
END;
$$;

REVOKE ALL ON FUNCTION public.upsert_sms_delivery_status(UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TIMESTAMPTZ, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.upsert_sms_delivery_status(UUID, UUID, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TIMESTAMPTZ, TEXT) TO service_role;

-- ----------------------------------------------------------------------------
-- 16. Audited Admin RPCs (close active incident & active-incident emergency contacts)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.admin_close_incident(
    p_incident_id UUID,
    p_next_status TEXT,
    p_resolution_note TEXT DEFAULT NULL,
    p_admin_user_id UUID DEFAULT NULL
)
RETURNS public.incidents
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor UUID := COALESCE(auth.uid(), p_admin_user_id);
    v_is_admin BOOLEAN;
    v_incident public.incidents;
BEGIN
    IF auth.uid() IS NOT NULL AND p_admin_user_id IS NOT NULL AND p_admin_user_id <> auth.uid() THEN
        RAISE EXCEPTION 'Cannot impersonate another administrator';
    END IF;

    SELECT EXISTS (
        SELECT 1 FROM public.admin_users au
        WHERE au.user_id = v_actor AND au.is_active = TRUE
    ) INTO v_is_admin;

    IF NOT COALESCE(v_is_admin, FALSE) THEN
        RAISE EXCEPTION 'Forbidden: active administrator account required';
    END IF;

    IF p_next_status NOT IN ('resolved', 'cancelled') THEN
        RAISE EXCEPTION 'Admin incident closure status must be resolved or cancelled';
    END IF;

    SELECT * INTO v_incident
    FROM public.incidents
    WHERE id = p_incident_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Incident not found';
    END IF;

    IF v_incident.status <> 'active' THEN
        RAISE EXCEPTION 'Incident is already closed with status %', v_incident.status;
    END IF;

    UPDATE public.incidents
    SET status = p_next_status,
        resolved_by = v_actor,
        resolved_at = NOW(),
        resolution_note = NULLIF(btrim(p_resolution_note), '')
    WHERE id = p_incident_id
    RETURNING * INTO v_incident;

    INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
    VALUES (
        p_incident_id,
        v_actor,
        'admin',
        CASE WHEN p_next_status = 'resolved' THEN 'incident_resolved' ELSE 'incident_cancelled' END,
        jsonb_build_object('has_resolution_note', (NULLIF(btrim(p_resolution_note), '') IS NOT NULL))
    );

    RETURN v_incident;
END;
$$;

CREATE OR REPLACE FUNCTION public.admin_get_active_incident_emergency_contacts(
    p_incident_id UUID,
    p_admin_user_id UUID DEFAULT NULL
)
RETURNS TABLE (
    id UUID,
    name TEXT,
    phone_number TEXT,
    relationship TEXT,
    priority_order SMALLINT,
    notify_via_sms BOOLEAN,
    notify_via_push BOOLEAN
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor UUID := COALESCE(auth.uid(), p_admin_user_id);
    v_is_admin BOOLEAN;
    v_incident RECORD;
    v_contact_count INTEGER;
BEGIN
    IF auth.uid() IS NOT NULL AND p_admin_user_id IS NOT NULL AND p_admin_user_id <> auth.uid() THEN
        RAISE EXCEPTION 'Cannot impersonate another administrator';
    END IF;

    SELECT EXISTS (
        SELECT 1 FROM public.admin_users au
        WHERE au.user_id = v_actor AND au.is_active = TRUE
    ) INTO v_is_admin;

    IF NOT COALESCE(v_is_admin, FALSE) THEN
        RAISE EXCEPTION 'Forbidden: active administrator account required';
    END IF;

    SELECT i.id, i.citizen_id, i.status
    INTO v_incident
    FROM public.incidents i
    WHERE i.id = p_incident_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Incident not found';
    END IF;

    IF v_incident.status <> 'active' THEN
        RAISE EXCEPTION 'Emergency contacts may only be accessed while the incident is active';
    END IF;

    SELECT COUNT(*) INTO v_contact_count
    FROM public.emergency_contacts ec
    WHERE ec.user_id = v_incident.citizen_id;

    INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
    VALUES (
        p_incident_id,
        v_actor,
        'admin',
        'admin_emergency_contacts_accessed',
        jsonb_build_object('contact_count', v_contact_count)
    );

    RETURN QUERY
    SELECT
        ec.id,
        ec.name,
        ec.phone_number,
        ec.relationship,
        ec.priority_order,
        ec.notify_via_sms,
        ec.notify_via_push
    FROM public.emergency_contacts ec
    WHERE ec.user_id = v_incident.citizen_id
    ORDER BY ec.priority_order ASC;
END;
$$;

REVOKE ALL ON FUNCTION public.admin_close_incident(UUID, TEXT, TEXT, UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.admin_close_incident(UUID, TEXT, TEXT, UUID) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.admin_get_active_incident_emergency_contacts(UUID, UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.admin_get_active_incident_emergency_contacts(UUID, UUID) TO authenticated, service_role;
