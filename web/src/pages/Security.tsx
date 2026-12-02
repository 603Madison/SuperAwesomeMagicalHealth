import { useState } from "react";
import { Link } from "react-router-dom";
import {
  AlertTriangle, CircleCheck, KeyRound, LockKeyhole, LockKeyholeOpen, LogIn, LogOut, Monitor, RefreshCw, ShieldCheck, ShieldOff, Smartphone, type LucideIcon,
} from "lucide-react";
import { api } from "../lib/api";
import { clock, dayZone } from "../lib/format";
import { adminSetText } from "../lib/privacy";
import { pendingText, resetText } from "../lib/reset";
import {
  SECURITY_NAMES, attentionCount, clearedByAdminText, codeReady, eventLine, fewCodesLeft, historyByDay, historySpans, idleNote, sessionLine, sortSessions,
  tidyCode, twoFactorLine, type SecuritySection,
} from "../lib/security";
import { session, useSession } from "../lib/session";
import { IDLE_SIGN_OUT_LABELS, layoutKey, type AccessEvent, type AccessKind, type IdleSettings, type IdleSignOut, type TwoFactorStatus } from "../lib/types";
import { useArrange, type Section } from "../components/Arrange";
import { OwnKeyPanel } from "../components/OwnKey";
import { PasskeysPanel } from "../components/Passkeys";
import { RecoveryCodesShown, TwoFactorSetupFlow } from "../components/TwoFactor";
import { Button, ErrorNotice, Field, Modal, PageHeader, Segmented, Spinner, errorToast, toast, useLoad } from "../components/ui";

/*
 * Settings › Security (/settings#security): two-factor sign-in, their own key (components/OwnKey.tsx), where the person is signed in now,
 * their access history a day at a time (anything worth a look set apart, with "Was this you?"),
 * and how soon an unused browser signs out. Arranged under web.security. Only ever the person's
 * own: the server answers a share's view with 403, and admins can't read any of it.
 */

export function SecuritySettings({ title, sub }: { title: string; sub: string }) {
  const overview = useLoad(() => api.mySecurity(), []);
  const o = overview.data;
  const section = (id: SecuritySection, node: React.ReactNode): Section => ({ id, label: SECURITY_NAMES[id], node });
  const sections: Section[] = [
    section("two-factor", o && <TwoFactorPanel status={o.twoFactor} onChanged={overview.reload} />),
    section("passkeys", <PasskeysPanel title={SECURITY_NAMES.passkeys} />),
    section("own-key", <OwnKeyPanel title={SECURITY_NAMES["own-key"]} />),
    section("sessions", <SessionsPanel />),
    section("history", <HistoryPanel kept={o?.historyKeptDays ?? 400} />),
    section("idle", o && <IdlePanel initial={o.idle} />),
  ];
  const arranged = useArrange(layoutKey("security"), title, sections);
  return (
    <div className="page settings security-page">
      <PageHeader title={title} subtitle={sub} actions={arranged.button} />
      {overview.error && <ErrorNotice message={overview.error} onRetry={overview.reload} />}
      {o?.resetPending && <p className="notice notice-warn" role="status">{pendingText(o.resetPending, dayZone())}</p>}
      {!o && overview.loading && <Spinner />}
      {arranged.render("security-sections")}
    </div>
  );
}

function Panel({ id, children }: { id: SecuritySection; children: React.ReactNode }) {
  return <section className="panel" id={id} aria-labelledby={`${id}-title`}><h2 id={`${id}-title`}>{SECURITY_NAMES[id]}</h2>{children}</section>;
}

// ---- Two-factor sign-in ----

