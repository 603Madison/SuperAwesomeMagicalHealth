import { useEffect, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { Check, Copy, Download, KeyRound, LockKeyhole, LockKeyholeOpen, Monitor, RefreshCw, Smartphone, X } from "lucide-react";
import { api, saveFile } from "../lib/api";
import { dayZone } from "../lib/format";
import {
  GROUP_LENGTH, OWN_KEY_SECTION, awayNote, deviceLine, formatRecoveryKey, groupLabel, groupsMatch, groupsReady, progressNote, progressPercent,
  recoveryGroups, recoveryKeyFile, recoveryKeyFileName, recoveryKeyReady, recoveryLine, showSection, stateLine, tidyGroup, tidyRecoveryKey,
  waitingText, type LockKind,
} from "../lib/ownKey";
import { ago } from "../lib/security";
import { session, useSession } from "../lib/session";
import type { KeyDeviceRequest, OwnKeySetup, OwnKeyStatus } from "../lib/types";
import { Button, ErrorNotice, Field, LockedNotice, Modal, PageHeader, Spinner, errorToast, toast, useLoad } from "./ui";

/*
 * Your own key (docs/API.md "Your own key"): the banner while this sign-in waits for it (with the
 * recovery key), the one-time offer after the first-run notice, Security's section (turning it on
 * with the recovery key shown once and two groups typed back, progress, a new recovery key,
 * turning it off, what waits for a device, sign-ins waiting for approval), and approving one from
 * Today's Right now. Only ever the person's own: none of it goes through a share.
 */

const errorText = (e: unknown) => (e instanceof Error ? e.message : String(e));

// ---- This sign-in, waiting for the key ----

/** How often a waiting sign-in asks whether it's been approved. */
const CHECK_MS = 15_000;

/**
 * Above every page while this sign-in waits for the key (Me.locked): calm, with the two ways on.
 * It checks every little while (and when the tab comes back) whether a signed-in device approved
 * it, and everything loads again once it has.
 */
export function LockedBanner() {
  const locked = useSession((s) => s.locked);
  const location = useLocation();
  // Security says it in its own section, with the same button.
  const onSecurity = location.pathname === "/settings" && location.hash === "#security";
  useEffect(() => {
    if (!locked) return;
    const check = () => { if (document.visibilityState === "visible") void session.refresh(); };
    const timer = window.setInterval(check, CHECK_MS);
    document.addEventListener("visibilitychange", check);
    return () => { window.clearInterval(timer); document.removeEventListener("visibilitychange", check); };
  }, [locked]);
  if (!locked || onSecurity) return null;
  return (
    <section className="locked-banner" role="region" aria-labelledby="locked-banner-title">
      <span className="locked-banner-icon" aria-hidden="true"><LockKeyhole size={20} /></span>
      <div className="locked-banner-text">
        <h2 id="locked-banner-title" className="locked-banner-title">This device is waiting for your key</h2>
        <p>Approve it from a device that's signed in, or enter your recovery key. Until then, what's locked stays hidden here.</p>
      </div>
      <Button variant="primary" className="locked-banner-btn" onClick={() => session.askForKey()}><KeyRound size={16} /> Enter recovery key</Button>
    </section>
  );
}

/** The recovery key's dialog, wherever it was asked for (the banner, a locked area, Security). */
export function RecoveryKeyHost() {
  const asking = useSession((s) => s.askingKey);
  if (!asking) return null;
  return <RecoveryKeyDialog onClose={() => session.askForKey(false)} />;
}

function RecoveryKeyDialog({ onClose }: { onClose: () => void }) {
  const [key, setKey] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const ready = recoveryKeyReady(key);
  const go = async () => {
    if (!ready) return;
    setBusy(true);
    setError(null);
    try {
      await api.unlockOwnKey(tidyRecoveryKey(key));
      session.keyArrived();
      toast("Unlocked. Your data is back on this device.");
    } catch (e) { setError(errorText(e)); setBusy(false); }
  };
  const typed = tidyRecoveryKey(key).length;
  return (
    <Modal title="Enter your recovery key" onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={!ready} onClick={() => void go()}>Unlock</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void go(); }}>
        <p className="muted">The one you saved when you turned on your own key: eight groups of four letters and numbers.</p>
        <Field label="Recovery key" help={typed > 0 && !ready ? `${typed} of 32 so far. Spaces and dashes don't matter.` : "Spaces and dashes don't matter."}>
          <textarea className="code-input is-recovery recovery-key-input" rows={2} autoComplete="off" autoCapitalize="characters" spellCheck={false} autoFocus
            placeholder="XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX" value={key} onChange={(e) => setKey(e.target.value)}
            onKeyDown={(e) => { if (e.key === "Enter") { e.preventDefault(); void go(); } }} />
        </Field>
        {error && <div className="notice notice-error" role="alert">{error}</div>}
        <p className="muted small">Or approve this device from one that's signed in: Settings › Security there.</p>
      </form>
    </Modal>
  );
}

