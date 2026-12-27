-- ============================================================================
-- SafeMesh V1 — Migration 005: Safe Timer Incident Ownership, Durable Conflict
--                               Disposition & Conflict-Safe Recovery
-- ============================================================================
-- 1. Establishes a verifiable 1:1, same-citizen ownership link
--    (incidents.safe_timer_id) between a Safe Timer and the SOS incident it
--    triggered.
-- 2. Persists a durable conflict disposition (conflict_incident_id,
--    conflict_recorded_at) on safe_timers when an unrelated active incident
--    already exists, preventing delayed duplicate SOS creation after the
--    unrelated incident is later resolved or cancelled.

-- ----------------------------------------------------------------------------
-- 1. Durable conflict disposition columns & constraints on safe_timers
-- ----------------------------------------------------------------------------
ALTER TABLE public.safe_timers
    ADD COLUMN IF NOT EXISTS conflict_incident_id UUID
        REFERENCES public.incidents(id) ON DELETE RESTRICT,
    ADD COLUMN IF NOT EXISTS conflict_recorded_at TIMESTAMPTZ;

ALTER TABLE public.safe_timers
    DROP CONSTRAINT IF EXISTS chk_safe_timers_conflict_pair,
    ADD CONSTRAINT chk_safe_timers_conflict_pair CHECK (
        (conflict_incident_id IS NULL AND conflict_recorded_at IS NULL)
        OR (conflict_incident_id IS NOT NULL AND conflict_recorded_at IS NOT NULL)
    );

ALTER TABLE public.safe_timers
    DROP CONSTRAINT IF EXISTS chk_safe_timers_no_both_incident_and_conflict,
    ADD CONSTRAINT chk_safe_timers_no_both_incident_and_conflict CHECK (
        NOT (incident_id IS NOT NULL AND conflict_incident_id IS NOT NULL)
    );

ALTER TABLE public.safe_timers
    DROP CONSTRAINT IF EXISTS chk_safe_timers_conflict_only_when_triggered,
    ADD CONSTRAINT chk_safe_timers_conflict_only_when_triggered CHECK (
        conflict_incident_id IS NULL OR status = 'triggered'
    );

-- Composite unique key enables database-enforced same-citizen FK from incidents
ALTER TABLE public.safe_timers
    DROP CONSTRAINT IF EXISTS uq_safe_timers_id_citizen,
    ADD CONSTRAINT uq_safe_timers_id_citizen UNIQUE (id, citizen_id);

CREATE INDEX IF NOT EXISTS idx_safe_timers_broken_triggered
    ON public.safe_timers (citizen_id, created_at ASC)
    WHERE status = 'triggered' AND incident_id IS NULL AND conflict_incident_id IS NULL;

-- ----------------------------------------------------------------------------
-- 2. Verifiable same-citizen safe_timer_id relationship on incidents
-- ----------------------------------------------------------------------------
ALTER TABLE public.incidents
    ADD COLUMN IF NOT EXISTS safe_timer_id UUID UNIQUE
        REFERENCES public.safe_timers(id) ON DELETE RESTRICT;

ALTER TABLE public.incidents
    DROP CONSTRAINT IF EXISTS fk_incidents_safe_timer_same_citizen,
    ADD CONSTRAINT fk_incidents_safe_timer_same_citizen
        FOREIGN KEY (safe_timer_id, citizen_id)
        REFERENCES public.safe_timers(id, citizen_id)
        ON DELETE RESTRICT;

ALTER TABLE public.incidents
    DROP CONSTRAINT IF EXISTS chk_incidents_safe_timer_source,
    ADD CONSTRAINT chk_incidents_safe_timer_source
        CHECK (safe_timer_id IS NULL OR trigger_source = 'safe_timer');

-- Explicit trigger-level ownership guard in addition to composite FK
CREATE OR REPLACE FUNCTION public.validate_incident_safe_timer_ownership()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
DECLARE
    v_timer_citizen_id UUID;
BEGIN
    IF NEW.safe_timer_id IS NOT NULL THEN
        IF NEW.trigger_source <> 'safe_timer' THEN
            RAISE EXCEPTION 'Only safe_timer incidents may reference safe_timer_id';
        END IF;

        SELECT citizen_id INTO v_timer_citizen_id
        FROM public.safe_timers
        WHERE id = NEW.safe_timer_id;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Safe Timer % not found', NEW.safe_timer_id;
        END IF;

        IF v_timer_citizen_id <> NEW.citizen_id THEN
            RAISE EXCEPTION 'Incident citizen_id (%) does not match Safe Timer owner (%)', NEW.citizen_id, v_timer_citizen_id;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_incidents_validate_safe_timer_owner ON public.incidents;
