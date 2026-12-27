-- ============================================================================
-- SafeMesh V1 — Migration 001: Extensions, Core Tables, Constraints & Indexes
-- ============================================================================

-- Required for bcrypt safety PIN hashing (crypt / gen_salt)
CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- ----------------------------------------------------------------------------
-- Shared trigger function for maintaining updated_at timestamps
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.set_updated_at()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    NEW.updated_at := NOW();
    RETURN NEW;
END;
$$;

-- ----------------------------------------------------------------------------
-- 1. profiles — Unified Citizen and Community Guardian account details
-- ----------------------------------------------------------------------------
CREATE TABLE public.profiles (
    id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    full_name TEXT NOT NULL DEFAULT '',
    phone_number TEXT UNIQUE,
    avatar_url TEXT,
    emergency_notes TEXT,
    is_guardian_mode_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    guardian_availability TEXT NOT NULL DEFAULT 'unavailable'
        CHECK (guardian_availability IN ('available', 'unavailable')),
    has_safety_pin BOOLEAN NOT NULL DEFAULT FALSE,
    safety_pin_hash TEXT,
    pin_failed_attempts INTEGER NOT NULL DEFAULT 0
        CHECK (pin_failed_attempts >= 0),
    pin_locked_until TIMESTAMPTZ,
    pin_updated_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_profiles_guardian_availability
        CHECK (is_guardian_mode_enabled OR guardian_availability = 'unavailable'),
    CONSTRAINT chk_profiles_safety_pin_bcrypt
        CHECK (safety_pin_hash IS NULL OR safety_pin_hash ~ '^\$2[aby]\$')
);

CREATE INDEX idx_profiles_available_guardians
    ON public.profiles (id)
    WHERE is_guardian_mode_enabled = TRUE AND guardian_availability = 'available';

CREATE TRIGGER trg_profiles_set_updated_at
    BEFORE UPDATE ON public.profiles
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 2. guardian_discovery_locations — Isolated Guardian coordinates for 100m match
--    Never exposed to Citizens, other Guardians, or the Admin Dashboard.
-- ----------------------------------------------------------------------------
CREATE TABLE public.guardian_discovery_locations (
    guardian_id UUID PRIMARY KEY REFERENCES public.profiles(id) ON DELETE CASCADE,
    latitude DOUBLE PRECISION NOT NULL
        CHECK (latitude BETWEEN -90 AND 90),
    longitude DOUBLE PRECISION NOT NULL
        CHECK (longitude BETWEEN -180 AND 180),
    accuracy_meters DOUBLE PRECISION
        CHECK (accuracy_meters IS NULL OR accuracy_meters >= 0),
    recorded_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_guardian_discovery_freshness
    ON public.guardian_discovery_locations (updated_at DESC, recorded_at DESC);

CREATE TRIGGER trg_guardian_discovery_locations_set_updated_at
    BEFORE UPDATE ON public.guardian_discovery_locations
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 3. emergency_contacts — Trusted contacts (max 5, unique priority 1..5)
-- ----------------------------------------------------------------------------
CREATE TABLE public.emergency_contacts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    name TEXT NOT NULL CHECK (char_length(btrim(name)) > 0),
    phone_number TEXT NOT NULL CHECK (char_length(btrim(phone_number)) > 0),
    relationship TEXT,
    priority_order SMALLINT NOT NULL CHECK (priority_order BETWEEN 1 AND 5),
    notify_via_sms BOOLEAN NOT NULL DEFAULT TRUE,
    notify_via_push BOOLEAN NOT NULL DEFAULT FALSE,
    linked_profile_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_emergency_contacts_user_phone
        UNIQUE (user_id, phone_number),
    CONSTRAINT uq_emergency_contacts_user_priority
        UNIQUE (user_id, priority_order) DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT chk_emergency_contacts_not_self
        CHECK (linked_profile_id IS NULL OR linked_profile_id <> user_id)
);