// ---- The one-time offer ----

/** After the first-run notice, once (Me.offerOwnKey): what it is in a line, then Set it up or Not now. */
export function OwnKeyOffer() {
  const offer = useSession((s) => s.offerOwnKey && !s.notice && !s.locked && s.ownKey === "OFF");
  const navigate = useNavigate();
  if (!offer) return null;
  return (
    <section className="first-notice own-key-offer" role="region" aria-labelledby="own-key-offer-title">
      <span className="first-notice-icon" aria-hidden="true"><LockKeyhole size={20} /></span>
      <div className="first-notice-text">
        <h2 id="own-key-offer-title" className="first-notice-title">Lock your data with your own key?</h2>
        <p>Only your signed-in devices could open your diary, medications, records and more, so an admin can't. You'd keep a recovery key safe.</p>
      </div>
      <div className="own-key-offer-actions">
        <Button variant="ghost" onClick={() => void session.offerSeen()}>Not now</Button>
        <Button variant="primary" onClick={() => { void session.offerSeen(); navigate("/settings#security", { state: { ownKey: "start" } }); }}>Tell me more</Button>
      </div>
    </section>
  );
}

// ---- Security › Your own key ----

/** How often the section checks on turning it on or off. */
const PROGRESS_MS = 3000;

/** Security's section around it, as its others are. */
function Section({ title, children }: { title: string; children: React.ReactNode }) {
  return <section className="panel own-key-panel" id={OWN_KEY_SECTION} aria-labelledby={`${OWN_KEY_SECTION}-title`}><h2 id={`${OWN_KEY_SECTION}-title`}>{title}</h2>{children}</section>;
}

