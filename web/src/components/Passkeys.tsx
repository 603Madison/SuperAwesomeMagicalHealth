import { useEffect, useRef, useState } from "react";
import { Fingerprint, KeyRound, Pencil, Plus, Trash2 } from "lucide-react";
import { api, ApiError } from "../lib/api";
import { dayZone } from "../lib/format";
import {
  answerJson, cantAddHere, creationOptions, passkeyErrorText, passkeyLine, passkeyPlace, passkeysUsable, requestOptions, stillConfirmed, suggestedName,
  type AnswerLike,
} from "../lib/passkeys";
import { codeReady, tidyCode } from "../lib/security";
import type { Passkey, PasskeyList, SignedIn } from "../lib/types";
import { Button, ErrorNotice, Field, Modal, Spinner, errorToast, toast, useLoad } from "./ui";

/*
 * Passkeys on the web: signing in with one (a button, and the browser's own suggestion in the
 * username box where it offers that), and Settings › Security › Passkeys (add after confirming it's
 * you, rename, remove). Nothing's offered where the browser can't use them here.
 */

// ---- Signing in ----

/** Asks the browser for a passkey answering [options]; null when the person cancelled. */
async function askForPasskey(publicKey: Record<string, unknown>, signal?: AbortSignal, conditional = false): Promise<Record<string, unknown> | null> {
  const credential = await navigator.credentials.get({
    publicKey: requestOptions(publicKey),
    ...(signal ? { signal } : {}),
    ...(conditional ? { mediation: "conditional" as CredentialMediationRequirement } : {}),
  });
  return credential ? answerJson(credential as unknown as AnswerLike) : null;
}

/**
 * Passkey sign-in for the sign-in page: [signIn] (the button: the username's passkeys if one's
 * typed, else any for this server), and the browser's suggestion in the username box (conditional
 * UI) while the page is open, where it offers that. [onSignedIn] gets the sign-in.
 */
