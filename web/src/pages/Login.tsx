import { useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { ArrowLeft, Fingerprint, KeyRound, LogIn, ShieldCheck } from "lucide-react";
import { api, ApiError } from "../lib/api";
import { PASSKEY_SIGN_IN, passkeyNeededOf } from "../lib/passkeys";
import { safeReturn } from "../lib/paths";
import { codeReady, codeRefusal, secondStepOf, tidyCode } from "../lib/security";
import { usePasskeySignIn } from "../components/Passkeys";
import { session, useSession } from "../lib/session";
import type { SecondStep } from "../lib/types";
import { Button, Field } from "../components/ui";

/**
 * Signing in: single sign-on, or a username and password. With two-factor on, the server answers
 * the password with a second step (401 SecondStepNeeded) and nothing is signed in yet: then a code
 * from the person's app, or a recovery code instead. A wrong code stays on the step; the step running
 * out (401) goes back to the password.
 */
export function Login() {
  const config = useSession((s) => s.config);
  const [params] = useSearchParams();
  const navigate = useNavigate();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(params.get("error"));
  const [showPassword, setShowPassword] = useState(false);
  const [step, setStep] = useState<SecondStep | null>(null);
  const returnTo = safeReturn(params.get("return"));
  const passwordForm = config?.localLogin || showPassword || !config?.oidc;
  // Passkeys, where this browser can use them here: a button, and the browser's suggestion in the username box.
  const passkey = usePasskeySignIn(config?.localLogin ? config.passkeyRpId : null, (signed) => {
    session.signedIn(signed);
    navigate(returnTo, { replace: true });
  });
  const [passkeyNeeded, setPasskeyNeeded] = useState(false);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    passkey.clearError();
    try {
      session.signedIn(await api.login(username, password));
      navigate(returnTo, { replace: true });
    } catch (err) {
      const second = err instanceof ApiError && err.status === 401 ? secondStepOf(err.body) : null;
      if (second) {
        setStep(second);
        setPassword("");
      } else {
        // Two-factor is asked for, and this person's second factor is a passkey: the password alone won't do.
        setPasskeyNeeded(err instanceof ApiError && passkeyNeededOf(err.body));
        setError(err instanceof Error ? err.message : String(err));
      }
      setBusy(false);
    }
  };

  if (step) {
    return (
      <CodeStep step={step} onSignedIn={() => navigate(returnTo, { replace: true })}
        onBack={(message) => { setStep(null); setError(message); }} />
    );
  }

  return (
    <div className="login-page">
      <div className="login-card">
        <img src="/icon.svg" alt="" className="login-logo" width={72} height={72} />
        <h1>{config?.serverName ?? "SuperAwesomeMagicalHealth"}</h1>
        <p className="login-sub">Your health, your server</p>
        {(error ?? passkey.error) && <div className="notice notice-error" role="alert">{error ?? passkey.error}</div>}
        {config?.oidc && (
          <Button variant="primary" className="wide" onClick={() => { window.location.href = `/api/auth/oidc/start?return=${encodeURIComponent(returnTo)}`; }}>
            <LogIn size={18} /> {config.oidc.label}
          </Button>
        )}
        {config?.oidc && passwordForm && <div className="divider"><span>or</span></div>}
        {passwordForm ? (
          <form onSubmit={submit} className="login-form">
            <Field label="Username">
              {/* "webauthn": the browser may suggest a passkey here (conditional UI). */}
              <input autoFocus={!config?.oidc} autoComplete={passkey.usable ? "username webauthn" : "username"} value={username} onChange={(e) => setUsername(e.target.value)} required />
            </Field>
            <Field label="Password">
              <input type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required />
            </Field>
            <Button variant={config?.oidc || passkeyNeeded ? "tonal" : "primary"} className="wide" busy={busy} type="submit">Sign in</Button>
            {passkey.usable && (
              <Button variant={passkeyNeeded ? "primary" : "ghost"} className="wide" type="button" busy={passkey.busy} onClick={() => { setError(null); void passkey.signIn(username); }}>
                <Fingerprint size={18} /> {PASSKEY_SIGN_IN}
              </Button>
            )}
            <p className="login-hint">Forgotten your password? Ask your admin to start a reset. You'll choose a new one yourself.</p>
          </form>
        ) : (
          // The break-glass admin can always sign in with a password.
          <button className="link-btn" onClick={() => setShowPassword(true)}><KeyRound size={14} /> Sign in with a password (admins)</button>
        )}
        {config && <p className="login-version">Server {config.version}</p>}
      </div>
    </div>
  );
}

/** The second step: six digits from the authenticator app, or one of the recovery codes. */
function CodeStep({ step, onSignedIn, onBack }: { step: SecondStep; onSignedIn: () => void; onBack: (message: string | null) => void }) {
  const offersRecovery = step.methods.includes("RECOVERY_CODE");
  const [recovery, setRecovery] = useState(!step.methods.includes("TOTP") && offersRecovery);
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!codeReady(code, recovery)) return;
    setBusy(true);
    setError(null);
    try {
      session.signedIn(await api.loginCode(step.token, code));
      onSignedIn();
    } catch (err) {
      const refusal = codeRefusal(err instanceof ApiError ? err.status : 0, err instanceof Error ? err.message : undefined);
      if (refusal.back) { onBack(refusal.message); return; }
      setError(refusal.message);
      setCode("");
      setBusy(false);
    }
  };

  const swap = () => { setRecovery(!recovery); setCode(""); setError(null); };

  return (
    <div className="login-page">
      <div className="login-card">
        <span className="connect-icon" aria-hidden="true"><ShieldCheck size={36} /></span>
        <h1>{recovery ? "Enter a recovery code" : "Enter your code"}</h1>
        <p className="login-sub">
          {recovery
            ? "One of the codes you saved when you set up two-factor sign-in. Each works once."
            : "Open your authenticator app and type the 6-digit code it shows for this server."}
        </p>
        {error && <div className="notice notice-error" role="alert">{error}</div>}
        <form onSubmit={submit} className="login-form">
          {recovery ? (
            <Field label="Recovery code">
              <input key="recovery" autoFocus autoComplete="off" autoCapitalize="none" spellCheck={false} placeholder="abcde-fghjk" className="code-input is-recovery"
                value={code} onChange={(e) => setCode(tidyCode(e.target.value, true))} required />
            </Field>
          ) : (
            <Field label="Code">
              <input key="totp" autoFocus inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={7} placeholder="123456" className="code-input"
                value={code} onChange={(e) => setCode(tidyCode(e.target.value, false))} required />
            </Field>
          )}
          <Button variant="primary" className="wide" busy={busy} disabled={!codeReady(code, recovery)} type="submit">Sign in</Button>
        </form>
        {offersRecovery && step.methods.includes("TOTP") && (
          <button type="button" className="link-btn" onClick={swap}>{recovery ? "Use a code from your app instead" : "Use a recovery code instead"}</button>
        )}
        <button type="button" className="link-btn" onClick={() => onBack(null)}><ArrowLeft size={14} /> Back to your password</button>
      </div>
    </div>
  );
}