export function OwnKeyPanel({ title }: { title: string }) {
  const location = useLocation();
  const navigate = useNavigate();
  const { data: status, error, loading, reload, setData } = useLoad(() => api.ownKey(), []);
  const [setup, setSetup] = useState<"on" | "recovery" | null>(null);
  const [turningOff, setTurningOff] = useState(false);
  const locked = useSession((s) => s.locked);

  // From the offer: straight into turning it on.
  useEffect(() => {
    const state = location.state as { ownKey?: string } | null;
    if (state?.ownKey === "start" && status?.available && status.state === "OFF" && status.unlocked) {
      setSetup("on");
      navigate(`${location.pathname}${location.hash}`, { replace: true, state: null });
    }
  }, [location, navigate, status]);

  // While it turns on or off: its progress, every few seconds.
  const moving = status?.state === "TURNING_ON" || status?.state === "TURNING_OFF";
  useEffect(() => {
    if (!moving) return;
    const t = window.setTimeout(reload, PROGRESS_MS);
    return () => window.clearTimeout(t);
  }, [moving, status, reload]);
  useEffect(() => { if (status) session.setOwnKey(status.state); }, [status?.state]); // eslint-disable-line react-hooks/exhaustive-deps

  if (error) return <Section title={title}><ErrorNotice message={error} onRetry={reload} /></Section>;
  if (!status) return <Section title={title}>{loading && <Spinner />}</Section>;
  if (!showSection(status)) {
    return <Section title={title}><p className="muted">{status.unavailableReason ?? "Only for accounts that sign in through single sign-on."}</p></Section>;
  }
  const zone = dayZone();
  const on = status.state !== "OFF";
  const pct = progressPercent(status.progress);
  const note = progressNote(status.state);
  const waiting = waitingText(status);
  const recovery = recoveryLine(status, zone);
  const done = (next: OwnKeyStatus) => { setData(next); session.setOwnKey(next.state); };

  if (!status.unlocked || locked) {
    return (
      <Section title={title}>
        <div className="tf-state">
          <span className="tf-state-icon" aria-hidden="true"><LockKeyhole size={22} /></span>
          <span className="tf-state-text">
            <span className="tf-state-title">This device is waiting for your key</span>
            <span className="muted small">Approve it from a device that's signed in, or enter your recovery key.</span>
          </span>
        </div>
        <div className="button-row">
          <Button variant="primary" onClick={() => session.askForKey()}><KeyRound size={16} /> Enter recovery key</Button>
        </div>
      </Section>
    );
  }

  return (
    <Section title={title}>
      <div className={`tf-state ${on ? "is-on" : ""}`}>
        <span className="tf-state-icon" aria-hidden="true">{on ? <LockKeyhole size={22} /> : <LockKeyholeOpen size={22} />}</span>
        <span className="tf-state-text">
          <span className="tf-state-title">{stateLine(status, zone)}</span>
          <span className="muted small">
            {status.state === "OFF"
              ? "Your sealed data is locked with the server's key, like everyone's. With your own key, only your signed-in devices can open it, so an admin can't."
              : note ?? recovery ?? "Only your signed-in devices can open your sealed data."}
          </span>
        </span>
      </div>
      {moving && (
        <div className="own-key-progress" role="progressbar" aria-label={stateLine(status, zone)} aria-valuemin={0} aria-valuemax={100} aria-valuenow={pct ?? undefined}>
          <span style={{ width: `${pct ?? 4}%` }} />
        </div>
      )}

      <div className="own-key-covers">
        <p><strong>What it covers.</strong> {status.covers}</p>
        <p className="muted small">{status.notCovered}</p>
      </div>

      {status.state !== "OFF" && (
        <>
          {waiting && <p className="notice notice-warn" role="status">{waiting}</p>}
          <p className="muted small">{awayNote(status.cacheHours)}</p>
          <WaitingDevices devices={status.devices} onChanged={done} />
        </>
      )}

      <div className="button-row">
        {status.state === "OFF" && <Button variant="primary" onClick={() => setSetup("on")}><LockKeyhole size={18} /> Turn on</Button>}
        {status.state === "ON" && (
          <>
            <Button onClick={() => setSetup("recovery")}><RefreshCw size={16} /> New recovery key</Button>
            <Button variant="ghost" onClick={() => setTurningOff(true)}><LockKeyholeOpen size={16} /> Turn off</Button>
          </>
        )}
      </div>
      {setup && (
        <SetUpDialog recovery={setup === "recovery"} covers={status} onClose={() => setSetup(null)}
          onDone={(next) => {
            done(next);
            toast(setup === "recovery" ? "Your new recovery key works now. The old one doesn't." : "Your own key is on. Your data is being locked with it now.");
            setSetup(null);
          }} />
      )}
      {turningOff && <TurnOffDialog onClose={() => setTurningOff(false)} onDone={(next) => { done(next); setTurningOff(false); toast("Turning off your own key"); }} />}
    </Section>
  );
}

