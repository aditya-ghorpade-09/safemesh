# SafeMesh

**SafeMesh** is a personal safety platform built from scratch using a free-tier-friendly, security-first architecture.

> **Current Stage:** Phase 1 — Project Architecture & PostgreSQL Database Foundation (no Android UI screens or Admin Dashboard UI implemented yet).

---

## Technology Stack

- **Android App (`android/`):** Kotlin + Jetpack Compose
- **Admin Dashboard (`admin-dashboard/`):** React + TypeScript + Vite
- **Backend & Auth:** Supabase (Auth + PostgreSQL + Edge Functions in TypeScript/Deno)
- **Push Notifications:** Firebase Cloud Messaging (FCM HTTP v1 API)
- **SMS Fallback:** Local Android `SmsManager` via the Citizen's device SIM (no paid SMS gateway)
- **Version Control:** GitHub

---

## Repository Structure

```text
SafeMesh/
├── android/                        # Kotlin + Jetpack Compose app workspace (Phase 2+)
├── admin-dashboard/                # React + TypeScript + Vite dashboard (Phase 2+)
├── supabase/
│   ├── config.toml                 # Supabase CLI local configuration
│   ├── migrations/                 # Version-controlled PostgreSQL migrations
│   │   ├── 20261224000001_init_schema.sql
│   │   ├── 20261224000002_rls_and_privileges.sql
│   │   ├── 20261224000003_triggers_and_security_rpcs.sql
│   │   ├── 20261224000004_safe_timer_atomic_trigger_and_recovery.sql
│   │   ├── 20261224000005_safe_timer_incident_ownership_and_recovery.sql
│   │   ├── 20261224000006_sos_initial_records_idempotency.sql
│   │   └── 20261224000007_fcm_delivery_worker_queue.sql
│   └── functions/                  # Supabase Edge Functions (TypeScript)
│       ├── _shared/
│       ├── manage-safety-pin/
│       ├── update-guardian-location/
│       ├── manage-safe-timer/
│       ├── dispatch-sos/
│       ├── sync-sms-delivery/
│       ├── admin-incident-actions/
│       └── process-fcm-deliveries/
├── docs/
│   ├── architecture.md             # System architecture, Safe Timer & notification flows
│   └── security.md                 # Threat model, RLS matrix, PIN & credential handling
├── .env.example                    # Environment variable template (never commit .env)
├── .gitignore
└── README.md
```

---

## Project & Supabase Setup