function TwoFactorPanel({ status, onChanged }: { status: TwoFactorStatus; onChanged: () => void }) {
  const [settingUp, setSettingUp] = useState(false);
  const [turningOff, setTurningOff] = useState(false);
  const [renewing, setRenewing] = useState(false);
  const cleared = clearedByAdminText(status, dayZone());
  // "On since 4 November 2026" over "8 recovery codes left"; "Off".
  const line = twoFactorLine(status, dayZone()).split(" · ");

  if (!status.available) {
    return (
      <Panel id="two-factor">
        <p className="muted">You sign in through single sign-on, so a second step is up to it.</p>
      </Panel>
    );
  }
  if (settingUp) {
    return (
      <Panel id="two-factor">
        <TwoFactorSetupFlow onDone={() => { setSettingUp(false); onChanged(); }} onCancel={() => setSettingUp(false)} />
      </Panel>
    );
  }
  return (
    <Panel id="two-factor">
      <div className={`tf-state ${status.enabled ? "is-on" : ""}`}>
        <span className="tf-state-icon" aria-hidden="true">{status.enabled ? <ShieldCheck size={22} /> : <ShieldOff size={22} />}</span>
        <span className="tf-state-text">
          <span className="tf-state-title">{line[0]}</span>
          <span className="muted small">{status.enabled ? line[1] : "With it on, signing in also asks for a code from an app on your phone, so a password alone isn't enough."}</span>
        </span>
      </div>
      {cleared && <p className="notice">{cleared}</p>}
      {status.required && !status.enabled && <p className="notice notice-warn">Your server's admin asks everyone with a password to use it.</p>}
      {fewCodesLeft(status) && (
        <p className="notice notice-warn">{status.recoveryCodesLeft === 0 ? "You've used all your recovery codes." : "You're running low on recovery codes."} Make new ones, so you can still sign in if you lose your phone.</p>
      )}
      <div className="button-row">
        {status.enabled ? (
          <>
            <Button onClick={() => setRenewing(true)}><RefreshCw size={16} /> New recovery codes</Button>
            {!status.required && <Button variant="ghost" onClick={() => setTurningOff(true)}><ShieldOff size={16} /> Turn off</Button>}
          </>
        ) : (
          <Button variant="primary" onClick={() => setSettingUp(true)}><ShieldCheck size={18} /> Set up two-factor</Button>
        )}
      </div>
      {status.enabled && status.required && <p className="muted small">Your server's admin asks everyone to use it, so it stays on.</p>}
      {turningOff && <TurnOffDialog onClose={() => setTurningOff(false)} onDone={onChanged} />}
      {renewing && <NewCodesDialog onClose={() => { setRenewing(false); onChanged(); }} />}
    </Panel>
  );
}

function TurnOffDialog({ onClose, onDone }: { onClose: () => void; onDone: () => void }) {
  const [password, setPassword] = useState("");
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const go = async () => {
    setBusy(true);
    setError(null);
    try {
      await api.turnOffTwoFactor(password, code);
      toast("Two-factor sign-in is off");
      onDone();
      onClose();
    } catch (e) { setError(e instanceof Error ? e.message : String(e)); setBusy(false); }
  };
  const ready = password.length > 0 && (codeReady(code, false) || codeReady(code, true));
  return (
    <Modal title="Turn off two-factor sign-in?" onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Keep it on</Button><Button variant="danger" busy={busy} disabled={!ready} onClick={() => void go()}>Turn off</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); if (ready) void go(); }}>
        <p className="muted">Signing in will need only your password again. Your recovery codes stop working.</p>
        <Field label="Your password"><input type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} autoFocus /></Field>
        <Field label="A code from your app" help="Or one of your recovery codes.">
          <input autoComplete="one-time-code" autoCapitalize="none" spellCheck={false} value={code} onChange={(e) => setCode(tidyCode(e.target.value, true))} />
        </Field>
        {error && <div className="notice notice-error" role="alert">{error}</div>}
        <button type="submit" hidden />
      </form>
    </Modal>
  );
}