export function usePasskeySignIn(rpId: string | null | undefined, onSignedIn: (s: SignedIn) => void) {
  const usable = passkeysUsable(passkeyPlace(), rpId);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const autofill = useRef<AbortController | null>(null);
  const done = useRef(onSignedIn);
  done.current = onSignedIn;

  // The browser's own suggestion in the username box (autocomplete "username webauthn").
  const startAutofill = async () => {
    const pkc = window.PublicKeyCredential as unknown as { isConditionalMediationAvailable?: () => Promise<boolean> };
    if (!usable || !(await pkc.isConditionalMediationAvailable?.().catch(() => false))) return;
    autofill.current?.abort();
    const controller = new AbortController();
    autofill.current = controller;
    try {
      const options = await api.passkeyOptions();
      const answer = await askForPasskey(options.publicKey, controller.signal, true);
      if (answer && !controller.signal.aborted) done.current(await api.passkeySignIn(options.token, answer));
    } catch (e) {
      if (!controller.signal.aborted) {
        const text = e instanceof ApiError ? e.message : passkeyErrorText(e, false);
        if (text) setError(text);
      }
    }
  };

  useEffect(() => {
    void startAutofill();
    return () => autofill.current?.abort();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [usable]);

  const signIn = async (username?: string) => {
    // One request at a time: the button's takes over from the suggestion's.
    autofill.current?.abort();
    setBusy(true);
    setError(null);
    try {
      const options = await api.passkeyOptions(username?.trim() || undefined);
      const answer = await askForPasskey(options.publicKey);
      if (answer) {
        done.current(await api.passkeySignIn(options.token, answer));
        return;
      }
    } catch (e) {
      const text = e instanceof ApiError ? e.message : passkeyErrorText(e, false);
      if (text) setError(text);
    }
    setBusy(false);
    void startAutofill();
  };

  return { usable, busy, error, signIn, clearError: () => setError(null) };
}

// ---- Settings › Security › Passkeys ----

export function PasskeysPanel({ id = "passkeys", title = "Passkeys" }: { id?: string; title?: string }) {
  const { data, error, loading, reload, setData } = useLoad(() => api.passkeys(), []);
  const [adding, setAdding] = useState(false);
  const [renaming, setRenaming] = useState<Passkey | null>(null);
  const [removing, setRemoving] = useState<Passkey | null>(null);
  const place = passkeyPlace();
  const now = Date.now();
  const cant = data ? cantAddHere(place, data) : null;

  return (
    <section className="panel" id={id} aria-labelledby={`${id}-title`}>
      <h2 id={`${id}-title`}>{title}</h2>
      {error && <ErrorNotice message={error} onRetry={reload} />}
      {!data && loading && <Spinner />}
      {data && !data.available && <p className="muted">{data.why ?? "Passkeys aren't available for this account."}</p>}
      {data?.available && (
        <>
          <p className="muted">
            Sign in with your fingerprint, face or screen lock instead of your password and code. A passkey stays on your device
            (or your password manager), and only works for this server.
          </p>
          {data.passkeys.length > 0 && (
            <ul className="device-list">
              {data.passkeys.map((p) => (
                <li key={p.id} className="device-row">
                  <KeyRound size={20} aria-hidden="true" />
                  <div className="source-text">
                    <div className="source-name">{p.name}</div>
                    <div className="source-sub">{passkeyLine(p, now, dayZone())}</div>
                  </div>
                  <Button variant="ghost" aria-label={`Rename ${p.name}`} onClick={() => setRenaming(p)}><Pencil size={16} /></Button>
                  <Button variant="ghost" aria-label={`Remove ${p.name}`} onClick={() => setRemoving(p)}><Trash2 size={16} /></Button>
                </li>
              ))}
            </ul>
          )}
          {cant ? (
            <p className="notice">{cant}</p>
          ) : (
            <div className="button-row">
              <Button variant={data.passkeys.length ? "tonal" : "primary"} onClick={() => setAdding(true)}><Plus size={18} /> Add a passkey</Button>
            </div>
          )}
          {data.passkeys.length > 0 && <p className="muted small">Your password still works (with your code, if two-factor is on), so removing the last passkey is fine.</p>}
        </>
      )}
      {adding && data && (
        <Modal title="Add a passkey" onClose={() => setAdding(false)}>
          <AddPasskeyFlow list={data} onDone={() => { setAdding(false); reload(); }} onCancel={() => setAdding(false)} />
        </Modal>
      )}
      {renaming && <RenameDialog passkey={renaming} onClose={() => setRenaming(null)} onDone={reload} />}
      {removing && <RemoveDialog passkey={removing} onClose={() => setRemoving(null)} onDone={(list) => { setData(list); toast("Passkey removed"); }} />}
    </section>
  );
}

/**
 * Adding one: confirm it's you (unless this sign-in did lately), name it, then the browser makes it.
 * Also where two-factor is asked for before anything else (pages/TwoFactorRequired.tsx).
 */
export function AddPasskeyFlow({ list, onDone, onCancel }: { list: PasskeyList; onDone: () => void; onCancel?: () => void }) {
  const [confirmed, setConfirmed] = useState(stillConfirmed(list, Date.now()));
  const [name, setName] = useState(suggestedName(navigator.userAgent));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  if (!confirmed) return <ConfirmStep list={list} onConfirmed={() => setConfirmed(true)} onCancel={onCancel} />;

  const add = async () => {
    setBusy(true);
    setError(null);
    try {
      const options = await api.addPasskeyOptions();
      const credential = await navigator.credentials.create({ publicKey: creationOptions(options.publicKey) });
      if (!credential) { setBusy(false); return; }
      const added = await api.addPasskey(options.token, answerJson(credential as unknown as AnswerLike), name);
      toast(`Added "${added.name}"`);
      onDone();
      return;
    } catch (e) {
      if (e instanceof ApiError && e.status === 403) { setConfirmed(false); setBusy(false); return; }
      const text = e instanceof ApiError ? e.message : passkeyErrorText(e, true);
      if (text) setError(text);
    }
    setBusy(false);
  };

  return (
    <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void add(); }}>
      <p className="muted">Your browser or phone will ask to save a passkey for this server. Give it a name you'll recognise.</p>
      <Field label="Name"><input value={name} maxLength={60} onChange={(e) => setName(e.target.value)} autoFocus /></Field>
      {error && <div className="notice notice-error" role="alert">{error}</div>}
      <div className="button-row">
        {onCancel && <Button variant="ghost" type="button" onClick={onCancel}>Cancel</Button>}
        <Button variant="primary" type="submit" busy={busy}><Fingerprint size={18} /> Create the passkey</Button>
      </div>
    </form>
  );
}

