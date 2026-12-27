# SafeMesh V1 Security Design

## 1. Credential & Key Separation

- **`SUPABASE_SERVICE_ROLE_KEY`** and **`FIREBASE_SERVICE_ACCOUNT_JSON`** are stored **only** in Supabase Edge Function secrets. They must never appear in `android/` or `admin-dashboard/`.
- Clients use only `SUPABASE_URL` and `SUPABASE_ANON_KEY` along with the authenticated user's Supabase Auth JWT.
- No secrets, API keys, or credentials are committed to version control (`.gitignore` excludes `.env`, `.env.*`, keystores, and service-account JSON files).

---

## 2. Row Level Security (RLS) Summary

All 11 tables enable `ENABLE ROW LEVEL SECURITY` and `FORCE ROW LEVEL SECURITY`, paired with explicit `REVOKE` statements:

| Table | Citizen (Owner) | Guardian (`notified`) | Guardian (`accepted`) | Active Admin |
|---|---|---|---|---|
| `profiles` | `SELECT`, `UPDATE` own (no direct PIN hash edit) | None | None *(name & emergency notes only via `get_accepted_incident_summary` RPC)* | `SELECT` all |
| `guardian_discovery_locations` | None | None | None | None *(server-only)* |
| `emergency_contacts` | Full CRUD own (max 5, unique priority 1..5) | None | None | `SELECT` **only** while citizen has an `'active'` incident |
| `devices` | Full CRUD own | None | None | None |
| `safe_timers` | `SELECT` own | None | None | `SELECT` when linked to incident |
| `incidents` | `SELECT` own *(no direct INSERT/UPDATE/DELETE)* | None | `SELECT` active accepted incident | `SELECT`, `UPDATE` (guarded) |
| `incident_events` | `SELECT` own | None | `SELECT` non-sensitive active lifecycle events | `SELECT` all |
| `guardian_assignments` | `SELECT` on own incidents | `SELECT` own *(respond via RPC)* | `SELECT` own *(withdraw via RPC)* | `SELECT` all |
| `location_updates` | `SELECT`, `INSERT` on own `'active'` incident | None | `SELECT` on accepted `'active'` incident *(no INSERT)* | `SELECT` all |
| `notification_deliveries` | `SELECT` on own incidents | None | None | `SELECT` all |
| `admin_users` | None | None | None | `SELECT` all *(no client writes)* |

---

## 3. Specific Threat Mitigations

1. **Privilege Escalation Prevention:**
   - `admin_users` revokes `INSERT`, `UPDATE`, `DELETE` from `anon` and `authenticated`. Users cannot self-assign admin status.
   - `is_active_admin()` and `is_accepted_guardian()` are `SECURITY DEFINER` with `SET search_path = public` to avoid RLS recursion and search-path hijacking.

2. **Guardian Privacy & Post-Acceptance Isolation:**
   - Guardians have zero `SELECT` access to `profiles` and `emergency_contacts`.
   - `get_accepted_incident_summary()` verifies `is_accepted_guardian(p_incident_id)` and `incidents.status = 'active'` and returns only `full_name`, `emergency_notes`, `emergency_context`, and incident coordinates—never `avatar_url`, `phone_number`, `email`, or emergency contacts.
   - `guardian_discovery_locations` is invisible to Citizens, other Guardians, and the Admin Dashboard.

3. **Safety PIN Security:**
   - PINs (4–6 digits) are hashed server-side via `pgcrypto` `crypt(pin, gen_salt('bf', 10))`.
   - `protect_profile_safety_pin()` blocks direct client writes to `safety_pin_hash`, and `chk_profiles_safety_pin_bcrypt` rejects non-bcrypt strings.
   - Changing an existing PIN via `manage-safety-pin` requires verifying `current_pin` first.

4. **Concurrent Max-5 Emergency Contacts:**
   - `enforce_max_emergency_contacts()` acquires `SELECT 1 FROM public.profiles WHERE id = NEW.user_id FOR UPDATE` before counting existing contacts, serializing concurrent inserts under `READ COMMITTED`.
   - `priority_order BETWEEN 1 AND 5` + `UNIQUE (user_id, priority_order) DEFERRABLE INITIALLY DEFERRED` guarantees at most 5 contacts and zero duplicate priorities while supporting atomic reordering via `reorder_emergency_contacts()`.

5. **Immutable Audit & Incident History:**
   - `incident_events` and `location_updates` reject `UPDATE`/`DELETE` via triggers and use `ON DELETE RESTRICT` foreign keys to `incidents(id)` and `profiles(id)`.
   - `incidents` rejects `DELETE` via `REVOKE DELETE`, RLS, and `prevent_incident_deletion()`.

6. **Admin Emergency Contact Auditing:**
   - Admins can query `emergency_contacts` only for citizens with an `'active'` incident, and `admin-incident-actions` records an immutable `admin_emergency_contacts_accessed` event whenever emergency contacts are retrieved.
