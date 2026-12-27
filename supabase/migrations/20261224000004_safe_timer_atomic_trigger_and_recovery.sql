-- ============================================================================
-- SafeMesh V1 — Migration 004: Atomic Safe Timer Triggering & Recovery
-- ============================================================================
-- Fixes the split-step Safe Timer trigger flaw so timer claiming, SOS incident
-- creation/retrieval, incident_id linking, Guardian discovery, and audit
-- logging execute atomically in a single PostgreSQL transaction, and adds
-- reconciliation recovery for any inconsistent triggered timer without an incident.

-- ----------------------------------------------------------------------------
-- 1. Update Safe Timer state machine trigger:
--    - Transitioning expiry_pending -> triggered MUST supply incident_id in the
--      same atomic UPDATE.
--    - Once triggered, status and incident_id are immutable except for healing
--      a legacy/inconsistent NULL incident_id -> NOT NULL.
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

        IF OLD.incident_id IS NOT NULL AND NEW.incident_id IS DISTINCT FROM OLD.incident_id THEN
            RAISE EXCEPTION 'Triggered Safe Timer incident_id cannot be reassigned';
        END IF;

        IF OLD.incident_id IS NULL AND NEW.incident_id IS NULL THEN
            RAISE EXCEPTION 'Triggered Safe Timer requires a linked incident_id';
        END IF;

        RETURN NEW;
    END IF;

    IF OLD.status = 'active' THEN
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
            IF NEW.incident_id IS NULL THEN
                RAISE EXCEPTION 'incident_id must be linked atomically when triggering Safe Timer';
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

-- ----------------------------------------------------------------------------
-- 2. Atomic Safe Timer Trigger & Recovery RPC
--    Claims timer, creates or retrieves active SOS incident, links incident_id,
--    queues 100m Guardian & push-contact notifications, and records audit events
--    in a single ACID PostgreSQL transaction.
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
    v_incident_created BOOLEAN := FALSE;
    v_recovered BOOLEAN := FALSE;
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

    -- Already cancelled
    IF v_timer.status = 'cancelled' THEN
        RETURN jsonb_build_object(
            'outcome', 'already_cancelled',
            'triggered', FALSE,
            'duplicate_prevented', FALSE,
            'incident_created', FALSE,
            'recovered', FALSE,
            'server_now', NOW(),
            'timer', to_jsonb(v_timer),
            'incident', NULL
        );
    END IF;

    -- Still active: never skip expiry_pending
    IF v_timer.status = 'active' THEN
        IF NOW() < v_timer.expires_at THEN
            RETURN jsonb_build_object(
                'outcome', 'not_expired_yet',
                'triggered', FALSE,
                'entered_expiry_pending', FALSE,
                'duplicate_prevented', FALSE,
                'incident_created', FALSE,
                'recovered', FALSE,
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
            'server_now', NOW(),
            'timer', to_jsonb(v_timer),
            'incident', NULL
        );
    END IF;

    -- Already triggered and consistently linked to an incident: idempotent return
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
            'server_now', NOW(),
            'timer', to_jsonb(v_timer),
            'incident', to_jsonb(v_incident)
        );
    END IF;

    -- In expiry_pending: enforce 30s deadline unless triggered by incorrect_pin
    IF v_timer.status = 'expiry_pending' THEN
        IF p_trigger_reason <> 'incorrect_pin' AND NOW() < v_timer.pin_window_expires_at THEN
            RETURN jsonb_build_object(
                'outcome', 'pin_window_active',
                'triggered', FALSE,
                'duplicate_prevented', FALSE,
                'incident_created', FALSE,
                'recovered', FALSE,
                'server_now', NOW(),
                'timer', to_jsonb(v_timer),
                'incident', NULL
            );
        END IF;
    END IF;

    -- At this point, timer is either:
    --   (a) expiry_pending and eligible to trigger, OR
    --   (b) triggered with incident_id IS NULL (inconsistent state needing recovery)
    v_recovered := (v_timer.status = 'triggered' AND v_timer.incident_id IS NULL);
    v_actor_role := CASE
        WHEN p_trigger_reason = 'incorrect_pin' AND NOT p_is_backup_tick THEN 'citizen'
        ELSE 'system'
    END;

    -- Step A: Locate existing active incident or create one atomically
    SELECT *
    INTO v_incident
    FROM public.incidents
    WHERE citizen_id = v_timer.citizen_id
      AND status = 'active'
    FOR UPDATE;

    IF NOT FOUND THEN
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
            v_loc_status,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_latitude ELSE NULL END,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_longitude ELSE NULL END,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_accuracy_meters ELSE NULL END,
            CASE WHEN v_loc_status = 'last_known' THEN v_timer.last_known_recorded_at ELSE NULL END
        )
        ON CONFLICT (citizen_id) WHERE status = 'active' DO NOTHING
        RETURNING * INTO v_incident;

        IF FOUND THEN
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

                -- Discover available Guardians within fixed 100m target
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

            -- Queue FCM pushes for linked push-enabled emergency contacts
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
        ELSE
            SELECT *
            INTO v_incident
            FROM public.incidents
            WHERE citizen_id = v_timer.citizen_id
              AND status = 'active';
        END IF;
    END IF;

    -- Step B: Link incident_id and transition timer atomically in the same transaction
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

    -- Step C: Record Safe Timer audit events without duplicating for the same timer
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
        'notified_guardian_count', v_notified_guardian_count,
        'queued_push_count', v_queued_push_count,
        'server_now', NOW(),
        'timer', to_jsonb(v_timer),
        'incident', to_jsonb(v_incident)
    );
