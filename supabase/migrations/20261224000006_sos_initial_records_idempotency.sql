-- ============================================================================
-- SafeMesh V1 — Migration 006: Database-Safe Idempotency for Initial SOS
--                               Audit & Location Records (Existing-Data Safe)
-- ============================================================================
-- 1. Safely backfills unambiguous pre-existing initial `location_updates` rows
--    before creating the partial unique initial-location index. Ambiguous rows
--    are skipped with a NOTICE rather than guessed.
-- 2. Detects pre-existing duplicate `incident_triggered` audit rows without
--    deleting or rewriting immutable audit history, while still enforcing
--    future uniqueness via trigger lock + full or post-cutover unique index.
-- 3. Validates audit actor identity against the incident in
--    `ensure_sos_initial_records()`.

-- ----------------------------------------------------------------------------
-- 1. Add is_initial column & safely backfill verified initial location rows
-- ----------------------------------------------------------------------------
ALTER TABLE public.location_updates
    ADD COLUMN IF NOT EXISTS is_initial BOOLEAN NOT NULL DEFAULT FALSE;

DO $$
DECLARE
    v_ambiguous_count INTEGER := 0;
    v_ambiguous_ids TEXT;
    v_backfilled_count INTEGER := 0;
BEGIN
    -- Detect ambiguous incidents:
    --   >1 existing location_updates row matching the incident's initial snapshot
    --   OR incidents with location_updates where none matches the initial snapshot.
    SELECT
        COUNT(*),
        COALESCE(string_agg(id::TEXT, ', ' ORDER BY id), '')
    INTO v_ambiguous_count, v_ambiguous_ids
    FROM (
        SELECT i.id
        FROM public.incidents i
        JOIN public.location_updates lu
          ON lu.incident_id = i.id
         AND lu.citizen_id = i.citizen_id
         AND lu.is_initial = FALSE
        WHERE i.location_status IN ('live_gps', 'last_known')
          AND i.initial_latitude IS NOT NULL
          AND i.initial_longitude IS NOT NULL
          AND lu.location_source = i.location_status
          AND lu.latitude = i.initial_latitude
          AND lu.longitude = i.initial_longitude
          AND lu.accuracy_meters IS NOT DISTINCT FROM i.initial_accuracy_meters
          AND lu.recorded_at = COALESCE(i.initial_location_recorded_at, i.triggered_at)
        GROUP BY i.id
        HAVING COUNT(*) > 1
    ) amb;

    IF v_ambiguous_count > 0 THEN
        RAISE NOTICE 'Migration 006: skipped % incident(s) with multiple identical initial location_updates candidates (%). Ambiguous rows left with is_initial = FALSE.',
            v_ambiguous_count, v_ambiguous_ids;
    END IF;

    -- Temporarily disable immutability trigger ONLY for verified initial-flag backfill
    -- (does not alter coordinates, timestamps, or ownership).
    ALTER TABLE public.location_updates DISABLE TRIGGER trg_location_updates_immutable;

    BEGIN
        WITH exact_single_matches AS (
            SELECT
                i.id AS incident_id,
                (array_agg(lu.id))[1] AS location_update_id
            FROM public.incidents i
            JOIN public.location_updates lu
              ON lu.incident_id = i.id
             AND lu.citizen_id = i.citizen_id
             AND lu.is_initial = FALSE
            WHERE i.location_status IN ('live_gps', 'last_known')
              AND i.initial_latitude IS NOT NULL
              AND i.initial_longitude IS NOT NULL
              AND NOT EXISTS (
                  SELECT 1
                  FROM public.location_updates existing_init
                  WHERE existing_init.incident_id = i.id
                    AND existing_init.is_initial = TRUE
              )
              AND lu.location_source = i.location_status
              AND lu.latitude = i.initial_latitude
              AND lu.longitude = i.initial_longitude
              AND lu.accuracy_meters IS NOT DISTINCT FROM i.initial_accuracy_meters
              AND lu.recorded_at = COALESCE(i.initial_location_recorded_at, i.triggered_at)
            GROUP BY i.id
            HAVING COUNT(*) = 1
        )
        UPDATE public.location_updates lu
        SET is_initial = TRUE
        FROM exact_single_matches m
        WHERE lu.id = m.location_update_id;

        GET DIAGNOSTICS v_backfilled_count = ROW_COUNT;
    EXCEPTION WHEN OTHERS THEN
        ALTER TABLE public.location_updates ENABLE TRIGGER trg_location_updates_immutable;
        RAISE;
    END;

    ALTER TABLE public.location_updates ENABLE TRIGGER trg_location_updates_immutable;

    IF v_backfilled_count > 0 THEN
        RAISE NOTICE 'Migration 006: safely backfilled is_initial = TRUE on % verified location_updates row(s).',
            v_backfilled_count;
    END IF;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_location_updates_one_initial_per_incident
    ON public.location_updates (incident_id)
    WHERE is_initial = TRUE;