/** "It's you": the password (and a code where two-factor is on), or one of the passkeys already here. */
function ConfirmStep({ list, onConfirmed, onCancel }: { list: PasskeyList; onConfirmed: () => void; onCancel?: () => void }) {
  const [password, setPassword] = useState("");
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const withPasskey = list.passkeys.length > 0 && passkeysUsable(passkeyPlace(), list.rpId);
  const ready = password.length > 0 && (!list.confirmNeedsCode || codeReady(code, false) || codeReady(code, true));

  const go = async () => {
    setBusy(true);
    setError(null);
    try {
      await api.confirmForPasskeys({ password, ...(list.confirmNeedsCode ? { code } : {}) });
      onConfirmed();
      return;
    } catch (e) { setError(e instanceof Error ? e.message : String(e)); setCode(""); }
    setBusy(false);
  };
  const usePasskeyInstead = async () => {
    setBusy(true);
    setError(null);
    try {
      const options = await api.confirmPasskeyOptions();
      const answer = await askForPasskey(options.publicKey);
      if (answer) {
        await api.confirmForPasskeys({ token: options.token, credential: answer });
        onConfirmed();
        return;
      }
    } catch (e) {
      const text = e instanceof ApiError ? e.message : passkeyErrorText(e, false);
      if (text) setError(text);
    }
    setBusy(false);
  };

  return (
    <form className="form-stack" onSubmit={(e) => { e.preventDefault(); if (ready) void go(); }}>
      <p className="muted">First, confirm it's you.</p>
      <Field label="Your password"><input type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} autoFocus /></Field>
      {list.confirmNeedsCode && (
        <Field label="A code from your app" help="Or one of your recovery codes.">
          <input autoComplete="one-time-code" autoCapitalize="none" spellCheck={false} value={code} onChange={(e) => setCode(tidyCode(e.target.value, true))} />
        </Field>
      )}
      {error && <div className="notice notice-error" role="alert">{error}</div>}
      <div className="button-row">
        {onCancel && <Button variant="ghost" type="button" onClick={onCancel}>Cancel</Button>}
        <Button variant="primary" type="submit" busy={busy} disabled={!ready}>Continue</Button>
      </div>
      {withPasskey && (
        <button type="button" className="link-btn" disabled={busy} onClick={() => void usePasskeyInstead()}><KeyRound size={14} /> Use a passkey instead</button>
      )}
    </form>
  );
}

function RenameDialog({ passkey, onClose, onDone }: { passkey: Passkey; onClose: () => void; onDone: () => void }) {
  const [name, setName] = useState(passkey.name);
  const [busy, setBusy] = useState(false);
  const go = async () => {
    setBusy(true);
    try { await api.renamePasskey(passkey.id, name); onDone(); onClose(); } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title="Rename passkey" onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={!name.trim()} onClick={() => void go()}>Save</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); if (name.trim()) void go(); }}>
        <Field label="Name"><input value={name} maxLength={60} onChange={(e) => setName(e.target.value)} autoFocus /></Field>
        <button type="submit" hidden />
      </form>
    </Modal>
  );
}

function RemoveDialog({ passkey, onClose, onDone }: { passkey: Passkey; onClose: () => void; onDone: (list: PasskeyList) => void }) {
  const [busy, setBusy] = useState(false);
  const go = async () => {
    setBusy(true);
    try { onDone(await api.removePasskey(passkey.id)); onClose(); } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={`Remove "${passkey.name}"?`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Keep it</Button><Button variant="danger" busy={busy} onClick={() => void go()}><Trash2 size={16} /> Remove</Button></>}>
      <p className="muted">It won't sign in here any more. To tidy up, delete it from the device or password manager that keeps it too.</p>
    </Modal>
  );
}