CREATE TRIGGER trg_incidents_validate_safe_timer_owner
    BEFORE INSERT OR UPDATE OF safe_timer_id, citizen_id, trigger_source ON public.incidents
    FOR EACH ROW
    EXECUTE FUNCTION public.validate_incident_safe_timer_ownership();

-- Protect safe_timer_id against reassignment once linked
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

    IF OLD.safe_timer_id IS NOT NULL AND NEW.safe_timer_id IS DISTINCT FROM OLD.safe_timer_id THEN
        RAISE EXCEPTION 'Incident safe_timer_id cannot be reassigned';
    END IF;

    IF NEW.safe_timer_id IS NOT NULL AND NEW.trigger_source <> 'safe_timer' THEN
        RAISE EXCEPTION 'Only safe_timer incidents may reference safe_timer_id';
    END IF;

    IF OLD.status <> 'active' AND NEW.status <> OLD.status THEN
        RAISE EXCEPTION 'Closed incident status (%) cannot be changed', OLD.status;
    END IF;

    IF OLD.status = 'active' AND NEW.status IS DISTINCT FROM OLD.status THEN
        IF NEW.status NOT IN ('resolved', 'cancelled') THEN
            RAISE EXCEPTION 'Active incident can only transition to resolved or cancelled';
        END IF;
        NEW.resolved_at := COALESCE(NEW.resolved_at, NOW());
        IF auth.uid() IS NOT NULL THEN
            NEW.resolved_by := auth.uid();
        END IF;
    ELSIF OLD.status = 'active' AND NEW.status = 'active' THEN
        IF NOT (
            OLD.safe_timer_id IS NULL
            AND NEW.safe_timer_id IS NOT NULL
            AND OLD.trigger_source = 'safe_timer'
        ) THEN
            RAISE EXCEPTION 'Active incident can only transition to resolved or cancelled';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

