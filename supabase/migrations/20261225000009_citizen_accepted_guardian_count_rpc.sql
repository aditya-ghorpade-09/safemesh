-- ============================================================================
-- SafeMesh V1 — Migration 009: Citizen-Side Accepted Guardian Count RPC
-- ============================================================================
-- Adds a narrowly scoped read-only RPC allowing an authenticated citizen to
-- query only the number of Community Guardians who have accepted their own
-- SOS incident, without exposing Guardian IDs, names, contact info, or coords.
--
-- Leaves guardian_assignments_select_authorized, respond_to_guardian_assignment,
-- and withdraw_from_guardian_assignment untouched.

CREATE OR REPLACE FUNCTION public.get_citizen_accepted_guardian_count(
    p_incident_id UUID
)
RETURNS INTEGER
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    v_uid UUID := auth.uid();
    v_citizen_id UUID;
    v_accepted_count INTEGER;
BEGIN
    IF v_uid IS NULL THEN
        RAISE EXCEPTION 'Authentication required';
    END IF;

    IF p_incident_id IS NULL THEN
        RAISE EXCEPTION 'Incident ID is required';
    END IF;

    SELECT i.citizen_id
    INTO v_citizen_id
    FROM public.incidents i
    WHERE i.id = p_incident_id;

    IF NOT FOUND OR v_citizen_id <> v_uid THEN
        RAISE EXCEPTION 'Not authorized to view Guardian responses for this incident';
    END IF;

    SELECT COUNT(*)::INTEGER
    INTO v_accepted_count
    FROM public.guardian_assignments ga
    WHERE ga.incident_id = p_incident_id
      AND ga.status = 'accepted';

    RETURN COALESCE(v_accepted_count, 0);
END;
$$;

REVOKE ALL ON FUNCTION public.get_citizen_accepted_guardian_count(UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.get_citizen_accepted_guardian_count(UUID) TO authenticated;