### Prerequisites
- Git
- Node.js (v20+ recommended for Admin Dashboard in Phase 2+)
- [Supabase CLI](https://supabase.com/docs/guides/cli) (`supabase`)
- Android Studio (for Phase 2+ Android development)
- A Supabase project and a Firebase project (free Spark plan for FCM)

### 1. Environment Variables
Copy `.env.example` to `.env` for local reference (never commit `.env`):

| Variable | Scope | Purpose |
|---|---|---|
| `SUPABASE_URL` | Client & Server | Supabase project API URL |
| `SUPABASE_ANON_KEY` | Client & Server | Public anon key (protected by RLS) |
| `SUPABASE_SERVICE_ROLE_KEY` | **Edge Functions ONLY** | Privileged server key; **never** ship to Android or Admin Dashboard |
| `FIREBASE_PROJECT_ID` | **Edge Functions ONLY** | Firebase project ID for FCM HTTP v1 |
| `FIREBASE_SERVICE_ACCOUNT_JSON` | **Edge Functions ONLY** | Single-line or base64-encoded Google service account credentials for FCM HTTP v1 |
| `FCM_WORKER_SECRET` | **Edge Functions ONLY** | Required shared secret header (`x-fcm-worker-secret`) for invoking `process-fcm-deliveries` |
| `VITE_SUPABASE_URL` | Admin Dashboard | Public Supabase URL |
| `VITE_SUPABASE_ANON_KEY` | Admin Dashboard | Public Supabase anon key |
| `ALLOWED_ORIGIN` | **Edge Functions ONLY** | Allowed browser origin(s) for Admin Dashboard CORS |
| `CRON_SECRET` | **Edge Functions ONLY** | Secret header (`x-cron-secret`) for best-effort timer backup ticks |

### 2. Link Supabase & Run Database Migrations
From the `SafeMesh/` root directory:

```bash
# Authenticate and link your Supabase project
supabase login
supabase link --project-ref <your-project-ref>

# Apply version-controlled migrations in order
supabase db push
```

For local Supabase development (requires Docker):

```bash
supabase start
supabase db reset
```

### 3. Configure Edge Function Secrets & Deploy Functions

```bash
supabase secrets set \
  FIREBASE_PROJECT_ID=<your-firebase-project-id> \
  FIREBASE_SERVICE_ACCOUNT_JSON='<single-line-json-or-base64>' \
  FCM_WORKER_SECRET=<random-long-secret> \
  ALLOWED_ORIGIN=http://localhost:5173 \
  CRON_SECRET=<random-long-secret>

supabase functions deploy manage-safety-pin
supabase functions deploy update-guardian-location
supabase functions deploy manage-safe-timer
supabase functions deploy dispatch-sos
supabase functions deploy sync-sms-delivery
supabase functions deploy admin-incident-actions
supabase functions deploy process-fcm-deliveries
```

### 4. Provision the First Administrator
Users can **never** self-grant administrator privileges. After creating an admin account in Supabase Auth (`auth.users`), insert their record into `public.admin_users` via the Supabase SQL Editor (running as `postgres` / `service_role`):

```sql
INSERT INTO public.admin_users (user_id, email, full_name, is_active)
VALUES ('<auth-user-uuid>', 'admin@example.com', 'Initial Admin', TRUE);
```

### 5. Configure a Trusted Caller/Scheduler for FCM Push Delivery
`dispatch-sos` and `manage-safe-timer` enqueue FCM alerts in `public.notification_deliveries` (`channel = 'fcm_push'`, `status = 'pending'`). Actual transmission to Firebase HTTP v1 is performed by `process-fcm-deliveries`:
1. **No scheduler or cron job is configured automatically by this repository.** Without a periodic caller, queued FCM pushes stay in `'pending'`.
2. After deploying `process-fcm-deliveries` and configuring `FIREBASE_PROJECT_ID`, `FIREBASE_SERVICE_ACCOUNT_JSON`, and `FCM_WORKER_SECRET`, configure a trusted scheduler (`pg_cron` + `pg_net` if available on your Supabase plan, or a trusted external cron runner) to `POST` to `/functions/v1/process-fcm-deliveries` on a short interval with header:
   - `x-fcm-worker-secret: <FCM_WORKER_SECRET>`

### 6. Verify Scheduled-Job Capability Before Enabling Best-Effort Timer Backup
Android `AlarmManager` is the **primary** Safe Timer mechanism. Server-side expiry (`manage-safe-timer` `action: "backup_tick"`) is **best-effort only** (`verify_jwt = false` in `supabase/config.toml` so `x-cron-secret`-authenticated schedulers can invoke `backup_tick`, while all citizen actions still enforce Supabase Auth JWT verification via `requireAuthenticatedUser()`). Before scheduling it:
1. Check in your Supabase Dashboard (**Database → Extensions**) whether `pg_cron` and `pg_net` are available and enabled on your chosen Supabase plan.
2. Note that Supabase free-tier projects may pause after inactivity, which suspends scheduled jobs.
3. Only after verifying `pg_cron` / `pg_net` (or an external scheduler calling `manage-safe-timer` with `x-cron-secret`) should you schedule `backup_tick`.

---

## Security Considerations

See [docs/architecture.md](docs/architecture.md) and [docs/security.md](docs/security.md) for full details:
- **Row Level Security (`FORCE ROW LEVEL SECURITY`)** on all 11 tables.
- **No service-role key on clients:** `SUPABASE_SERVICE_ROLE_KEY` lives exclusively in Supabase Edge Function secrets.
- **Guardian privacy boundary:** Guardians cannot query `profiles`, `emergency_contacts`, or `guardian_discovery_locations`. After accepting an SOS, `get_accepted_incident_summary()` returns only the citizen's name, incident coordinates, and necessary emergency notes.
- **Guardian discovery isolation:** `guardian_discovery_locations` has zero client RLS policies, is cleared automatically when Guardian Mode is disabled or availability becomes `unavailable`, and excludes stale fixes (`> 5 minutes` old).
- **Immutable history:** `incident_events` and `location_updates` block `UPDATE`/`DELETE` via triggers and restrictive `ON DELETE RESTRICT` foreign keys; `incidents` deletion is prohibited.
- **Server-side PIN security:** PINs are hashed with `pgcrypto` bcrypt (`gen_salt('bf', 10)`) and verified server-side only.