-- ----------------------------------------------------------------------------
-- 3. Update Safe Timer state-machine trigger:
--    - Transitioning expiry_pending -> triggered MUST either link a proven
--      safe_timer incident (incident_id) OR record a durable conflict_incident_id
--      pointing to an unrelated active incident for the same citizen.
--    - Once incident_id or conflict_incident_id is set, it is immutable.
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

    IF OLD.status = 'cancelled' THEN
        RAISE EXCEPTION 'Safe Timer is already in terminal state cancelled';
    END IF;

    IF OLD.status = 'triggered' THEN
        IF NEW.status <> 'triggered' THEN
            RAISE EXCEPTION 'Safe Timer is already in terminal state triggered';
        END IF;

        IF NEW.duration_seconds <> OLD.duration_seconds
           OR NEW.extension_count <> OLD.extension_count
           OR NEW.expires_at <> OLD.expires_at
           OR NEW.pin_window_expires_at IS DISTINCT FROM OLD.pin_window_expires_at
           OR NEW.trigger_reason IS DISTINCT FROM OLD.trigger_reason
           OR NEW.triggered_at IS DISTINCT FROM OLD.triggered_at
           OR NEW.cancelled_at IS DISTINCT FROM OLD.cancelled_at THEN
            RAISE EXCEPTION 'Triggered Safe Timer fields are immutable';
        END IF;

        IF OLD.incident_id IS NOT NULL AND (
            NEW.incident_id IS DISTINCT FROM OLD.incident_id
            OR NEW.conflict_incident_id IS NOT NULL
        ) THEN
            RAISE EXCEPTION 'Triggered Safe Timer incident_id cannot be reassigned';
        END IF;

        IF OLD.conflict_incident_id IS NOT NULL AND (
            NEW.conflict_incident_id IS DISTINCT FROM OLD.conflict_incident_id
            OR NEW.conflict_recorded_at IS DISTINCT FROM OLD.conflict_recorded_at
            OR NEW.incident_id IS NOT NULL
        ) THEN
            RAISE EXCEPTION 'Triggered Safe Timer conflict disposition cannot be modified';
        END IF;

        IF OLD.incident_id IS NULL AND OLD.conflict_incident_id IS NULL THEN
            IF NEW.incident_id IS NULL AND NEW.conflict_incident_id IS NULL THEN
                RAISE EXCEPTION 'Triggered Safe Timer requires either incident_id or conflict_incident_id';
            END IF;

            IF NEW.incident_id IS NOT NULL THEN
                IF NOT EXISTS (
                    SELECT 1
                    FROM public.incidents i
                    WHERE i.id = NEW.incident_id
                      AND i.citizen_id = OLD.citizen_id
                      AND i.trigger_source = 'safe_timer'
                      AND i.safe_timer_id = OLD.id
                ) THEN
                    RAISE EXCEPTION 'Linked incident % does not belong to Safe Timer %', NEW.incident_id, OLD.id;
                END IF;
            END IF;

            IF NEW.conflict_incident_id IS NOT NULL THEN
                IF NOT EXISTS (
                    SELECT 1
                    FROM public.incidents i
                    WHERE i.id = NEW.conflict_incident_id
                      AND i.citizen_id = OLD.citizen_id
                      AND i.status = 'active'
                      AND (i.safe_timer_id IS NULL OR i.safe_timer_id <> OLD.id)
                ) THEN
                    RAISE EXCEPTION 'Conflict incident % must be an unrelated active incident for citizen %', NEW.conflict_incident_id, OLD.citizen_id;
                END IF;
                NEW.conflict_recorded_at := COALESCE(NEW.conflict_recorded_at, NOW());
            END IF;
        END IF;

        RETURN NEW;
    END IF;

    IF OLD.status = 'active' THEN
        IF NEW.conflict_incident_id IS NOT NULL OR NEW.conflict_recorded_at IS NOT NULL THEN
            RAISE EXCEPTION 'Conflict disposition cannot be set while timer is active';
        END IF;

        IF NEW.status = 'active' THEN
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
            IF NEW.conflict_incident_id IS NOT NULL OR NEW.conflict_recorded_at IS NOT NULL THEN
                RAISE EXCEPTION 'Conflict disposition cannot be set on cancellation';
            END IF;
            NEW.cancelled_at := COALESCE(NEW.cancelled_at, NOW());

        ELSIF NEW.status = 'triggered' THEN
            IF NEW.trigger_reason IS NULL THEN
                RAISE EXCEPTION 'trigger_reason is required when triggering Safe Timer';
            END IF;
            IF NEW.trigger_reason <> 'incorrect_pin' AND NOW() < OLD.pin_window_expires_at THEN
                RAISE EXCEPTION 'Safe Timer 30-second PIN cancellation window has not elapsed yet';
            END IF;

            IF NEW.incident_id IS NOT NULL AND NEW.conflict_incident_id IS NOT NULL THEN
                RAISE EXCEPTION 'Safe Timer cannot set both incident_id and conflict_incident_id';
            END IF;

            IF NEW.incident_id IS NOT NULL THEN
                IF NOT EXISTS (
                    SELECT 1
                    FROM public.incidents i
                    WHERE i.id = NEW.incident_id
                      AND i.citizen_id = OLD.citizen_id
                      AND i.trigger_source = 'safe_timer'
                      AND i.safe_timer_id = OLD.id
                ) THEN
                    RAISE EXCEPTION 'Linked incident % does not belong to Safe Timer %', NEW.incident_id, OLD.id;
                END IF;
            ELSIF NEW.conflict_incident_id IS NOT NULL THEN
                IF NOT EXISTS (
                    SELECT 1
                    FROM public.incidents i
                    WHERE i.id = NEW.conflict_incident_id
                      AND i.citizen_id = OLD.citizen_id
                      AND i.status = 'active'
                      AND (i.safe_timer_id IS NULL OR i.safe_timer_id <> OLD.id)
                ) THEN
                    RAISE EXCEPTION 'Conflict incident % must be an unrelated active incident for citizen %', NEW.conflict_incident_id, OLD.citizen_id;
                END IF;
                NEW.conflict_recorded_at := COALESCE(NEW.conflict_recorded_at, NOW());
            ELSE
                RAISE EXCEPTION 'incident_id or conflict_incident_id must be recorded atomically when triggering Safe Timer';
            END IF;

            NEW.triggered_at := COALESCE(NEW.triggered_at, NOW());

        ELSE
            RAISE EXCEPTION 'Invalid Safe Timer transition from expiry_pending to %', NEW.status;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

