# SafeMesh V1 Architecture

## 1. Roles & Identity Model

SafeMesh uses **Supabase Auth** (`auth.users`) as the single identity provider:

- **Citizen & Community Guardian (Unified Account):**
  - Every new Auth user receives a row in `public.profiles` via `on_auth_user_created`.
  - **Guardian Mode (`is_guardian_mode_enabled`)** is separate from **Guardian Availability (`guardian_availability`: `available` | `unavailable`)**.
  - A database `CHECK` constraint enforces `guardian_availability = 'unavailable'` whenever `is_guardian_mode_enabled = FALSE`.
- **Administrator:**
  - Stored separately in `public.admin_users`.
  - All active administrators share identical permissions (no tiered admin roles in V1).
  - Client roles (`anon`, `authenticated`) have zero write access to `admin_users`.

---

## 2. Database Schema Overview

| Table | Purpose | Mutability & Deletion |
|---|---|---|
| `profiles` | Citizen/Guardian account, Guardian Mode/availability, bcrypt PIN hash | Owner `SELECT`/`UPDATE` (no direct PIN hash edit); no client `DELETE` |
| `guardian_discovery_locations` | Server-only temporary coordinates for 100m Guardian discovery | Zero client access; auto-deleted when unavailable/disabled |
| `emergency_contacts` | Trusted contacts (max 5 per citizen, unique `priority_order` 1..5) | Owner CRUD; Admin `SELECT` only during active incident |
| `devices` | Registered devices & FCM push tokens | Owner CRUD |
| `safe_timers` | Authoritative Safe Timer state (`active` → `expiry_pending` → `triggered`) | Server-controlled mutations; max 1 open timer per citizen |
| `incidents` | SOS incidents (`active`, `resolved`, `cancelled`; optional GPS) | Server-created via `dispatch-sos`; deletion prohibited; max 1 active/citizen |
| `incident_events` | Immutable audit trail of all incident & timer events | Append-only; `UPDATE`/`DELETE` blocked by trigger & `ON DELETE RESTRICT` |
| `guardian_assignments` | Guardian notifications, acceptances, rejections, withdrawals, expiry | Multiple Guardians can accept; conflict warning tracked |
| `location_updates` | Citizen-only live & historical SOS coordinates | Citizen `INSERT` while active; `UPDATE`/`DELETE` blocked |
| `notification_deliveries` | Idempotent FCM push & Android SIM SMS telemetry | Server-written / synced via `idempotency_key` |
| `admin_users` | Authorized administrator registry | Read-only for active admins; provisioned via SQL/`service_role` |

---

## 3. Safe Timer State Machine & Reliability

```text
  [start] ──▶ active ──(extend)──▶ active
                │                    │
                │ (PIN cancel)       │ (expires_at reached)
                ▼                    ▼
            cancelled ◀──(Correct   expiry_pending (30s silent window:
                          PIN)       NO vibration, NO warning sound)
                                     │
                 ┌───────────────────┴───────────────────┐
                 │ (Incorrect PIN)                       │ (pin_window_expires_at reached)
                 ▼                                       ▼
             triggered ─────────────────────────────▶ triggered ──▶ dispatch-sos
```

### Mandatory Guarantees
1. **Strict State Transitions (`enforce_safe_timer_transitions` trigger):**
   - `active` can **never** jump directly to `triggered`. It must transition `active` → `expiry_pending` first.
   - Transitioning `active` → `expiry_pending` sets `pin_window_expires_at = NOW() + INTERVAL '30 seconds'` using authoritative server time.
   - Delayed or duplicate alarms cannot bypass the 30-second window.
   - During `expiry_pending`, Android must suppress vibration and warning audio.
   - Correct Actual PIN cancels (`expiry_pending` → `cancelled`) if `NOW() <= pin_window_expires_at`.
   - Incorrect PIN during `expiry_pending` triggers SOS immediately (`trigger_reason = 'incorrect_pin'`).
   - Timeout triggers SOS only once `NOW() >= pin_window_expires_at`.
2. **Primary vs. Backup Reliability:**
   - **Android `AlarmManager`** (`setExactAndAllowWhileIdle`) + `EncryptedSharedPreferences` + `BOOT_COMPLETED` receiver is the primary mechanism.
   - On app restart or phone reboot, Android calls `manage-safe-timer` (`action: "reconcile"`) to synchronize with Supabase `safe_timers` and any existing active `incidents` before acting.
   - Server-side `backup_tick` is **best-effort only** and depends on verified scheduled-job support on the chosen Supabase plan.
3. **Hardware & Connectivity Limitations:**
   - A powered-off phone **cannot** send SMS through its SIM card.
   - Cloud push notifications require backend availability and network connectivity.

---

## 4. SOS Dispatch & Notification Flow

1. **Creation (`dispatch-sos`):**
   - All SOS creation goes through the authenticated `dispatch-sos` Edge Function (`manual_sos`, `safe_timer`, or `motion_detection`).
   - `uq_incidents_one_active_per_citizen` prevents duplicate active incidents across multiple devices.
   - If GPS is unavailable (`location_status = 'unavailable'`), the SOS is still created with `NULL` coordinates (`last_known` is recorded with its `initial_location_recorded_at` timestamp when stale/cached).
2. **100m Guardian Discovery:**
   - When coordinates exist, `find_nearby_available_guardians` queries `guardian_discovery_locations` within a fixed **100-meter** radius, excluding coordinates older than 5 minutes (`300s`).
3. **FCM Push (`channel = 'fcm_push'`):**
   - Idempotency key: `fcm_push:<incident_id>:<device_id>`.
   - Status progression: `pending` → `attempted` → `sent` (FCM HTTP v1 accepted) → `delivered` (only when recipient app calls `record_fcm_delivery_receipt`) or `failed`.
4. **Android SIM SMS Fallback (`channel = 'sms'`):**
   - Supabase cannot access the user's cellular SIM.
   - Android sends SMS locally via `SmsManager` ordered by `priority_order` (`1..5`), writing a local `attempted` record keyed by `sms:<incident_id>:<emergency_contact_id>` **before** calling `SmsManager.sendTextMessage()`.
   - `sent` is recorded only on `SENT` `PendingIntent` `RESULT_OK`; `delivered` is recorded only on a genuine `DELIVERY` `PendingIntent` carrier report.
   - Missing delivery reports remain `'sent'` and **never** trigger automatic duplicate SMS retries.
   - Results sync to `sync-sms-delivery` with monotonic state updates when connectivity returns.