/** Sign-ins waiting for the key: approve, or "Not me" (signs it out). */
function WaitingDevices({ devices, onChanged }: { devices: KeyDeviceRequest[]; onChanged: (s: OwnKeyStatus) => void }) {
  const [busy, setBusy] = useState<string | null>(null);
  if (devices.length === 0) return null;
  const act = async (d: KeyDeviceRequest, approve: boolean) => {
    setBusy(d.id + (approve ? ":yes" : ":no"));
    try {
      onChanged(approve ? await api.approveKeyDevice(d.id) : await api.turnAwayKeyDevice(d.id));
      toast(approve ? `${d.device} has your key now` : `${d.device} is signed out`);
    } catch (e) { errorToast(e); }
    setBusy(null);
  };
  return (
    <div className="own-key-devices">
      <h3>Waiting for your key</h3>
      <ul className="device-list">
        {devices.map((d) => (
          <li key={d.id} className="device-row">
            <DeviceIcon d={d} />
            <div className="source-text">
              <div className="source-name">{d.device}</div>
              <div className="source-sub">{deviceLine(d, ago(d.at, Date.now(), dayZone()))}</div>
            </div>
            <div className="own-key-device-actions">
              <Button variant="ghost" busy={busy === `${d.id}:no`} disabled={busy != null} onClick={() => void act(d, false)} aria-label={`Not me: sign out ${d.device}`}><X size={16} /> Not me</Button>
              <Button variant="primary" busy={busy === `${d.id}:yes`} disabled={busy != null} onClick={() => void act(d, true)} aria-label={`Approve ${d.device}`}><Check size={16} /> Approve</Button>
            </div>
          </li>
        ))}
      </ul>
      <p className="muted small">Approve only what you signed in on yourself. "Not me" signs it out.</p>
    </div>
  );
}

const DeviceIcon = ({ d }: { d: Pick<KeyDeviceRequest, "kind"> }) => (d.kind === "APP" ? <Smartphone size={20} aria-hidden="true" /> : <Monitor size={20} aria-hidden="true" />);

type Step = "trade-offs" | "key" | "confirm";

/**
 * Turning it on (the trade-offs, then the recovery key shown once, then two of its groups typed
 * back), or a new recovery key (the key, then its groups). Nothing is saved until the groups match.
 */