-- ----------------------------------------------------------------------------
-- 4. Update trigger_safe_timer_atomic() with durable conflict persistence
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.trigger_safe_timer_atomic(
    p_timer_id UUID,
    p_citizen_id UUID DEFAULT NULL,
    p_trigger_reason TEXT DEFAULT 'pin_window_timeout',
    p_is_backup_tick BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_timer public.safe_timers;
    v_incident public.incidents;
    v_unrelated_active public.incidents;
    v_conflict_inc public.incidents;
    v_incident_created BOOLEAN := FALSE;
    v_recovered BOOLEAN := FALSE;
    v_conflict_is_active BOOLEAN := FALSE;
    v_loc_status TEXT;
    v_actor_role TEXT;
    v_notified_guardian_count INTEGER := 0;
    v_queued_push_count INTEGER := 0;
    v_inserted_push_count INTEGER := 0;
    v_guardian_ids UUID[];
    v_fixed_radius CONSTANT DOUBLE PRECISION := 100;
    v_max_loc_age_sec CONSTANT INTEGER := 300;
BEGIN
    IF p_trigger_reason NOT IN ('pin_window_timeout', 'incorrect_pin', 'server_backup_expiry') THEN
        RAISE EXCEPTION 'Invalid Safe Timer trigger_reason %', p_trigger_reason
            USING ERRCODE = 'check_violation';
    END IF;

    IF p_is_backup_tick THEN
        IF p_trigger_reason <> 'server_backup_expiry' THEN
            RAISE EXCEPTION 'Backup tick must use server_backup_expiry trigger_reason';
        END IF;
        IF auth.uid() IS NOT NULL THEN
            RAISE EXCEPTION 'Forbidden: backup tick is server-only'
                USING ERRCODE = 'insufficient_privilege';
        END IF;
    ELSE
        IF p_citizen_id IS NULL THEN
            RAISE EXCEPTION 'p_citizen_id is required';
        END IF;
        IF auth.uid() IS NOT NULL AND auth.uid() <> p_citizen_id THEN
            RAISE EXCEPTION 'Forbidden: cannot operate another user''s Safe Timer'
                USING ERRCODE = 'insufficient_privilege';
        END IF;
    END IF;

    SELECT *
    INTO v_timer
    FROM public.safe_timers
    WHERE id = p_timer_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Safe Timer not found'
            USING ERRCODE = 'no_data_found';
    END IF;

    IF NOT p_is_backup_tick AND v_timer.citizen_id <> p_citizen_id THEN
        RAISE EXCEPTION 'Forbidden: Safe Timer does not belong to user'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    IF v_timer.status = 'cancelled' THEN
        RETURN jsonb_build_object(
            'outcome', 'already_cancelled',
            'triggered', FALSE,
            'duplicate_prevented', FALSE,
            'incident_created', FALSE,
            'recovered', FALSE,
            'active_incident_conflict', FALSE,
            'historical_incident_conflict', FALSE,
            'server_now', NOW(),
            'timer', to_jsonb(v_timer),
            'incident', NULL
        );
    END IF;

    IF v_timer.status = 'active' THEN
        IF NOW() < v_timer.expires_at THEN
            RETURN jsonb_build_object(
                'outcome', 'not_expired_yet',
                'triggered', FALSE,
                'entered_expiry_pending', FALSE,
                'duplicate_prevented', FALSE,
                'incident_created', FALSE,
                'recovered', FALSE,
                'active_incident_conflict', FALSE,
                'historical_incident_conflict', FALSE,
                'server_now', NOW(),
                'timer', to_jsonb(v_timer),
                'incident', NULL
            );
        END IF;

        UPDATE public.safe_timers
        SET status = 'expiry_pending'
        WHERE id = v_timer.id
        RETURNING * INTO v_timer;

        RETURN jsonb_build_object(
            'outcome', 'entered_expiry_pending',
            'triggered', FALSE,
            'entered_expiry_pending', TRUE,
            'duplicate_prevented', FALSE,
            'incident_created', FALSE,
            'recovered', FALSE,
            'active_incident_conflict', FALSE,
            'historical_incident_conflict', FALSE,
            'server_now', NOW(),
            'timer', to_jsonb(v_timer),
            'incident', NULL
        );
    END IF;

    -- Already triggered and linked to its own incident
    IF v_timer.status = 'triggered' AND v_timer.incident_id IS NOT NULL THEN
        SELECT *
        INTO v_incident
        FROM public.incidents
        WHERE id = v_timer.incident_id;

        RETURN jsonb_build_object(
            'outcome', 'already_triggered',
            'triggered', TRUE,
            'duplicate_prevented', TRUE,
            'incident_created', FALSE,
            'recovered', FALSE,
            'active_incident_conflict', FALSE,
            'historical_incident_conflict', FALSE,
            'server_now', NOW(),
            'timer', to_jsonb(v_timer),
            'incident', to_jsonb(v_incident)
        );
    END IF;

    -- Durable conflict already recorded: NEVER create a delayed incident later
    IF v_timer.status = 'triggered' AND v_timer.conflict_incident_id IS NOT NULL THEN
        SELECT *
        INTO v_conflict_inc
        FROM public.incidents
        WHERE id = v_timer.conflict_incident_id;

        v_conflict_is_active := (v_conflict_inc.status = 'active');

        RETURN jsonb_build_object(
            'outcome', 'already_recorded_conflict',
            'triggered', TRUE,
            'duplicate_prevented', TRUE,
            'incident_created', FALSE,
            'recovered', FALSE,
            'active_incident_conflict', v_conflict_is_active,
            'historical_incident_conflict', (NOT v_conflict_is_active),
            'conflicting_incident_id', v_conflict_inc.id,
            'conflicting_incident_status', v_conflict_inc.status,
            'conflict_recorded_at', v_timer.conflict_recorded_at,
            'notified_guardian_count', 0,
            'queued_push_count', 0,
            'server_now', NOW(),
            'timer', to_jsonb(v_timer),
            'incident', NULL
        );
    END IF;

    IF v_timer.status = 'expiry_pending' THEN
        IF p_trigger_reason <> 'incorrect_pin' AND NOW() < v_timer.pin_window_expires_at THEN
            RETURN jsonb_build_object(
                'outcome', 'pin_window_active',
                'triggered', FALSE,
                'duplicate_prevented', FALSE,
                'incident_created', FALSE,
                'recovered', FALSE,
                'active_incident_conflict', FALSE,
                'historical_incident_conflict', FALSE,
                'server_now', NOW(),
                'timer', to_jsonb(v_timer),
                'incident', NULL
            );
        END IF;
    END IF;

    v_recovered := (
        v_timer.status = 'triggered'
        AND v_timer.incident_id IS NULL
        AND v_timer.conflict_incident_id IS NULL
    );
    v_actor_role := CASE
        WHEN p_trigger_reason = 'incorrect_pin' AND NOT p_is_backup_tick THEN 'citizen'
        ELSE 'system'
    END;

    -- Step A1: Retrieve ONLY an incident proven to belong to this specific timer
    SELECT *
    INTO v_incident
    FROM public.incidents
    WHERE safe_timer_id = v_timer.id
    FOR UPDATE;

    -- Step A2: Legacy provenance fallback (safe_timer incident referencing timer_id in incident_events)
    IF NOT FOUND THEN
        SELECT i.*
        INTO v_incident
        FROM public.incidents i
        WHERE i.citizen_id = v_timer.citizen_id
          AND i.safe_timer_id IS NULL
          AND i.trigger_source = 'safe_timer'
          AND EXISTS (
              SELECT 1
              FROM public.incident_events ie
              WHERE ie.incident_id = i.id
                AND ie.event_type IN ('incident_triggered', 'safe_timer_expired')
                AND ie.metadata ->> 'timer_id' = v_timer.id::TEXT
          )
        ORDER BY i.triggered_at DESC
        LIMIT 1
        FOR UPDATE;

        IF FOUND THEN
            UPDATE public.incidents
            SET safe_timer_id = v_timer.id
            WHERE id = v_incident.id
            RETURNING * INTO v_incident;
        END IF;
    END IF;

    -- Step B: If no proven incident exists, check for an unrelated active incident
    IF v_incident.id IS NULL THEN
        SELECT *
        INTO v_unrelated_active
        FROM public.incidents
        WHERE citizen_id = v_timer.citizen_id
          AND status = 'active'
        FOR UPDATE;

        IF FOUND THEN
            -- Persist durable conflict disposition; never link unrelated incident to incident_id
            UPDATE public.safe_timers
            SET status = 'triggered',
                trigger_reason = COALESCE(v_timer.trigger_reason, p_trigger_reason),
                triggered_at = COALESCE(v_timer.triggered_at, NOW()),
                incident_id = NULL,
                conflict_incident_id = v_unrelated_active.id,
                conflict_recorded_at = NOW()
            WHERE id = v_timer.id
            RETURNING * INTO v_timer;

            RETURN jsonb_build_object(
                'outcome', 'active_incident_conflict',
                'triggered', TRUE,
                'duplicate_prevented', TRUE,
                'incident_created', FALSE,
                'recovered', FALSE,
                'active_incident_conflict', TRUE,
                'historical_incident_conflict', FALSE,
                'conflicting_incident_id', v_unrelated_active.id,
                'conflicting_incident_status', v_unrelated_active.status,
                'conflict_recorded_at', v_timer.conflict_recorded_at,
                'notified_guardian_count', 0,
                'queued_push_count', 0,
                'server_now', NOW(),
                'timer', to_jsonb(v_timer),
                'incident', NULL
            );
        END IF;

        -- Step C: Create new SOS incident owned by this timer
        IF v_timer.last_known_latitude IS NOT NULL
           AND v_timer.last_known_longitude IS NOT NULL
           AND v_timer.last_known_recorded_at IS NOT NULL THEN
            v_loc_status := 'last_known';
        ELSE
            v_loc_status := 'unavailable';
        END IF;

        INSERT INTO public.incidents (
            citizen_id,
            status,
            trigger_source,
            safe_timer_id,
            location_status,
            initial_latitude,
            initial_longitude,
            initial_accuracy_meters,
            initial_location_recorded_at
        )
        VALUES (
            v_timer.citizen_id,
            'active',
            'safe_timer',
            v_timer.id,
            v_loc_status,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_latitude ELSE NULL END,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_longitude ELSE NULL END,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_accuracy_meters ELSE NULL END,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_recorded_at ELSE NULL END
        )
        ON CONFLICT (citizen_id) WHERE status = 'active' DO NOTHING
        RETURNING * INTO v_incident;

        IF NOT FOUND THEN
            -- Concurrent unrelated active incident won uq_incidents_one_active_per_citizen
            SELECT *
            INTO v_unrelated_active
            FROM public.incidents
            WHERE citizen_id = v_timer.citizen_id
              AND status = 'active';

            UPDATE public.safe_timers
            SET status = 'triggered',
                trigger_reason = COALESCE(v_timer.trigger_reason, p_trigger_reason),
                triggered_at = COALESCE(v_timer.triggered_at, NOW()),
                incident_id = NULL,
                conflict_incident_id = v_unrelated_active.id,
                conflict_recorded_at = NOW()
            WHERE id = v_timer.id
            RETURNING * INTO v_timer;

            RETURN jsonb_build_object(
                'outcome', 'active_incident_conflict',
                'triggered', TRUE,
                'duplicate_prevented', TRUE,
                'incident_created', FALSE,
                'recovered', FALSE,
                'active_incident_conflict', TRUE,
                'historical_incident_conflict', FALSE,
                'conflicting_incident_id', v_unrelated_active.id,
                'conflicting_incident_status', v_unrelated_active.status,
                'conflict_recorded_at', v_timer.conflict_recorded_at,
                'notified_guardian_count', 0,
                'queued_push_count', 0,
                'server_now', NOW(),
                'timer', to_jsonb(v_timer),
                'incident', NULL
            );
        END IF;

        v_incident_created := TRUE;

        INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
        VALUES (
            v_incident.id,
            v_timer.citizen_id,
            v_actor_role,
            'incident_triggered',
            jsonb_build_object(
                'trigger_source', 'safe_timer',
                'location_status', v_loc_status,
                'timer_id', v_timer.id,
                'extension_count', v_timer.extension_count,
                'trigger_reason', COALESCE(v_timer.trigger_reason, p_trigger_reason),
                'recovered_from_missing_incident', v_recovered
            )
        );

        IF v_loc_status = 'last_known' THEN
            INSERT INTO public.location_updates (
                incident_id,
                citizen_id,
                location_source,
                latitude,
                longitude,
                accuracy_meters,
                recorded_at
            )
            VALUES (
                v_incident.id,
                v_timer.citizen_id,
                'last_known',
                v_timer.last_known_latitude,
                v_timer.last_known_longitude,
                v_timer.last_known_accuracy_meters,
                v_timer.last_known_recorded_at
            );

            WITH nearby AS (
                SELECT g.guardian_id, g.distance_meters
                FROM public.find_nearby_available_guardians(
                    v_timer.last_known_latitude,
                    v_timer.last_known_longitude,
                    v_timer.citizen_id,
                    v_fixed_radius,
                    v_max_loc_age_sec
                ) g
            ),
            inserted_assignments AS (
                INSERT INTO public.guardian_assignments (
                    incident_id,
                    guardian_id,
                    status,
                    distance_meters
                )
                SELECT v_incident.id, n.guardian_id, 'notified', n.distance_meters
                FROM nearby n
                ON CONFLICT (incident_id, guardian_id) DO NOTHING
                RETURNING guardian_id
            )
            SELECT COUNT(*), COALESCE(ARRAY_AGG(guardian_id), ARRAY[]::UUID[])
            INTO v_notified_guardian_count, v_guardian_ids
            FROM inserted_assignments;

            IF v_notified_guardian_count > 0 THEN
                WITH inserted_guardian_pushes AS (
                    INSERT INTO public.notification_deliveries (
                        incident_id,
                        recipient_user_id,
                        device_id,
                        channel,
                        idempotency_key,
                        status
                    )
                    SELECT
                        v_incident.id,
                        d.user_id,
                        d.id,
                        'fcm_push',
                        'fcm_push:' || v_incident.id::TEXT || ':' || d.id::TEXT,
                        'pending'
                    FROM public.devices d
                    WHERE d.user_id = ANY(v_guardian_ids)
                      AND d.is_active = TRUE
                    ON CONFLICT (idempotency_key) DO NOTHING
                    RETURNING id
                )
                SELECT COUNT(*) INTO v_inserted_push_count FROM inserted_guardian_pushes;

                v_queued_push_count := v_queued_push_count + v_inserted_push_count;

                INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
                VALUES (
                    v_incident.id,
                    NULL,
                    'system',
                    'guardian_notified',
                    jsonb_build_object(
                        'notified_guardian_count', v_notified_guardian_count,
                        'radius_meters', v_fixed_radius
                    )
                );
            END IF;
        END IF;

        WITH inserted_contact_pushes AS (
            INSERT INTO public.notification_deliveries (
                incident_id,
                recipient_user_id,
                emergency_contact_id,
                device_id,
                channel,
                idempotency_key,
                status
            )
            SELECT
                v_incident.id,
                d.user_id,
                ec.id,
                d.id,
                'fcm_push',
                'fcm_push:' || v_incident.id::TEXT || ':' || d.id::TEXT,
                'pending'
            FROM public.emergency_contacts ec
            JOIN public.devices d ON d.user_id = ec.linked_profile_id
            WHERE ec.user_id = v_timer.citizen_id
              AND ec.notify_via_push = TRUE
              AND ec.linked_profile_id IS NOT NULL
              AND d.is_active = TRUE
            ON CONFLICT (idempotency_key) DO NOTHING
            RETURNING id
        )
        SELECT COUNT(*) INTO v_inserted_push_count FROM inserted_contact_pushes;

        v_queued_push_count := v_queued_push_count + v_inserted_push_count;
    END IF;

    -- Step D: Link v_timer.incident_id to its proven/created incident atomically
    IF v_timer.status = 'expiry_pending' THEN
        UPDATE public.safe_timers
        SET status = 'triggered',
            trigger_reason = p_trigger_reason,
            triggered_at = NOW(),
            incident_id = v_incident.id
        WHERE id = v_timer.id
        RETURNING * INTO v_timer;
    ELSE
        UPDATE public.safe_timers
        SET incident_id = v_incident.id
        WHERE id = v_timer.id
        RETURNING * INTO v_timer;
    END IF;

    IF p_trigger_reason = 'incorrect_pin' AND NOT v_recovered THEN
        INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
        VALUES (
            v_incident.id,
            v_timer.citizen_id,
            'citizen',
            'pin_failed',
            jsonb_build_object(
                'context', 'safe_timer_expiry_pending',
                'timer_id', v_timer.id
            )
        );
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM public.incident_events ie
        WHERE ie.incident_id = v_incident.id
          AND ie.event_type = 'safe_timer_expired'
          AND ie.metadata ->> 'timer_id' = v_timer.id::TEXT
    ) THEN
        INSERT INTO public.incident_events (incident_id, actor_id, actor_role, event_type, metadata)
        VALUES (
            v_incident.id,
            v_timer.citizen_id,
            'system',
            'safe_timer_expired',
            jsonb_build_object(
                'timer_id', v_timer.id,
                'expires_at', v_timer.expires_at,
                'pin_window_expires_at', v_timer.pin_window_expires_at,
                'extension_count', v_timer.extension_count,
                'trigger_reason', COALESCE(v_timer.trigger_reason, p_trigger_reason),
                'recovered_from_missing_incident', v_recovered
            )
        );
    END IF;

    RETURN jsonb_build_object(
        'outcome', CASE WHEN v_recovered THEN 'recovered' ELSE 'triggered' END,
        'triggered', TRUE,
        'duplicate_prevented', (NOT v_incident_created),
        'incident_created', v_incident_created,
        'recovered', v_recovered,
        'active_incident_conflict', FALSE,
        'historical_incident_conflict', FALSE,
        'notified_guardian_count', v_notified_guardian_count,
        'queued_push_count', v_queued_push_count,
        'server_now', NOW(),
        'timer', to_jsonb(v_timer),
        'incident', to_jsonb(v_incident)
    );