CREATE INDEX idx_emergency_contacts_user_priority
    ON public.emergency_contacts (user_id, priority_order ASC);

CREATE TRIGGER trg_emergency_contacts_set_updated_at
    BEFORE UPDATE ON public.emergency_contacts
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 4. devices — Registered devices and FCM push notification tokens
-- ----------------------------------------------------------------------------
CREATE TABLE public.devices (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    fcm_token TEXT NOT NULL UNIQUE CHECK (char_length(btrim(fcm_token)) > 0),
    platform TEXT NOT NULL CHECK (platform IN ('android', 'web')),
    device_name TEXT,
    app_version TEXT,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_devices_user_active
    ON public.devices (user_id, is_active);

CREATE TRIGGER trg_devices_set_updated_at
    BEFORE UPDATE ON public.devices
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 5. incidents — SOS incident records (deletion prohibited; max 1 active/citizen)
-- ----------------------------------------------------------------------------
CREATE TABLE public.incidents (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    citizen_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    status TEXT NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'resolved', 'cancelled')),
    trigger_source TEXT NOT NULL DEFAULT 'manual_sos'
        CHECK (trigger_source IN ('manual_sos', 'safe_timer', 'motion_detection')),
    location_status TEXT NOT NULL DEFAULT 'unavailable'
        CHECK (location_status IN ('live_gps', 'last_known', 'unavailable')),
    initial_latitude DOUBLE PRECISION
        CHECK (initial_latitude IS NULL OR initial_latitude BETWEEN -90 AND 90),
    initial_longitude DOUBLE PRECISION
        CHECK (initial_longitude IS NULL OR initial_longitude BETWEEN -180 AND 180),
    initial_accuracy_meters DOUBLE PRECISION
        CHECK (initial_accuracy_meters IS NULL OR initial_accuracy_meters >= 0),
    initial_location_recorded_at TIMESTAMPTZ,
    emergency_context TEXT,
    resolved_by UUID REFERENCES auth.users(id) ON DELETE SET NULL,
    resolution_note TEXT,
    triggered_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    resolved_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_incidents_location_consistency CHECK (
        (
            location_status = 'unavailable'
            AND initial_latitude IS NULL
            AND initial_longitude IS NULL
            AND initial_accuracy_meters IS NULL
            AND initial_location_recorded_at IS NULL
        )
        OR
        (
            location_status IN ('live_gps', 'last_known')
            AND initial_latitude IS NOT NULL
            AND initial_longitude IS NOT NULL
            AND initial_location_recorded_at IS NOT NULL
        )
    ),
    CONSTRAINT chk_incidents_resolution_consistency CHECK (
        (status = 'active' AND resolved_at IS NULL)
        OR
        (status IN ('resolved', 'cancelled') AND resolved_at IS NOT NULL)
    )
);

CREATE UNIQUE INDEX uq_incidents_one_active_per_citizen
    ON public.incidents (citizen_id)
    WHERE status = 'active';

CREATE INDEX idx_incidents_status_triggered
    ON public.incidents (status, triggered_at DESC);

CREATE INDEX idx_incidents_citizen_history
    ON public.incidents (citizen_id, triggered_at DESC);

