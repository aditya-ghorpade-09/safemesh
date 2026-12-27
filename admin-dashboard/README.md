# SafeMesh Admin Dashboard (V1)

React + TypeScript + Vite + Tailwind CSS operator console for SafeMesh.

## Configuration

Copy `.env.example` to `.env` inside `admin-dashboard/` and provide only public Supabase client keys:

```env
VITE_SUPABASE_URL=https://your-project-ref.supabase.co
VITE_SUPABASE_ANON_KEY=your-supabase-anon-key
```

**Never** place `SUPABASE_SERVICE_ROLE_KEY` in `admin-dashboard/.env` or any `VITE_*` variable.

## Development & Build

```bash
npm install
npm run dev
npm run build
```

## Security & RLS Model

- Authentication uses Supabase Auth (`signInWithPassword`) and immediately verifies an active record in `public.admin_users` (`is_active = true`). Non-admin accounts are signed out immediately.
- Reads use `public.incidents`, `public.safe_profiles`, `public.location_updates`, `public.guardian_assignments`, and `public.incident_events` strictly under RLS.
- Active incident actions (`get_emergency_contacts`, `add_note`, `resolve`, `cancel`) invoke the audited `admin-incident-actions` Edge Function.
- `public.guardian_discovery_locations` has `REVOKE ALL` for authenticated users (including admins), so live Guardian discovery coordinates are never exposed to the Admin Dashboard.