END;
$$;

-- ----------------------------------------------------------------------------
-- 5. Update reconcile_safe_timer_state() and backup_tick_safe_timers()
--    - Only recover genuinely broken timers (incident_id IS NULL AND
--      conflict_incident_id IS NULL).
--    - Distinguish active vs historical (resolved/cancelled) conflicts cleanly.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.reconcile_safe_timer_state(p_citizen_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_broken RECORD;
    v_recovery_res JSONB;
    v_recovered BOOLEAN := FALSE;
    v_active_conflict BOOLEAN := FALSE;
    v_historical_conflict BOOLEAN := FALSE;
    v_conflicting_incident_id UUID := NULL;
    v_conflicting_incident_status TEXT := NULL;
    v_conflict_recorded_at TIMESTAMPTZ := NULL;
    v_open_timer public.safe_timers;
    v_latest_timer public.safe_timers;
    v_active_incident public.incidents;
BEGIN
    IF p_citizen_id IS NULL THEN
        RAISE EXCEPTION 'p_citizen_id is required';
    END IF;

    IF auth.uid() IS NOT NULL AND auth.uid() <> p_citizen_id THEN
        RAISE EXCEPTION 'Forbidden: cannot reconcile another user''s Safe Timer'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    -- Recover ONLY genuinely broken timers with neither incident_id nor recorded conflict
    FOR v_broken IN
        SELECT id, trigger_reason
        FROM public.safe_timers
        WHERE citizen_id = p_citizen_id
          AND status = 'triggered'
          AND incident_id IS NULL
          AND conflict_incident_id IS NULL
        ORDER BY created_at DESC
    LOOP
        v_recovery_res := public.trigger_safe_timer_atomic(
            v_broken.id,
            p_citizen_id,
            COALESCE(v_broken.trigger_reason, 'pin_window_timeout'),
            FALSE
        );
        IF COALESCE((v_recovery_res ->> 'recovered')::BOOLEAN, FALSE) THEN
            v_recovered := TRUE;
        END IF;
    END LOOP;

    SELECT * INTO v_open_timer
    FROM public.safe_timers
    WHERE citizen_id = p_citizen_id
      AND status IN ('active', 'expiry_pending')
    LIMIT 1;

    SELECT * INTO v_latest_timer
    FROM public.safe_timers
    WHERE citizen_id = p_citizen_id
    ORDER BY created_at DESC
    LIMIT 1;

    SELECT * INTO v_active_incident
    FROM public.incidents
    WHERE citizen_id = p_citizen_id
      AND status = 'active'
    LIMIT 1;

    IF v_latest_timer.id IS NOT NULL AND v_latest_timer.conflict_incident_id IS NOT NULL THEN
        SELECT status INTO v_conflicting_incident_status
        FROM public.incidents
        WHERE id = v_latest_timer.conflict_incident_id;

        v_conflicting_incident_id := v_latest_timer.conflict_incident_id;
        v_conflict_recorded_at := v_latest_timer.conflict_recorded_at;

        IF v_conflicting_incident_status = 'active' THEN
            v_active_conflict := TRUE;
        ELSE
            v_historical_conflict := TRUE;
        END IF;
    END IF;

    RETURN jsonb_build_object(
        'server_now', NOW(),
        'recovered', v_recovered,
        'active_incident_conflict', v_active_conflict,
        'historical_incident_conflict', v_historical_conflict,
        'conflicting_incident_id', v_conflicting_incident_id,
        'conflicting_incident_status', v_conflicting_incident_status,
        'conflict_recorded_at', v_conflict_recorded_at,
        'open_timer', CASE WHEN v_open_timer.id IS NOT NULL THEN to_jsonb(v_open_timer) ELSE NULL END,
        'latest_timer', CASE WHEN v_latest_timer.id IS NOT NULL THEN to_jsonb(v_latest_timer) ELSE NULL END,
        'active_incident', CASE WHEN v_active_incident.id IS NOT NULL THEN to_jsonb(v_active_incident) ELSE NULL END
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.backup_tick_safe_timers()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_row RECORD;
    v_moved_to_pending INTEGER := 0;
    v_triggered_count INTEGER := 0;
    v_recovered_count INTEGER := 0;
    v_conflict_count INTEGER := 0;
    v_failed_count INTEGER := 0;
    v_res JSONB;
BEGIN
    IF auth.uid() IS NOT NULL THEN
        RAISE EXCEPTION 'Forbidden: backup tick is server-only'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    FOR v_row IN
        SELECT id
        FROM public.safe_timers
        WHERE status = 'active'
          AND expires_at <= NOW()
        FOR UPDATE SKIP LOCKED
    LOOP
        UPDATE public.safe_timers
        SET status = 'expiry_pending'
        WHERE id = v_row.id
          AND status = 'active';
        IF FOUND THEN
            v_moved_to_pending := v_moved_to_pending + 1;
        END IF;
    END LOOP;

    -- Trigger elapsed expiry_pending timers OR recover genuinely broken timers
    -- (skipping timers that already have a durable conflict_incident_id).
    FOR v_row IN
        SELECT id
        FROM public.safe_timers
        WHERE (status = 'expiry_pending' AND pin_window_expires_at <= NOW())
           OR (status = 'triggered' AND incident_id IS NULL AND conflict_incident_id IS NULL)
        ORDER BY created_at ASC
    LOOP
        BEGIN
            v_res := public.trigger_safe_timer_atomic(
                v_row.id,
                NULL,
                'server_backup_expiry',
                TRUE
            );
            IF COALESCE((v_res ->> 'active_incident_conflict')::BOOLEAN, FALSE) THEN
                v_conflict_count := v_conflict_count + 1;
            ELSIF COALESCE((v_res ->> 'recovered')::BOOLEAN, FALSE) THEN
                v_recovered_count := v_recovered_count + 1;
            ELSIF COALESCE((v_res ->> 'triggered')::BOOLEAN, FALSE) THEN
                v_triggered_count := v_triggered_count + 1;
            END IF;
        EXCEPTION WHEN OTHERS THEN
            v_failed_count := v_failed_count + 1;
        END;
    END LOOP;

    RETURN jsonb_build_object(
        'moved_to_expiry_pending', v_moved_to_pending,
        'triggered_count', v_triggered_count,
        'recovered_count', v_recovered_count,
        'conflict_count', v_conflict_count,
        'failed_count', v_failed_count
    );
END;
$$;