-- Prevent clients from forging or racing is_initial = TRUE directly
CREATE OR REPLACE FUNCTION public.validate_citizen_location_update()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
DECLARE
    v_citizen_id UUID;
    v_status TEXT;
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

    RETURN NEW;
END;
$$;

-- ----------------------------------------------------------------------------
-- 2. Handle pre-existing duplicate incident_triggered events without rewriting
--    or deleting immutable history, while enforcing future uniqueness
--    atomically under a table lock so no concurrent insert can slip between
--    duplicate detection and trigger/index activation.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.enforce_single_incident_triggered_event()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    IF NEW.event_type = 'incident_triggered' THEN
        PERFORM 1
        FROM public.incidents
        WHERE id = NEW.incident_id
        FOR UPDATE;

        IF EXISTS (
            SELECT 1
            FROM public.incident_events ie
            WHERE ie.incident_id = NEW.incident_id
              AND ie.event_type = 'incident_triggered'
        ) THEN
            RAISE EXCEPTION 'Duplicate incident_triggered event for incident %', NEW.incident_id
                USING ERRCODE = 'unique_violation';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

DO $$
DECLARE
    v_dup_incident_count INTEGER := 0;
    v_dup_incident_ids TEXT;
    v_cutover_ts TIMESTAMPTZ;
