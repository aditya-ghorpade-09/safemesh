# SafeMesh Android Application (Phase 2+)

This directory is reserved for the **SafeMesh Android application** (Kotlin + Jetpack Compose).

## Phase 1 Status

- Directory initialized for Phase 1 architecture alignment.
- No Android UI screens or application code are implemented yet (scheduled for Phase 2).

## Security Rules for Upcoming Implementation

- Store only `SUPABASE_URL` and `SUPABASE_ANON_KEY` in client configuration (`local.properties` / `BuildConfig` — never commit secrets).
- **Never** embed `SUPABASE_SERVICE_ROLE_KEY` or Firebase service account keys in the Android app.
- Use `AlarmManager` (`setExactAndAllowWhileIdle`) as the primary Safe Timer mechanism, persisted via `EncryptedSharedPreferences` / DataStore and restored on `BOOT_COMPLETED`.
- Record SMS attempts locally with idempotency key `sms:<incident_id>:<emergency_contact_id>` before calling `SmsManager.sendTextMessage()`.