function SetUpDialog({ recovery, covers, onClose, onDone }: {
  recovery: boolean; covers: Pick<OwnKeyStatus, "covers" | "notCovered">; onClose: () => void; onDone: (s: OwnKeyStatus) => void;
}) {
  const [setup, setSetup] = useState<OwnKeySetup | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [step, setStep] = useState<Step>(recovery ? "key" : "trade-offs");
  useEffect(() => {
    let gone = false;
    setFailed(null);
    api.startOwnKey().then((s) => { if (!gone) setSetup(s); }, (e) => { if (!gone) setFailed(errorText(e)); });
    return () => { gone = true; };
  }, [attempt]);
  const title = recovery ? "New recovery key" : "Lock your data with your own key";
  if (!setup) {
    return (
      <Modal title={title} onClose={onClose}>
        {failed ? <ErrorNotice message={failed} onRetry={() => setAttempt((n) => n + 1)} /> : <Spinner />}
      </Modal>
    );
  }
  const steps: Step[] = recovery ? ["key", "confirm"] : ["trade-offs", "key", "confirm"];
  const n = steps.indexOf(step) + 1;
  const subtitle = `Step ${n} of ${steps.length}`;
  if (step === "trade-offs") {
    return (
      <Modal title={title} subtitle={subtitle} onClose={onClose} className="own-key-modal"
        footer={<><Button variant="ghost" onClick={onClose}>Not now</Button><Button variant="primary" onClick={() => setStep("key")}>I understand, go on</Button></>}>
        <TradeOffs setup={setup} covers={covers} />
      </Modal>
    );
  }
  if (step === "key") {
    return (
      <Modal title={title} subtitle={subtitle} onClose={onClose} className="own-key-modal"
        footer={<>{!recovery && <Button variant="ghost" onClick={() => setStep("trade-offs")}>Back</Button>}<Button variant="primary" onClick={() => setStep("confirm")}>I've saved it</Button></>}>
        <RecoveryKeyShown setup={setup} />
      </Modal>
    );
  }
  return <ConfirmStep setup={setup} title={title} subtitle={subtitle} onBack={() => setStep("key")} onClose={onClose} onDone={onDone} />;
}

function TradeOffs({ setup, covers }: { setup: OwnKeySetup; covers: Pick<OwnKeyStatus, "covers" | "notCovered"> }) {
  return (
    <div className="form-stack own-key-tradeoffs">
      <p className="muted">Before you turn it on, what changes:</p>
      <ul className="own-key-list">
        {setup.tradeOffs.map((t) => <li key={t}>{t}</li>)}
      </ul>
      <div className="own-key-covers">
        <p><strong>What it covers.</strong> {covers.covers}</p>
        <p className="muted small">{covers.notCovered}</p>
      </div>
    </div>
  );
}

function RecoveryKeyShown({ setup }: { setup: OwnKeySetup }) {
  const user = useSession((s) => s.user);
  const server = useSession((s) => s.config?.serverName) ?? "SuperAwesomeMagicalHealth";
  const shown = formatRecoveryKey(setup.recoveryKey);
  const save = () => saveFile(new Blob([recoveryKeyFile(setup.recoveryKey, server, user?.username ?? "you", new Date())], { type: "text/plain" }), recoveryKeyFileName(server));
  return (
    <div className="form-stack">
      <p className="muted">
        {setup.newRecoveryKey ? "Your new recovery key. Once you confirm it, the old one stops working. " : "Your recovery key opens your data on a new device when none of yours is at hand. "}
        It's shown only now: keep it somewhere safe and apart from your devices, like a password manager or a printed page.
      </p>
      <ol className="recovery-key-groups" aria-label={`Recovery key: ${shown}`}>
        {recoveryGroups(setup.recoveryKey).map((g, i) => (
          <li key={i}><span className="recovery-key-n" aria-hidden="true">{i + 1}</span><code>{g}</code></li>
        ))}
      </ol>
      <div className="button-row">
        <Button onClick={() => { void navigator.clipboard?.writeText(shown).then(() => toast("Recovery key copied"), errorToast); }}><Copy size={16} /> Copy</Button>
        <Button onClick={save}><Download size={16} /> Download .txt</Button>
      </div>
      <p className="muted small">If you lose every signed-in device and this key, nobody can recover your data, not even an admin.</p>
    </div>
  );
}

function ConfirmStep({ setup, title, subtitle, onBack, onClose, onDone }: {
  setup: OwnKeySetup; title: string; subtitle: string; onBack: () => void; onClose: () => void; onDone: (s: OwnKeyStatus) => void;
}) {
  const [typed, setTyped] = useState<string[]>(() => setup.confirmGroups.map(() => ""));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const ready = groupsReady(typed, setup);
  const go = async () => {
    if (!ready) return;
    if (!groupsMatch(setup, typed)) {
      setError("That doesn't match the key you saved. Check it and try again, or go back to see it.");
      return;
    }
    setBusy(true);
    setError(null);
    try { onDone(await api.confirmOwnKey(setup.setupId, typed.map(tidyGroup))); } catch (e) { setError(errorText(e)); setBusy(false); }
  };
  return (
    <Modal title={title} subtitle={subtitle} onClose={onClose} className="own-key-modal"
      footer={<><Button variant="ghost" onClick={onBack}>Back</Button><Button variant="primary" busy={busy} disabled={!ready} onClick={() => void go()}>{setup.newRecoveryKey ? "Use this key" : "Turn on"}</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void go(); }}>
        <p className="muted">To be sure you kept it, type these two groups from your saved key.</p>
        <div className="recovery-confirm">
          {setup.confirmGroups.map((g, i) => (
            <Field key={g} label={groupLabel(g)}>
              <input className="code-input is-recovery" maxLength={GROUP_LENGTH + 2} autoComplete="off" autoCapitalize="characters" spellCheck={false} autoFocus={i === 0}
                value={typed[i]} onChange={(e) => { const next = [...typed]; next[i] = tidyGroup(e.target.value); setTyped(next); setError(null); }} />
            </Field>
          ))}
        </div>
        {error && <div className="notice notice-error" role="alert">{error}</div>}
        <button type="submit" hidden />
      </form>
    </Modal>
  );
}