BEGIN
    -- Block concurrent INSERT/UPDATE/DELETE (ROW EXCLUSIVE) on incident_events
    -- until BOTH the trigger and the unique partial index are installed and
    -- the transaction commits.
    LOCK TABLE public.incident_events IN SHARE ROW EXCLUSIVE MODE;

    -- Install enforcement trigger immediately while holding the table lock;
    -- enforces uniqueness regardless of any caller-supplied/backdated created_at.
    EXECUTE '
        CREATE OR REPLACE TRIGGER trg_incident_events_single_triggered
            BEFORE INSERT ON public.incident_events
            FOR EACH ROW
            EXECUTE FUNCTION public.enforce_single_incident_triggered_event()
    ';

    SELECT
        COUNT(*),
        COALESCE(string_agg(incident_id::TEXT, ', ' ORDER BY incident_id), '')
    INTO v_dup_incident_count, v_dup_incident_ids
    FROM (
        SELECT incident_id
        FROM public.incident_events
        WHERE event_type = 'incident_triggered'
        GROUP BY incident_id
        HAVING COUNT(*) > 1
    ) dups;

    IF v_dup_incident_count = 0 THEN
        -- No pre-existing duplicates: enforce full-history unique partial index
        EXECUTE '
            CREATE UNIQUE INDEX IF NOT EXISTS uq_incident_events_one_triggered_per_incident
                ON public.incident_events (incident_id)
                WHERE event_type = ''incident_triggered''
        ';
    ELSE
        -- Pre-existing duplicates found: preserve immutable history untouched,
        -- emit diagnostic warning, and enforce index uniqueness for rows >= cutover
        -- alongside trg_incident_events_single_triggered (which blocks all future
        -- duplicates regardless of created_at).
        RAISE WARNING 'Migration 006: detected % incident(s) with pre-existing duplicate incident_triggered events (%). Preserving immutable history and enforcing post-cutover uniqueness.',
            v_dup_incident_count, v_dup_incident_ids;

        SELECT GREATEST(
            COALESCE(MAX(created_at), clock_timestamp()) + INTERVAL '1 microsecond',
            clock_timestamp()
        )
        INTO v_cutover_ts
        FROM public.incident_events;

        IF NOT EXISTS (
            SELECT 1
            FROM pg_indexes
            WHERE schemaname = 'public'
              AND tablename = 'incident_events'
              AND indexname IN (
                  'uq_incident_events_one_triggered_per_incident',
                  'uq_incident_events_one_triggered_after_cutover'
              )
        ) THEN
            EXECUTE format(
                'CREATE UNIQUE INDEX uq_incident_events_one_triggered_after_cutover
                    ON public.incident_events (incident_id)
                    WHERE event_type = ''incident_triggered'' AND created_at >= %L::timestamptz',
                to_char(v_cutover_ts AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US+00')
            );
        END IF;
    END IF;
END $$;

-- ----------------------------------------------------------------------------
-- 3. Atomic, idempotent initial SOS audit & location record helper
--    with strict actor identity validation (service_role only)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.ensure_sos_initial_records(
    p_incident_id UUID,
    p_actor_id UUID,
    p_actor_role TEXT,
    p_event_metadata JSONB DEFAULT '{}'::jsonb
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_incident public.incidents;
    v_event_inserted BOOLEAN := FALSE;
    v_location_inserted BOOLEAN := FALSE;
BEGIN
    IF auth.uid() IS NOT NULL THEN
        RAISE EXCEPTION 'Forbidden: server-only RPC'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    IF p_actor_role IS NULL OR p_actor_role NOT IN ('citizen', 'system') THEN
        RAISE EXCEPTION 'Invalid actor_role %; expected citizen or system', p_actor_role
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT *
    INTO v_incident
    FROM public.incidents
    WHERE id = p_incident_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Incident % not found', p_incident_id
            USING ERRCODE = 'no_data_found';
    END IF;

    -- Validate actor_id and actor_role against the incident
    IF p_actor_role = 'citizen' THEN
        IF p_actor_id IS NULL OR p_actor_id <> v_incident.citizen_id THEN
            RAISE EXCEPTION 'Invalid citizen actor_id % for incident %', p_actor_id, p_incident_id
                USING ERRCODE = 'insufficient_privilege';
        END IF;
    ELSIF p_actor_role = 'system' THEN
        IF p_actor_id IS NOT NULL AND p_actor_id <> v_incident.citizen_id THEN
            RAISE EXCEPTION 'Invalid system actor_id % for incident %', p_actor_id, p_incident_id
                USING ERRCODE = 'insufficient_privilege';
        END IF;
    END IF;

    -- Insert initial incident_triggered event idempotently (works with both
    -- full-history unique index and post-cutover duplicate-preserving mode)
    IF NOT EXISTS (
        SELECT 1
        FROM public.incident_events ie
        WHERE ie.incident_id = v_incident.id
          AND ie.event_type = 'incident_triggered'
    ) THEN
        BEGIN
            INSERT INTO public.incident_events (
                incident_id,
                actor_id,
                actor_role,
                event_type,
                metadata
            )
            VALUES (
                v_incident.id,
                p_actor_id,
                p_actor_role,
                'incident_triggered',
                COALESCE(p_event_metadata, '{}'::jsonb) || jsonb_build_object(
                    'trigger_source', v_incident.trigger_source,
                    'location_status', v_incident.location_status
                )
            );
            v_event_inserted := TRUE;
        EXCEPTION WHEN unique_violation THEN
            v_event_inserted := FALSE;
        END;
    END IF;

    -- Insert initial location snapshot only if neither an is_initial=TRUE row
    -- nor an ambiguous pre-migration matching snapshot already exists
    IF v_incident.location_status <> 'unavailable'
       AND v_incident.initial_latitude IS NOT NULL
       AND v_incident.initial_longitude IS NOT NULL THEN
        IF NOT EXISTS (
            SELECT 1
            FROM public.location_updates lu
            WHERE lu.incident_id = v_incident.id
              AND (
                  lu.is_initial = TRUE
                  OR (
                      lu.citizen_id = v_incident.citizen_id
                      AND lu.location_source = v_incident.location_status
                      AND lu.latitude = v_incident.initial_latitude
                      AND lu.longitude = v_incident.initial_longitude
                      AND lu.accuracy_meters IS NOT DISTINCT FROM v_incident.initial_accuracy_meters
                      AND lu.recorded_at = COALESCE(v_incident.initial_location_recorded_at, v_incident.triggered_at)
                  )
              )
        ) THEN
            INSERT INTO public.location_updates (
                incident_id,
                citizen_id,
                location_source,
                latitude,
                longitude,
                accuracy_meters,
                recorded_at,
                is_initial
            )
            VALUES (
                v_incident.id,
                v_incident.citizen_id,
                v_incident.location_status,
                v_incident.initial_latitude,
                v_incident.initial_longitude,
                v_incident.initial_accuracy_meters,
                COALESCE(v_incident.initial_location_recorded_at, v_incident.triggered_at),
                TRUE
            )
            ON CONFLICT (incident_id) WHERE is_initial = TRUE DO NOTHING;

            v_location_inserted := FOUND;
        END IF;
    END IF;

    RETURN jsonb_build_object(
        'event_inserted', v_event_inserted,
        'location_inserted', v_location_inserted
    );
END;
$$;

REVOKE ALL ON FUNCTION public.ensure_sos_initial_records(UUID, UUID, TEXT, JSONB) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.ensure_sos_initial_records(UUID, UUID, TEXT, JSONB) TO service_role;