function NewCodesDialog({ onClose }: { onClose: () => void }) {
  const [code, setCode] = useState("");
  const [codes, setCodes] = useState<string[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const go = async () => {
    setBusy(true);
    setError(null);
    try { setCodes((await api.newRecoveryCodes(code)).codes); } catch (e) { setError(e instanceof Error ? e.message : String(e)); setCode(""); }
    setBusy(false);
  };
  if (codes) {
    return (
      <Modal title="New recovery codes" onClose={onClose}>
        <RecoveryCodesShown codes={codes} onDone={onClose} doneLabel="Done" />
      </Modal>
    );
  }
  return (
    <Modal title="New recovery codes" onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={!codeReady(code, false)} onClick={() => void go()}>Make new codes</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); if (codeReady(code, false)) void go(); }}>
        <p className="muted">Ten new codes, shown once. The ones you have now stop working.</p>
        <Field label="A code from your app">
          <input inputMode="numeric" autoComplete="one-time-code" maxLength={7} placeholder="123456" className="code-input" autoFocus
            value={code} onChange={(e) => setCode(tidyCode(e.target.value, false))} />
        </Field>
        {error && <div className="notice notice-error" role="alert">{error}</div>}
        <button type="submit" hidden />
      </form>
    </Modal>
  );
}

// ---- Signed in now ----

