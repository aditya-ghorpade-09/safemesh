import { useId, useState, type FormEvent } from "react";
import { AlertCircle, Eye, EyeOff, Lock, Shield } from "lucide-react";

interface LoginFormProps {
  isConfigured: boolean;
  isSubmitting: boolean;
  errorMessage: string | null;
  onSubmit: (email: string, password: string) => Promise<void>;
}

export function LoginForm({
  isConfigured,
  isSubmitting,
  errorMessage,
  onSubmit,
}: LoginFormProps) {
  const emailId = useId();
  const passwordId = useId();
  const emailErrorId = useId();
  const passwordErrorId = useId();
  const headingId = useId();

  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [emailTouched, setEmailTouched] = useState(false);
  const [passwordTouched, setPasswordTouched] = useState(false);

  const emailInvalid =
    emailTouched && (!email.trim() || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim()));
  const passwordInvalid = passwordTouched && password.length < 6;

  async function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setEmailTouched(true);
    setPasswordTouched(true);
    if (!isConfigured || isSubmitting) return;
    if (!email.trim() || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim()) || password.length < 6) {
      return;
    }
    await onSubmit(email, password);
  }

  return (
    <div className="min-h-screen flex items-center justify-center bg-[#0B111E] px-4 py-10">
      <div className="w-full max-w-md rounded-xl border border-slate-800 bg-[#111A2C] p-8 shadow-xl">
        <div className="flex items-center gap-3.5 pb-6 border-b border-slate-800">
          <div className="h-11 w-11 rounded-lg bg-blue-600 text-white flex items-center justify-center shrink-0">
            <Shield className="h-6 w-6" aria-hidden="true" />
          </div>
          <div>
            <p className="text-[11px] font-semibold uppercase tracking-widest text-blue-400">
              SafeMesh Command Centre
            </p>
            <h1 id={headingId} className="text-lg font-semibold text-slate-100">
              Operations &amp; Dispatch Sign-In
            </h1>
          </div>
        </div>

        {!isConfigured && (
          <div
            role="alert"
            className="mt-5 rounded-lg border border-amber-500/30 bg-amber-500/10 p-4 text-xs text-amber-200"
          >
            <p className="font-semibold mb-1">Supabase configuration required</p>
            <p className="text-amber-300/90">
              Configure <code className="font-mono">VITE_SUPABASE_URL</code> and{" "}
              <code className="font-mono">VITE_SUPABASE_ANON_KEY</code> in{" "}
              <code className="font-mono">admin-dashboard/.env</code>. Never embed{" "}
              <code className="font-mono">SUPABASE_SERVICE_ROLE_KEY</code>.
            </p>
          </div>
        )}

        {errorMessage && (
          <div
            role="alert"
            className="mt-5 flex items-start gap-2.5 rounded-lg border border-red-500/35 bg-red-500/10 p-3.5 text-xs text-red-200"
          >
            <AlertCircle className="h-4 w-4 mt-0.5 shrink-0 text-red-400" aria-hidden="true" />
            <span>{errorMessage}</span>
          </div>
        )}

        <form onSubmit={handleSubmit} aria-labelledby={headingId} noValidate className="mt-6 space-y-5">
          <div>
            <label htmlFor={emailId} className="block text-xs font-semibold uppercase tracking-wide text-slate-300 mb-2">
              Operator Email <span aria-hidden="true" className="text-red-400">*</span>
            </label>
            <input
              id={emailId}
              name="email"
              type="email"
              required
              autoComplete="username"
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              enterKeyHint="next"
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              onBlur={() => setEmailTouched(true)}
              aria-invalid={emailInvalid ? "true" : "false"}
              aria-describedby={emailInvalid ? emailErrorId : undefined}
              placeholder="dispatch@safemesh.org"
              className="w-full min-h-11 rounded-lg border border-slate-700 bg-[#0D1526] px-3.5 py-2.5 text-sm text-slate-100 placeholder:text-slate-500"
            />
            {emailInvalid && (
              <p id={emailErrorId} className="mt-1.5 text-xs text-red-400">
                Error: Enter a valid administrator email address.
              </p>
            )}
          </div>

          <div>
            <div className="flex items-center justify-between mb-2">
              <label htmlFor={passwordId} className="block text-xs font-semibold uppercase tracking-wide text-slate-300">
                Password <span aria-hidden="true" className="text-red-400">*</span>
              </label>
              <button
                type="button"
                aria-pressed={showPassword}
                onClick={() => setShowPassword((prev) => !prev)}
                className="inline-flex items-center gap-1 text-xs font-medium text-blue-400 hover:text-blue-300 py-0.5 px-1 rounded"
              >
                {showPassword ? (
                  <>
                    <EyeOff className="h-3.5 w-3.5" aria-hidden="true" />
                    Hide
                  </>
                ) : (
                  <>
                    <Eye className="h-3.5 w-3.5" aria-hidden="true" />
                    Show
                  </>
                )}
              </button>
            </div>
            <input
              id={passwordId}
              name="password"
              type={showPassword ? "text" : "password"}
              required
              minLength={6}
              autoComplete="current-password"
              enterKeyHint="done"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              onBlur={() => setPasswordTouched(true)}
              aria-invalid={passwordInvalid ? "true" : "false"}
              aria-describedby={passwordInvalid ? passwordErrorId : undefined}
              className="w-full min-h-11 rounded-lg border border-slate-700 bg-[#0D1526] px-3.5 py-2.5 text-sm text-slate-100"
            />
            {passwordInvalid && (
              <p id={passwordErrorId} className="mt-1.5 text-xs text-red-400">
                Error: Password must be at least 6 characters.
              </p>
            )}
          </div>

          <button
            type="submit"
            disabled={!isConfigured || isSubmitting}
            className="w-full min-h-11 rounded-lg bg-blue-600 px-4 py-2.5 text-sm font-semibold text-white hover:bg-blue-500 disabled:opacity-60 disabled:cursor-not-allowed transition-colors"
          >
            {isSubmitting ? "Verifying Administrator Access..." : "Sign In to Command Centre"}
          </button>
        </form>

        <div className="mt-6 pt-4 border-t border-slate-800 flex items-start gap-2 text-xs text-slate-400 leading-relaxed">
          <Lock className="h-3.5 w-3.5 mt-0.5 shrink-0 text-slate-500" aria-hidden="true" />
          <span>
            Role verified against <code className="font-mono text-slate-300">public.admin_users</code>{" "}
            and PostgreSQL RLS. Unregistered or non-admin accounts are rejected immediately.
          </span>
        </div>
      </div>
    </div>
  );
}