function TurnOffDialog({ onClose, onDone }: { onClose: () => void; onDone: (s: OwnKeyStatus) => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const go = async () => {
    setBusy(true);
    setError(null);
    try { onDone(await api.turnOffOwnKey()); } catch (e) { setError(errorText(e)); setBusy(false); }
  };
  return (
    <Modal title="Turn off your own key?" onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Keep it on</Button><Button variant="danger" busy={busy} onClick={() => void go()}>Turn off</Button></>}>
      <p className="muted">Your data goes back to the server's key, like everyone's. Your recovery key stops working, and devices still waiting for your key are signed out.</p>
      {error && <div className="notice notice-error" role="alert">{error}</div>}
    </Modal>
  );
}

// ---- Approving from Right now ----

/** Right now's "A new sign-in is waiting for your key": who's asking, then Approve or Not me. */
export function KeyRequestDialog({ requestId, onClose, onDone }: { requestId: string; onClose: () => void; onDone: () => void }) {
  const { data, error, reload } = useLoad(() => api.ownKey(), [requestId]);
  const [busy, setBusy] = useState<"yes" | "no" | null>(null);
  const d = data?.devices.find((x) => x.id === requestId);
  const act = async (approve: boolean) => {
    if (!d) return;
    setBusy(approve ? "yes" : "no");
    try {
      if (approve) await api.approveKeyDevice(d.id); else await api.turnAwayKeyDevice(d.id);
      toast(approve ? `${d.device} has your key now` : `${d.device} is signed out`);
      onDone();
      onClose();
    } catch (e) { errorToast(e); setBusy(null); }
  };
  return (
    <Modal title="A new sign-in is waiting for your key" onClose={onClose}
      footer={d ? (
        <>
          <Button variant="ghost" busy={busy === "no"} disabled={busy != null} onClick={() => void act(false)}><X size={16} /> Not me</Button>
          <Button variant="primary" busy={busy === "yes"} disabled={busy != null} onClick={() => void act(true)}><Check size={16} /> Approve</Button>
        </>
      ) : <Button onClick={onClose}>Close</Button>}>
      {error && <ErrorNotice message={error} onRetry={reload} />}
      {!data && !error && <Spinner />}
      {data && !d && <p className="muted">It isn't waiting any more: it was approved, turned away, or signed out.</p>}
      {d && (
        <div className="form-stack">
          <div className="device-row">
            <DeviceIcon d={d} />
            <div className="source-text">
              <div className="source-name">{d.device}</div>
              <div className="source-sub">{deviceLine(d, ago(d.at, Date.now(), dayZone()))}</div>
            </div>
          </div>
          <p className="muted">Approve it only if you signed in there yourself. It can then open your data. "Not me" signs it out.</p>
        </div>
      )}
    </Modal>
  );
}

// ---- A page that's all locked ----

/**
 * A page whose content is sealed (a sensitive feature's, medical records, claims, health alerts,
 * the weekly digest), while it's locked here: its header, with its back arrow, and "Locked" in a
 * card where the page would be. Never the page with empty lists as if nothing were there.
 */
export function LockedPage({ title, kind }: { title: string; kind: LockKind }) {
  return (
    <div className="page locked-page">
      <PageHeader title={title} />
      <section className="panel-card locked-card">
        <LockedNotice kind={kind} />
      </section>
    </div>
  );
}