function SessionsPanel() {
  const user = useSession((s) => s.user)!;
  const { data, error, loading, reload, setData } = useLoad(() => api.signIns(), []);
  const [busy, setBusy] = useState<string | null>(null);
  const now = Date.now();
  const list = sortSessions(data ?? []);
  const others = list.filter((s) => !s.current);
  const admin = adminSetText(user, now);
  const reset = resetText(user, now, dayZone());
  const signOut = async (id: string) => {
    setBusy(id);
    try { await api.signOutSession(id); setData(list.filter((s) => s.id !== id)); toast("Signed out"); } catch (e) { errorToast(e); }
    setBusy(null);
  };
  const signOutOthers = async () => {
    setBusy("others");
    try {
      const { count } = await api.signOutOthers();
      toast(count === 0 ? "Nowhere else was signed in" : `Signed out ${count} ${count === 1 ? "other" : "others"}`);
      reload();
    } catch (e) { errorToast(e); }
    setBusy(null);
  };
  return (
    <Panel id="sessions">
      <p className="muted">Browsers and phones signed in to your account. Sign out anything you don't recognise.</p>
      {admin && <p className="notice">{admin}</p>}
      {reset && <p className="notice">{reset} It was done with a link an admin started; if that wasn't you, tell them.</p>}
      {error && <ErrorNotice message={error} onRetry={reload} />}
      {loading && !data && <Spinner />}
      {list.length > 0 && (
        <ul className="device-list">
          {list.map((s) => {
            const Icon = s.kind === "APP" ? Smartphone : Monitor;
            return (
              <li key={s.id} className="device-row">
                <Icon size={20} aria-hidden="true" />
                <div className="source-text">
                  <div className="source-name">{s.device}{s.current && <span className="badge">This browser</span>}</div>
                  <div className="source-sub">{sessionLine(s, now, dayZone())}</div>
                </div>
                {s.current
                  ? <Button variant="ghost" onClick={() => void session.signOut()}><LogOut size={16} /> Sign out here</Button>
                  : <Button variant="ghost" busy={busy === s.id} onClick={() => void signOut(s.id)} aria-label={`Sign out ${s.device}`}><LogOut size={16} /> Sign out</Button>}
              </li>
            );
          })}
        </ul>
      )}
      {data && (
        <div className="button-row">
          <Button busy={busy === "others"} disabled={others.length === 0} onClick={() => void signOutOthers()}><LogOut size={16} /> Sign out everywhere else</Button>
        </div>
      )}
      <p className="muted small">Upload keys, the watch and AI connector links are in <Link to="/settings#signins">Look and account › Signed in on</Link>.</p>
    </Panel>
  );
}

// ---- Access history ----

const KIND_ICONS: Partial<Record<AccessKind, LucideIcon>> = {
  SIGN_IN: LogIn, SIGN_IN_FAILED: AlertTriangle, SIGN_OUT: LogOut, TWO_FACTOR_ON: ShieldCheck, TWO_FACTOR_OFF: ShieldOff,
  RECOVERY_CODES_MADE: KeyRound, RECOVERY_CODE_USED: KeyRound, PASSWORD_CHANGED: KeyRound, KEY_MADE: KeyRound,
  OWN_KEY_ON: LockKeyhole, OWN_KEY_OFF: LockKeyholeOpen, DEVICE_APPROVED: Smartphone, RECOVERY_KEY_USED: KeyRound, KEY_WRAPPED: KeyRound,
  PASSKEY_ADDED: KeyRound, PASSKEY_REMOVED: KeyRound, PASSKEY_USED: KeyRound,
};

function HistoryPanel({ kept }: { kept: number }) {
  const [days, setDays] = useState(30);
  const { data, error, loading, reload } = useLoad(() => api.accessHistory(days), [days]);
  const spans = historySpans(data?.keptDays ?? kept);
  const grouped = data ? historyByDay(data.events, Date.now(), dayZone()) : [];
  const look = data ? attentionCount(data.events) : 0;
  return (
    <Panel id="history">
      <p className="muted">What's happened with your account: sign-ins, changes, and who looked at what you share. Kept for {Math.round((data?.keptDays ?? kept) / 30) >= 12 ? "about a year" : `${data?.keptDays ?? kept} days`}, only for you.</p>
      <Segmented label="How far back" value={days} onChange={setDays} options={spans} />
      {error && <ErrorNotice message={error} onRetry={reload} />}
      {loading && !data && <Spinner />}
      {data && look > 0 && (
        <p className="notice notice-warn history-look" role="status">
          <AlertTriangle size={16} aria-hidden="true" />
          <span>{look === 1 ? "One thing here is worth a look." : `${look} things here are worth a look.`}</span>
        </p>
      )}
      {data && grouped.length === 0 && <p className="muted">Nothing in this time.</p>}
      {grouped.map((day) => (
        <div key={day.date} className="history-day">
          <h3 className="history-day-title">{day.label}</h3>
          <ul className="history-list">
            {day.events.map((e) => <HistoryRow key={e.id} e={e} />)}
          </ul>
        </div>
      ))}
    </Panel>
  );
}

function HistoryRow({ e }: { e: AccessEvent }) {
  const Icon = e.attention ? AlertTriangle : KIND_ICONS[e.kind] ?? CircleCheck;
  return (
    <li className={`history-row ${e.attention ? "is-attention" : ""}`}>
      <span className="history-icon" aria-hidden="true"><Icon size={18} /></span>
      <div className="history-text">
        <div className="history-what">{e.what}</div>
        <div className="history-sub">{eventLine(e, clock)}</div>
        {e.attention && (
          <div className="history-ask">
            <strong>Was this you?</strong>{" "}
            If not, <a href="#sessions" onClick={(ev) => { ev.preventDefault(); document.getElementById("sessions")?.scrollIntoView({ behavior: "smooth", block: "start" }); }}>sign out anywhere you don't recognise</a>{" "}
            and <Link to="/settings#account">change your password</Link>.
          </div>
        )}
      </div>
    </li>
  );
}

// ---- Sign out automatically ----

function IdlePanel({ initial }: { initial: IdleSettings }) {
  const [idle, setIdle] = useState(initial);
  const [busy, setBusy] = useState<IdleSignOut | null>(null);
  const note = idleNote(idle, IDLE_SIGN_OUT_LABELS);
  const choose = async (choice: IdleSignOut) => {
    if (choice === idle.choice) return;
    setBusy(choice);
    const before = idle;
    setIdle({ ...idle, choice });
    try { setIdle(await api.saveIdle(choice)); toast("Saved"); } catch (e) { setIdle(before); errorToast(e); }
    setBusy(null);
  };
  return (
    <Panel id="idle">
      <p className="muted">How long a browser can sit unused before you have to sign in again.</p>
      <div className="records-choices idle-choices" role="radiogroup" aria-label={SECURITY_NAMES.idle}>
        {idle.choices.map((c) => (
          <label key={c} className="records-choice">
            <input type="radio" name="idle" checked={idle.choice === c} disabled={busy != null} onChange={() => void choose(c)} />
            <span><strong>{IDLE_SIGN_OUT_LABELS[c]}</strong>{c === "WEEK_1" && <span className="muted small">As it comes</span>}</span>
          </label>
        ))}
      </div>
      <p className="muted small">{note.now}</p>
      {note.limit && <p className="muted small">{note.limit}</p>}
    </Panel>
  );
}