CREATE TRIGGER trg_incidents_set_updated_at
    BEFORE UPDATE ON public.incidents
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 6. safe_timers — Authoritative Safe Timer state (active -> expiry_pending -> triggered)
-- ----------------------------------------------------------------------------
CREATE TABLE public.safe_timers (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    citizen_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    status TEXT NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'expiry_pending', 'cancelled', 'triggered')),
    duration_seconds INTEGER NOT NULL CHECK (duration_seconds > 0),
    extension_count INTEGER NOT NULL DEFAULT 0 CHECK (extension_count >= 0),
    expires_at TIMESTAMPTZ NOT NULL,
    pin_window_expires_at TIMESTAMPTZ,
    last_known_latitude DOUBLE PRECISION
        CHECK (last_known_latitude IS NULL OR last_known_latitude BETWEEN -90 AND 90),
    last_known_longitude DOUBLE PRECISION
        CHECK (last_known_longitude IS NULL OR last_known_longitude BETWEEN -180 AND 180),
    last_known_accuracy_meters DOUBLE PRECISION
        CHECK (last_known_accuracy_meters IS NULL OR last_known_accuracy_meters >= 0),
    last_known_recorded_at TIMESTAMPTZ,
    trigger_reason TEXT
        CHECK (trigger_reason IS NULL OR trigger_reason IN ('pin_window_timeout', 'incorrect_pin', 'server_backup_expiry')),
    incident_id UUID REFERENCES public.incidents(id) ON DELETE RESTRICT,
    cancelled_at TIMESTAMPTZ,
    triggered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_safe_timers_pin_window CHECK (
        (status = 'expiry_pending' AND pin_window_expires_at IS NOT NULL)
        OR status IN ('active', 'cancelled', 'triggered')
    ),
    CONSTRAINT chk_safe_timers_coords CHECK (
        (last_known_latitude IS NULL AND last_known_longitude IS NULL AND last_known_accuracy_meters IS NULL AND last_known_recorded_at IS NULL)
        OR (last_known_latitude IS NOT NULL AND last_known_longitude IS NOT NULL AND last_known_recorded_at IS NOT NULL)
    ),
    CONSTRAINT chk_safe_timers_terminal_timestamps CHECK (
        (status = 'cancelled' AND cancelled_at IS NOT NULL AND triggered_at IS NULL)
        OR (status = 'triggered' AND triggered_at IS NOT NULL AND cancelled_at IS NULL)
        OR (status IN ('active', 'expiry_pending') AND cancelled_at IS NULL AND triggered_at IS NULL)
    )
);

CREATE UNIQUE INDEX uq_safe_timers_one_open_per_citizen
    ON public.safe_timers (citizen_id)
    WHERE status IN ('active', 'expiry_pending');

CREATE INDEX idx_safe_timers_open_deadlines
    ON public.safe_timers (status, expires_at, pin_window_expires_at)
    WHERE status IN ('active', 'expiry_pending');

CREATE TRIGGER trg_safe_timers_set_updated_at
    BEFORE UPDATE ON public.safe_timers
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 7. incident_events — Immutable append-only audit trail
-- ----------------------------------------------------------------------------
CREATE TABLE public.incident_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    incident_id UUID NOT NULL REFERENCES public.incidents(id) ON DELETE RESTRICT,
    actor_id UUID REFERENCES auth.users(id) ON DELETE SET NULL,
    actor_role TEXT NOT NULL CHECK (actor_role IN ('citizen', 'guardian', 'admin', 'system')),
    event_type TEXT NOT NULL CHECK (event_type IN (
        'incident_triggered',
        'safe_timer_started',
        'safe_timer_extended',
        'safe_timer_expired',
        'guardian_notified',
        'guardian_accepted',
        'guardian_rejected',
        'guardian_withdrawn',
        'location_shared',
        'pin_verified',
        'pin_failed',
        'incident_resolved',
        'incident_cancelled',
        'admin_emergency_contacts_accessed',
        'admin_note'
    )),
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_incident_events_incident_created
    ON public.incident_events (incident_id, created_at ASC);

-- ----------------------------------------------------------------------------
-- 8. guardian_assignments — Guardian responses (expiry independent of incident)
-- ----------------------------------------------------------------------------
CREATE TABLE public.guardian_assignments (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    incident_id UUID NOT NULL REFERENCES public.incidents(id) ON DELETE RESTRICT,
    guardian_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    status TEXT NOT NULL DEFAULT 'notified'
        CHECK (status IN ('notified', 'accepted', 'rejected', 'withdrawn', 'expired')),
    distance_meters DOUBLE PRECISION
        CHECK (distance_meters IS NULL OR (distance_meters >= 0 AND distance_meters <= 100)),
    accepted_with_concurrent_warning BOOLEAN NOT NULL DEFAULT FALSE,
    rejection_reason TEXT,
    withdrawal_reason TEXT,
    notified_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    responded_at TIMESTAMPTZ,
    withdrawn_at TIMESTAMPTZ,
    expired_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_guardian_assignments_incident_guardian
        UNIQUE (incident_id, guardian_id)
);