END;
$$;

-- ----------------------------------------------------------------------------
-- 3. Reconciliation & Recovery RPC
--    Detects and repairs any triggered timer lacking an incident_id before
--    returning authoritative open_timer, latest_timer, and active_incident.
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

    FOR v_broken IN
        SELECT id, trigger_reason
        FROM public.safe_timers
        WHERE citizen_id = p_citizen_id
          AND status = 'triggered'
          AND incident_id IS NULL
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

    RETURN jsonb_build_object(
        'server_now', NOW(),
        'recovered', v_recovered,
        'open_timer', to_jsonb(v_open_timer),
        'latest_timer', to_jsonb(v_latest_timer),
        'active_incident', to_jsonb(v_active_incident)
    );
END;
$$;

-- ----------------------------------------------------------------------------
-- 4. Atomic Server-Side Backup Tick RPC (best-effort scheduler target)
-- ----------------------------------------------------------------------------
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
    v_failed_count INTEGER := 0;
    v_res JSONB;
BEGIN
    IF auth.uid() IS NOT NULL THEN
        RAISE EXCEPTION 'Forbidden: backup tick is server-only'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    -- Step 1: Move elapsed active timers into expiry_pending (grants 30s server PIN window)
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

    -- Step 2: Trigger elapsed expiry_pending timers OR recover inconsistent triggered timers
    FOR v_row IN
        SELECT id
        FROM public.safe_timers
        WHERE (status = 'expiry_pending' AND pin_window_expires_at <= NOW())
           OR (status = 'triggered' AND incident_id IS NULL)
        ORDER BY created_at ASC
    LOOP
        BEGIN
            v_res := public.trigger_safe_timer_atomic(
                v_row.id,
                NULL,
                'server_backup_expiry',
                TRUE
            );
            IF COALESCE((v_res ->> 'recovered')::BOOLEAN, FALSE) THEN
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
        'failed_count', v_failed_count
    );
END;
$$;

REVOKE ALL ON FUNCTION public.trigger_safe_timer_atomic(UUID, UUID, TEXT, BOOLEAN) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.trigger_safe_timer_atomic(UUID, UUID, TEXT, BOOLEAN) TO service_role;

REVOKE ALL ON FUNCTION public.reconcile_safe_timer_state(UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.reconcile_safe_timer_state(UUID) TO service_role;

REVOKE ALL ON FUNCTION public.backup_tick_safe_timers() FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.backup_tick_safe_timers() TO service_role;
