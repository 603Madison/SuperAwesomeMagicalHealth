import { useEffect, useState } from "react";
import { CircleCheck, KeyRound, LogIn, ShieldCheck } from "lucide-react";
import { api, ApiError } from "../lib/api";
import { newPasswordProblem, resetToken } from "../lib/reset";
import { codeReady, tidyCode } from "../lib/security";
import type { ResetCheck, ResetDone } from "../lib/types";
import { Button, Field, Spinner } from "../components/ui";

/**
 * The set-up and reset page (/reset#<token>): a new account's set-up link ("Choose your password"),
 * or a reset an admin started, and the person chooses their password here, twice. Where two-factor is on and the admin didn't say it was lost, a current
 * code or a recovery code is asked too, so holding the link alone gets nobody in. The token comes
 * from after the #, and the address is tidied at once so it doesn't stay in the browser's history.
 */
export function ResetPassword() {
  const [token] = useState(() => resetToken(window.location.hash));
  const [check, setCheck] = useState<ResetCheck | null>(null);
  const [problem, setProblem] = useState<string | null>(token ? null : "This link isn't whole. Open the reset link again, or ask your admin for a new one.");
  const [done, setDone] = useState<ResetDone | null>(null);

  useEffect(() => {
    if (window.location.hash) window.history.replaceState(null, "", "/reset");
    if (!token) return;
    api.resetCheck(token).then(setCheck, (e) => setProblem(e instanceof Error ? e.message : String(e)));
  }, [token]);

  if (done) return <Finished done={done} />;
  return (
    <div className="login-page">
      <div className="login-card">
        <span className="connect-icon" aria-hidden="true"><KeyRound size={36} /></span>
        <h1>{check?.purpose === "SET_UP" ? "Choose your password" : "Choose a new password"}</h1>
        {problem && (
          <>
            <div className="notice notice-error" role="alert">{problem}</div>
            <Button className="wide" onClick={() => window.location.assign("/login")}><LogIn size={18} /> Go to sign in</Button>
          </>
        )}
        {!problem && !check && <Spinner />}
        {check && token && <ResetForm token={token} check={check} onDone={setDone} />}
      </div>
    </div>
  );
}

function ResetForm({ token, check, onDone }: { token: string; check: ResetCheck; onDone: (d: ResetDone) => void }) {
  const [password, setPassword] = useState("");
  const [again, setAgain] = useState("");
  const [code, setCode] = useState("");
  const [recovery, setRecovery] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const passwordProblem = newPasswordProblem(password, again);
  const ready = passwordProblem == null && (!check.needsCode || codeReady(code, recovery));
  const until = new Date(check.expiresAt).toLocaleString(undefined, { month: "short", day: "numeric", hour: "numeric", minute: "2-digit" });
  const setUp = check.purpose === "SET_UP";

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!ready) return;
    setBusy(true);
    setError(null);
    try {
      onDone(await api.finishReset(token, password, check.needsCode ? code : undefined));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      if (err instanceof ApiError && err.status === 400) setCode("");
      setBusy(false);
    }
  };

  return (
    <>
      <p className="login-sub">
        {setUp ? `Welcome, ${check.displayName}. Your username is ${check.username}.` : `For ${check.displayName} (${check.username}).`} This link works once, until {until}.
      </p>
      {check.lostTwoFactor && (
        <div className="notice">Two-factor sign-in is turned off with this reset, since you've lost it. When you next sign in, you'll set it up again before anything else.</div>
      )}
      {error && <div className="notice notice-error" role="alert">{error}</div>}
      <form onSubmit={submit} className="login-form">
        <input type="text" autoComplete="username" value={check.username} readOnly hidden />
        <Field label={setUp ? "Password" : "New password"} help="At least 8 characters. Only you will know it.">
          <input type="password" autoComplete="new-password" autoFocus value={password} onChange={(e) => setPassword(e.target.value)} minLength={8} required />
        </Field>
        <Field label="The same again" help={password.length >= 8 && again.length > 0 && passwordProblem ? passwordProblem : undefined}>
          <input type="password" autoComplete="new-password" value={again} onChange={(e) => setAgain(e.target.value)} required />
        </Field>
        {check.needsCode && (
          recovery ? (
            <Field label="A recovery code" help="One of the codes you saved when you set up two-factor sign-in.">
              <input key="recovery" autoComplete="off" autoCapitalize="none" spellCheck={false} placeholder="abcde-fghjk" className="code-input is-recovery"
                value={code} onChange={(e) => setCode(tidyCode(e.target.value, true))} required />
            </Field>
          ) : (
            <Field label="Code from your authenticator app" help="Two-factor sign-in stays on, so the reset needs it too.">
              <input key="totp" inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={7} placeholder="123456" className="code-input"
                value={code} onChange={(e) => setCode(tidyCode(e.target.value, false))} required />
            </Field>
          )
        )}
        <Button variant="primary" className="wide" busy={busy} disabled={!ready} type="submit"><ShieldCheck size={18} /> {setUp ? "Save my password" : "Save my new password"}</Button>
      </form>
      {check.needsCode && (
        <button type="button" className="link-btn" onClick={() => { setRecovery(!recovery); setCode(""); }}>
          {recovery ? "Use a code from your app instead" : "Use a recovery code instead"}
        </button>
      )}
      {!setUp && <p className="login-hint">Saving it signs you out everywhere, so only your new password works from now on.</p>}
    </>
  );
}

function Finished({ done }: { done: ResetDone }) {
  return (
    <div className="login-page">
      <div className="login-card">
        <span className="connect-icon" aria-hidden="true"><CircleCheck size={36} /></span>
        {done.purpose === "SET_UP" ? (
          <>
            <h1>Your password is set</h1>
            <p className="login-sub">You're all set. Sign in as {done.username} with it.</p>
          </>
        ) : (
          <>
            <h1>Your password is changed</h1>
            <p className="login-sub">
              You've been signed out everywhere. Sign in as {done.username} with your new password
              {done.twoFactorSetupNext ? ", then set up two-factor sign-in again." : "."}
            </p>
          </>
        )}
        <Button variant="primary" className="wide" onClick={() => window.location.assign("/login")}><LogIn size={18} /> Sign in</Button>
      </div>
    </div>
  );
}