CREATE INDEX idx_guardian_assignments_incident_status
    ON public.guardian_assignments (incident_id, status);

CREATE INDEX idx_guardian_assignments_guardian_status
    ON public.guardian_assignments (guardian_id, status);

CREATE TRIGGER trg_guardian_assignments_set_updated_at
    BEFORE UPDATE ON public.guardian_assignments
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 9. location_updates — Citizen-only immutable live & historical coordinates
-- ----------------------------------------------------------------------------
CREATE TABLE public.location_updates (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    incident_id UUID NOT NULL REFERENCES public.incidents(id) ON DELETE RESTRICT,
    citizen_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    location_source TEXT NOT NULL DEFAULT 'live_gps'
        CHECK (location_source IN ('live_gps', 'last_known')),
    latitude DOUBLE PRECISION NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude DOUBLE PRECISION NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    accuracy_meters DOUBLE PRECISION CHECK (accuracy_meters IS NULL OR accuracy_meters >= 0),
    speed_mps DOUBLE PRECISION CHECK (speed_mps IS NULL OR speed_mps >= 0),
    heading_degrees DOUBLE PRECISION CHECK (heading_degrees IS NULL OR (heading_degrees >= 0 AND heading_degrees <= 360)),
    battery_level SMALLINT CHECK (battery_level IS NULL OR (battery_level BETWEEN 0 AND 100)),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_location_updates_incident_recorded
    ON public.location_updates (incident_id, recorded_at DESC);

-- ----------------------------------------------------------------------------
-- 10. notification_deliveries — Idempotent FCM push & Android SIM SMS tracking
-- ----------------------------------------------------------------------------
CREATE TABLE public.notification_deliveries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    incident_id UUID NOT NULL REFERENCES public.incidents(id) ON DELETE RESTRICT,
    recipient_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    emergency_contact_id UUID REFERENCES public.emergency_contacts(id) ON DELETE SET NULL,
    device_id UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    channel TEXT NOT NULL CHECK (channel IN ('fcm_push', 'sms')),
    idempotency_key TEXT NOT NULL UNIQUE CHECK (char_length(btrim(idempotency_key)) > 0),
    status TEXT NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'attempted', 'sent', 'delivered', 'failed')),
    provider_message_id TEXT,
    error_message TEXT,
    attempt_count SMALLINT NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    attempted_at TIMESTAMPTZ,
    sent_at TIMESTAMPTZ,
    delivered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_notification_deliveries_target
        CHECK (recipient_user_id IS NOT NULL OR emergency_contact_id IS NOT NULL)
);

CREATE INDEX idx_notification_deliveries_incident_channel_status
    ON public.notification_deliveries (incident_id, channel, status);

CREATE INDEX idx_notification_deliveries_status_created
    ON public.notification_deliveries (status, created_at DESC);

CREATE TRIGGER trg_notification_deliveries_set_updated_at
    BEFORE UPDATE ON public.notification_deliveries
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 11. admin_users — Separately authorized administrators (uniform permissions)
-- ----------------------------------------------------------------------------
CREATE TABLE public.admin_users (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL UNIQUE REFERENCES auth.users(id) ON DELETE CASCADE,
    email TEXT NOT NULL UNIQUE,
    full_name TEXT NOT NULL CHECK (char_length(btrim(full_name)) > 0),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    granted_by UUID REFERENCES auth.users(id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TRIGGER trg_admin_users_set_updated_at
    BEFORE UPDATE ON public.admin_users
    FOR EACH ROW
    EXECUTE FUNCTION public.set_updated_at();
