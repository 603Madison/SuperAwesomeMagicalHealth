import { useEffect, useState } from "react";
import { Copy, Download, ShieldCheck } from "lucide-react";
import { api, saveFile } from "../lib/api";
import { codeReady, groupSecret, recoveryCodesFile, tidyCode } from "../lib/security";
import { useSession } from "../lib/session";
import type { TwoFactorSetup } from "../lib/types";
import { QrCode } from "./QrCode";
import { Button, ErrorNotice, Field, Spinner, errorToast, toast } from "./ui";

/*
 * Setting up two-factor sign-in (Settings › Security, and the page that asks for it first when the
 * admin requires it): a QR code to scan, made here in the browser, with the key for typing in; the
 * first code to confirm; then the recovery codes, shown this once, to copy or download.
 */

/** Set up, confirm, then the codes. [onDone] once the codes have been seen. */
export function TwoFactorSetupFlow({ onDone, onCancel }: { onDone: () => void; onCancel?: () => void }) {
  const [setup, setSetup] = useState<TwoFactorSetup | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const [codes, setCodes] = useState<string[] | null>(null);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let live = true;
    setFailed(null);
    api.setUpTwoFactor().then((s) => { if (live) setSetup(s); }, (e) => { if (live) setFailed(e instanceof Error ? e.message : String(e)); });
    return () => { live = false; };
  }, [attempt]);

  if (codes) return <RecoveryCodesShown codes={codes} onDone={onDone} doneLabel="Done" />;
  if (failed) return <ErrorNotice message={failed} onRetry={() => setAttempt((n) => n + 1)} />;
  if (!setup) return <Spinner />;
  return <ScanAndConfirm setup={setup} onConfirmed={setCodes} onCancel={onCancel} />;
}

function ScanAndConfirm({ setup, onConfirmed, onCancel }: { setup: TwoFactorSetup; onConfirmed: (codes: string[]) => void; onCancel?: () => void }) {
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const confirm = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!codeReady(code, false)) return;
    setBusy(true);
    setError(null);
    try {
      onConfirmed((await api.confirmTwoFactor(code)).codes);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      setCode("");
      setBusy(false);
    }
  };
  return (
    <div className="tf-setup">
      <div className="tf-step">
        <span className="tf-step-n" aria-hidden="true">1</span>
        <span className="tf-step-text">
          <span className="tf-step-title">Scan this with an authenticator app</span>
          <span className="muted small">Any app that makes sign-in codes works: 2FAS, Aegis, Google Authenticator, 1Password and others.</span>
        </span>
      </div>
      <div className="tf-scan">
        <QrCode text={setup.otpauthUri} label={`QR code to add ${setup.issuer} (${setup.accountName}) to an authenticator app`} />
        <div className="tf-manual">
          <span className="field-label">Can't scan it? Type this key in</span>
          <div className="copy-row tf-secret">
            <code aria-label="Key">{groupSecret(setup.secret)}</code>
            <Button variant="ghost" onClick={() => { void navigator.clipboard?.writeText(setup.secret); toast("Key copied"); }}><Copy size={16} /> Copy</Button>
          </div>
          <span className="field-help">
            Account: {setup.accountName} · {setup.issuer}. Time-based, {setup.digits} digits, every {setup.periodSeconds} seconds ({setup.algorithm}).
          </span>
        </div>
      </div>
      <div className="tf-step">
        <span className="tf-step-n" aria-hidden="true">2</span>
        <span className="tf-step-text">
          <span className="tf-step-title">Type the code it shows</span>
          <span className="muted small">It changes every {setup.periodSeconds} seconds; the one showing now is fine.</span>
        </span>
      </div>
      <form className="form-stack" onSubmit={confirm}>
        <Field label="Code">
          <input inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={7} placeholder="123456" className="code-input"
            value={code} onChange={(e) => setCode(tidyCode(e.target.value, false))} aria-invalid={error ? true : undefined} />
        </Field>
        {error && <div className="notice notice-error" role="alert">{error}</div>}
        <div className="button-row">
          <Button variant="primary" busy={busy} disabled={!codeReady(code, false)} type="submit"><ShieldCheck size={18} /> Turn on</Button>
          {onCancel && <Button variant="ghost" onClick={onCancel}>Not now</Button>}
        </div>
      </form>
    </div>
  );
}

/** The recovery codes, this once: copy them, or save them as a file, before going on. */
export function RecoveryCodesShown({ codes, onDone, doneLabel }: { codes: string[]; onDone: () => void; doneLabel: string }) {
  const user = useSession((s) => s.user);
  const server = useSession((s) => s.config?.serverName) ?? "SuperAwesomeMagicalHealth";
  const text = recoveryCodesFile(codes, server, user?.username ?? "you", new Date());
  return (
    <div className="tf-codes">
      <div className="notice notice-ok" role="status">Two-factor sign-in is on.</div>
      <h3>Your recovery codes</h3>
      <p className="muted">
        If you lose your phone, each of these signs you in once in place of a code. They're shown only now: keep them somewhere safe,
        apart from your phone, like a password manager or a printed page.
      </p>
      <ul className="tf-code-list" aria-label="Recovery codes">
        {codes.map((c) => <li key={c}><code>{c}</code></li>)}
      </ul>
      <div className="button-row">
        <Button onClick={() => { void navigator.clipboard?.writeText(codes.join("\n")).then(() => toast("Codes copied"), errorToast); }}><Copy size={16} /> Copy</Button>
        <Button onClick={() => saveFile(new Blob([text], { type: "text/plain" }), `${server.replace(/[^\w.-]+/g, "-")}-recovery-codes.txt`)}><Download size={16} /> Download .txt</Button>
        <Button variant="primary" onClick={onDone}>{doneLabel}</Button>
      </div>
    </div>
  );
}
