-- ============================================================================
-- SafeMesh V1 — Migration 007: Atomic FCM Delivery Claiming, Leases & Retries
-- ============================================================================
-- Adds lease/backoff columns to public.notification_deliveries and provides
-- service_role-only RPCs for concurrent-safe FCM worker claiming, crash
-- recovery, retry scheduling, and terminal delivery/device updates.

-- ----------------------------------------------------------------------------
-- 1. Additive lease & backoff columns on notification_deliveries
-- ----------------------------------------------------------------------------
ALTER TABLE public.notification_deliveries
    ADD COLUMN IF NOT EXISTS claim_token UUID,
    ADD COLUMN IF NOT EXISTS claimed_until TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

-- Normalize any pre-existing half-populated claim pairs before enforcing
-- strict both-NULL / both-non-NULL consistency (keeps migration rerunnable).
UPDATE public.notification_deliveries
SET claim_token = NULL,
    claimed_until = NULL
WHERE (claim_token IS NULL) <> (claimed_until IS NULL);

ALTER TABLE public.notification_deliveries
    DROP CONSTRAINT IF EXISTS chk_notification_deliveries_claim_pair,
    ADD CONSTRAINT chk_notification_deliveries_claim_pair CHECK (
        (claim_token IS NULL AND claimed_until IS NULL)
        OR (claim_token IS NOT NULL AND claimed_until IS NOT NULL)
    );

CREATE INDEX IF NOT EXISTS idx_notification_deliveries_fcm_claimable
    ON public.notification_deliveries (next_attempt_at ASC, created_at ASC)
    WHERE channel = 'fcm_push' AND status IN ('pending', 'attempted');

-- ----------------------------------------------------------------------------
-- 2. Atomic batch claim RPC (FOR UPDATE SKIP LOCKED + lease recovery)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.claim_fcm_deliveries(
    p_batch_size INTEGER DEFAULT 10,
    p_lease_seconds INTEGER DEFAULT 120,
    p_max_attempts INTEGER DEFAULT 5
)
RETURNS TABLE (
    delivery_id UUID,
    incident_id UUID,
    recipient_user_id UUID,
    emergency_contact_id UUID,
    device_id UUID,
    idempotency_key TEXT,
    attempt_count SMALLINT,
    claim_token UUID,
    incident_status TEXT,
    trigger_source TEXT,
    device_exists BOOLEAN,
    device_is_active BOOLEAN,
    fcm_token TEXT,
    recipient_type TEXT
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_now TIMESTAMPTZ := NOW();
    v_claim_token UUID := gen_random_uuid();
    v_lease_until TIMESTAMPTZ;
    v_batch_size INTEGER;
    v_lease_seconds INTEGER;
    v_max_attempts INTEGER;
BEGIN
    IF auth.uid() IS NOT NULL THEN
        RAISE EXCEPTION 'Forbidden: server-only RPC'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    v_batch_size := LEAST(GREATEST(COALESCE(p_batch_size, 10), 1), 100);
    v_lease_seconds := LEAST(GREATEST(COALESCE(p_lease_seconds, 120), 10), 600);
    v_max_attempts := LEAST(GREATEST(COALESCE(p_max_attempts, 5), 1), 20);
    v_lease_until := v_now + make_interval(secs => v_lease_seconds);

    -- Finalize expired crashed or unleased deliveries that have already reached max attempts
    WITH exhausted AS (
        SELECT nd.id
        FROM public.notification_deliveries nd
        WHERE nd.channel = 'fcm_push'
          AND nd.status = 'attempted'
          AND (nd.claimed_until IS NULL OR nd.claimed_until <= v_now)
          AND nd.attempt_count >= v_max_attempts
        FOR UPDATE OF nd SKIP LOCKED
    )
    UPDATE public.notification_deliveries nd
    SET status = 'failed',
        error_message = COALESCE(nd.error_message, 'max_attempts_exhausted'),
        claim_token = NULL,
        claimed_until = NULL
    FROM exhausted e
    WHERE nd.id = e.id;

    -- Atomically claim a bounded batch of eligible pending/retry/expired-lease rows
    RETURN QUERY
    WITH candidates AS (
        SELECT nd.id
        FROM public.notification_deliveries nd
        WHERE nd.channel = 'fcm_push'
          AND (
              (nd.status = 'pending' AND nd.next_attempt_at <= v_now)
              OR (
                  nd.status = 'attempted'
                  AND (nd.claimed_until IS NULL OR nd.claimed_until <= v_now)
                  AND nd.next_attempt_at <= v_now
              )
          )
          AND nd.attempt_count < v_max_attempts
        ORDER BY nd.next_attempt_at ASC, nd.created_at ASC
        LIMIT v_batch_size
        FOR UPDATE OF nd SKIP LOCKED
    ),
    claimed AS (
        UPDATE public.notification_deliveries nd
        SET status = 'attempted',
            attempt_count = nd.attempt_count + 1,
            attempted_at = COALESCE(nd.attempted_at, v_now),
            claim_token = v_claim_token,
            claimed_until = v_lease_until
        FROM candidates c
        WHERE nd.id = c.id
        RETURNING nd.*
    )
    SELECT
        cl.id AS delivery_id,
        cl.incident_id,
        cl.recipient_user_id,
        cl.emergency_contact_id,
        cl.device_id,
        cl.idempotency_key,
        cl.attempt_count,
        cl.claim_token,
        i.status AS incident_status,
        i.trigger_source,
        (d.id IS NOT NULL) AS device_exists,
        COALESCE(d.is_active, FALSE) AS device_is_active,
        d.fcm_token,
        CASE
            WHEN cl.emergency_contact_id IS NOT NULL THEN 'emergency_contact'
            ELSE 'guardian'
        END AS recipient_type
    FROM claimed cl
    JOIN public.incidents i ON i.id = cl.incident_id
    LEFT JOIN public.devices d ON d.id = cl.device_id
    ORDER BY cl.next_attempt_at ASC, cl.created_at ASC;
END;
$$;

-- ----------------------------------------------------------------------------
-- 3. Atomic delivery attempt completion RPC (lease-checked)
--    Prevents stale workers from overwriting another worker's claim or
--    completed status.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.complete_fcm_delivery_attempt(
    p_delivery_id UUID,
    p_claim_token UUID,
    p_outcome TEXT,
    p_provider_message_id TEXT DEFAULT NULL,
    p_error_code TEXT DEFAULT NULL,
    p_retry_after_seconds INTEGER DEFAULT NULL,
    p_max_attempts INTEGER DEFAULT 5,
    p_deactivate_device BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_now TIMESTAMPTZ := NOW();
    v_row public.notification_deliveries;
    v_max_attempts INTEGER := LEAST(GREATEST(COALESCE(p_max_attempts, 5), 1), 20);
    v_retry_secs INTEGER := LEAST(GREATEST(COALESCE(p_retry_after_seconds, 15), 0), 3600);
    v_deactivated BOOLEAN := FALSE;
    v_final_status TEXT;
BEGIN
    IF auth.uid() IS NOT NULL THEN
        RAISE EXCEPTION 'Forbidden: server-only RPC'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    IF p_outcome NOT IN ('sent', 'retry', 'failed', 'skipped') THEN
        RAISE EXCEPTION 'Invalid outcome %', p_outcome;
    END IF;

    SELECT *
    INTO v_row
    FROM public.notification_deliveries
    WHERE id = p_delivery_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('updated', FALSE, 'reason', 'not_found');
    END IF;

    IF v_row.channel <> 'fcm_push' THEN
        RETURN jsonb_build_object('updated', FALSE, 'reason', 'invalid_channel');
    END IF;

    IF v_row.status IN ('sent', 'delivered', 'failed') THEN
        RETURN jsonb_build_object(
            'updated', FALSE,
            'reason', 'already_terminal',
            'status', v_row.status
        );
    END IF;

    IF v_row.claim_token IS DISTINCT FROM p_claim_token THEN
        RETURN jsonb_build_object(
            'updated', FALSE,
            'reason', 'lease_lost',
            'status', v_row.status
        );
    END IF;

    IF p_outcome = 'sent' THEN
        IF p_provider_message_id IS NULL OR char_length(btrim(p_provider_message_id)) = 0 THEN
            RAISE EXCEPTION 'provider_message_id is required for sent outcome';
        END IF;

        UPDATE public.notification_deliveries
        SET status = 'sent',
            provider_message_id = p_provider_message_id,
            sent_at = COALESCE(sent_at, v_now),
            error_message = NULL,
            claim_token = NULL,
            claimed_until = NULL
        WHERE id = v_row.id;

        v_final_status := 'sent';

    ELSIF p_outcome = 'retry' THEN
        IF v_row.attempt_count >= v_max_attempts THEN
            UPDATE public.notification_deliveries
            SET status = 'failed',
                error_message = COALESCE(NULLIF(btrim(p_error_code), ''), 'max_attempts_exhausted'),
                claim_token = NULL,
                claimed_until = NULL
            WHERE id = v_row.id;

            v_final_status := 'failed';
        ELSE
            UPDATE public.notification_deliveries
            SET status = 'attempted',
                error_message = NULLIF(btrim(p_error_code), ''),
                next_attempt_at = v_now + make_interval(secs => v_retry_secs),
                claim_token = NULL,
                claimed_until = NULL
            WHERE id = v_row.id;

            v_final_status := 'retry_scheduled';
        END IF;

    ELSE
        -- 'failed' or 'skipped' -> terminal 'failed' status
        UPDATE public.notification_deliveries
        SET status = 'failed',
            error_message = COALESCE(NULLIF(btrim(p_error_code), ''), p_outcome),
            claim_token = NULL,
            claimed_until = NULL
        WHERE id = v_row.id;

        v_final_status := 'failed';

        IF p_outcome = 'failed' AND p_deactivate_device AND v_row.device_id IS NOT NULL THEN
            UPDATE public.devices
            SET is_active = FALSE
            WHERE id = v_row.device_id
              AND is_active = TRUE;
            v_deactivated := FOUND;
        END IF;
    END IF;

    RETURN jsonb_build_object(
        'updated', TRUE,
        'status', v_final_status,
        'device_deactivated', v_deactivated
    );
END;
$$;

REVOKE ALL ON FUNCTION public.claim_fcm_deliveries(INTEGER, INTEGER, INTEGER) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.claim_fcm_deliveries(INTEGER, INTEGER, INTEGER) TO service_role;

REVOKE ALL ON FUNCTION public.complete_fcm_delivery_attempt(UUID, UUID, TEXT, TEXT, TEXT, INTEGER, INTEGER, BOOLEAN) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.complete_fcm_delivery_attempt(UUID, UUID, TEXT, TEXT, TEXT, INTEGER, INTEGER, BOOLEAN) TO service_role;
