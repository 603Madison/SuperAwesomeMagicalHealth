import { useEffect, useState, type ReactNode } from "react";
import { ArrowRightLeft, Copy, KeyRound, Pause, Play, ServerCog, TriangleAlert, Unlink } from "lucide-react";
import { api, ApiError } from "../lib/api";
import {
  ROLE_TEXT, STATE_TEXT, agoText, codeLeft, conflictText, conflictsText, copyProgress, failoverCountdown, failoverLine, failoverWait,
  haProblem, lagText, problemText, recentReports, reportLine, type HaProblem,
} from "../lib/ha";
import { loadHa } from "../lib/haStore";
import type { HaPairingCode, HaReconcileReport, HaStatus } from "../lib/types";
import { Button, Field, Modal, NumberInput, Spinner, toast, Toggle, useLoad } from "../components/ui";
import "./adminHa.css";

/** "2 Dec 2026, 15:02". */
const dayTime = (ms: number) => new Date(ms).toLocaleString(undefined, { day: "numeric", month: "short", year: "numeric", hour: "2-digit", minute: "2-digit" });
/** "15:02". */
const time = (ms: number) => new Date(ms).toLocaleTimeString(undefined, { hour: "2-digit", minute: "2-digit" });

const TONE_CHIP = { ok: "tone-good", warn: "tone-warn", error: "tone-danger", info: "tone-info" } as const;

/** The plain error from a control, kept beside it. */
const problemOf = (e: unknown): HaProblem =>
  e instanceof ApiError ? haProblem(e.status, e.message, e.body) : haProblem(0, String(e));

/** The time now, again every [ms] (the failover countdown, "a minute ago"). */
function useNow(ms: number): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), ms);
    return () => window.clearInterval(timer);
  }, [ms]);
  return now;
}

/**
 * Admin › Server › High availability: a main and a standby, both this admin's own servers. What
 * each is doing, how far behind the standby is, the failover countdown, and the controls: a pairing
 * code (on the main), pairing as the standby (which replaces everything here), promote, make this the
 * standby, pause, unpair, the failover settings, the merges after a cut-off and what happened.
 * Nothing in it is anyone's data.
 */
export function HighAvailabilityPanel() {
  const { data, error, loading, setData, reload } = useLoad(() => api.haStatus(), []);
  const paired = !!data && data.role !== "ALONE";
  // While paired, look again every few seconds (while the page is in view).
  useEffect(() => {
    if (!paired) return;
    const timer = window.setInterval(() => { if (document.visibilityState === "visible") reload(); }, 5000);
    return () => window.clearInterval(timer);
  }, [paired, reload]);
  const now = useNow(data?.failoverAt != null ? 1000 : 15_000);
  // A change of role here changes the banner and where the app sends changes.
  const changed = (s: HaStatus) => { setData(s); void loadHa(); };

  if (loading && !data) return <section className="panel" id="high-availability"><h2>High availability</h2><Spinner /></section>;
  if (error || !data) return <section className="panel" id="high-availability"><h2>High availability</h2><div className="notice notice-error">{error}</div></section>;

  const state = STATE_TEXT[data.state];
  const problem = problemText(data.problem, time);
  const countdown = failoverCountdown(data, now);
  const copy = copyProgress(data.copy);
  const reports = recentReports(data.reports);
  return (
    <section className="panel ha-panel" id="high-availability">
      <div className="ha-head">
        <h2>High availability</h2>
        <span className={`tone-chip ${TONE_CHIP[state.tone]}`}>{state.label}</span>
      </div>
      <p className="muted">
        A second server of your own that copies this one within seconds, and takes over if the main stops. Nothing goes anywhere but your two servers.
      </p>
      {data.allowHttp && <div className="notice notice-warn">SAMH_ALLOW_HTTP is on, so the two servers may talk over plain HTTP. For trying things out only.</div>}
      {paired && <p className="ha-role">{ROLE_TEXT[data.role]} <span className="muted">Term {data.term}.</span></p>}
      {problem && <div className={`notice ${state.tone === "error" ? "notice-error" : "notice-warn"}`} role="alert">{problem}</div>}
      {countdown && (
        <div className="ha-countdown" role="timer" aria-live="off">
          <div className="ha-countdown-line"><TriangleAlert size={18} aria-hidden="true" /><strong>{countdown.text}</strong></div>
          <div className="ha-bar" aria-hidden="true"><span style={{ width: `${countdown.percent}%` }} /></div>
          <p className="muted small">At {time(data.failoverAt!)}. To stop it, pause copying here, or turn off taking over by itself below.</p>
        </div>
      )}
      {copy && (
        <div className="ha-copy">
          <p>{copy.text}</p>
          <div className="ha-bar" role="progressbar" aria-label="Copying" aria-valuemin={0} aria-valuemax={100} aria-valuenow={copy.percent ?? undefined}>
            <span style={{ width: `${copy.percent ?? 4}%` }} />
          </div>
        </div>
      )}
      {paired && <Facts s={data} now={now} />}

      {data.role === "ALONE" && <PairControls onPaired={changed} />}
      {data.role === "MAIN" && <MainControls s={data} onChanged={changed} />}
      {data.role === "STANDBY" && <StandbyControls s={data} onChanged={changed} />}

      {paired && <FailoverSettings s={data} onSaved={setData} />}
      {reports.length > 0 && <Reports reports={reports} />}
      {data.events.length > 0 && <Events s={data} />}
    </section>
  );
}

function Facts({ s, now }: { s: HaStatus; now: number }) {
  const other = s.role === "MAIN" ? "standby" : "main";
  const lag = lagText(s);
  const rows: [string, ReactNode][] = [
    ["This server", s.thisUrl ? <code>{s.thisUrl}</code> : "Its public address"],
    [`The ${other}`, s.peerUrl ? <code>{s.peerUrl}</code> : "Not known"],
    ["Paired", s.pairedAt ? dayTime(s.pairedAt) : null],
    [`Last word from the ${other}`, s.lastContactAt ? `${agoText(s.lastContactAt, now)} (${time(s.lastContactAt)})` : "Not yet"],
    ["Changes", lag],
    ["Kept for the standby", s.role === "MAIN" ? `${s.logChanges.toLocaleString()} ${s.logChanges === 1 ? "change" : "changes"}` : null],
    ["Photos to fetch", s.role === "STANDBY" && s.filesPending > 0 ? String(s.filesPending) : null],
    ["Version", `${s.version} · schema ${s.schema}`],
    ["Key check", <><code>{s.keyId}</code> <span className="muted">· the same on both servers</span></>],
  ];
  return (
    <dl className="ha-facts">
      {rows.filter(([, v]) => v != null).map(([label, value]) => (
        <div key={label}><dt>{label}</dt><dd>{value}</dd></div>
      ))}
    </dl>
  );
}

/** A control's error, plainly, with the steps where there are some. */
function ProblemNotice({ problem }: { problem: HaProblem }) {
  return (
    <div className="notice notice-error ha-problem" role="alert">
      <strong>{problem.title}</strong>
      <p>{problem.text}</p>
      {problem.steps && <ol>{problem.steps.map((step) => <li key={step}>{step}</li>)}</ol>}
    </div>
  );
}

// ---------------------------------------------------------------- Pairing

/** The code the main shows once: big, with how long it lasts and the address to type with it. */
function CodeShown({ code }: { code: HaPairingCode }) {
  const now = useNow(15_000);
  const copy = (text: string) => { void navigator.clipboard?.writeText(text); toast("Copied"); };
  return (
    <div className="ha-code">
      <div className="ha-code-value" aria-label={`Pairing code ${code.code.split("").join(" ")}`}><code>{code.code}</code></div>
      <p className="muted">{codeLeft(code.expiresAt, now)} Until {time(code.expiresAt)}. Type it on the standby with this address:</p>
      <div className="copy-row">
        <code>{code.mainUrl}</code>
        <Button variant="ghost" onClick={() => copy(code.mainUrl)}><Copy size={16} aria-hidden="true" /> Copy</Button>
      </div>
    </div>
  );
}

function CodeMaker({ label, help }: { label: string; help: string }) {
  const [code, setCode] = useState<HaPairingCode | null>(null);
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<HaProblem | null>(null);
  const make = async () => {
    setBusy(true);
    setProblem(null);
    try { setCode(await api.haPairingCode()); } catch (e) { setProblem(problemOf(e)); }
    setBusy(false);
  };
  return (
    <div className="form-stack">
      <p className="muted">{help}</p>
      {code && <CodeShown code={code} />}
      {problem && <ProblemNotice problem={problem} />}
      <div><Button busy={busy} onClick={make}><KeyRound size={16} aria-hidden="true" /> {code ? "Make a new code" : label}</Button></div>
    </div>
  );
}

function PairControls({ onPaired }: { onPaired: (s: HaStatus) => void }) {
  const [mainUrl, setMainUrl] = useState("");
  const [code, setCode] = useState("");
  const [thisUrl, setThisUrl] = useState("");
  const [asking, setAsking] = useState(false);
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<HaProblem | null>(null);
  const ready = mainUrl.trim().length > 0 && code.trim().length > 0;
  const pair = async () => {
    setBusy(true);
    setProblem(null);
    try {
      onPaired(await api.haPair({ mainUrl: mainUrl.trim(), code: code.trim().toUpperCase(), thisUrl: thisUrl.trim() || undefined, confirm: true }));
      toast("Paired: copying everything from the main now");
    } catch (e) { setProblem(problemOf(e)); }
    setBusy(false);
    setAsking(false);
  };
  return (
    <>
      <h3>Make this the main</h3>
      <CodeMaker label="Make a pairing code" help="Make a code here, then type it on your other server within 10 minutes. It works once." />

      <h3>Make this the standby</h3>
      <div className="form-stack">
        <p className="muted">On a new server, with the main's code. Both need the same secret.key and the same version.</p>
        <Field label="The main's address"><input value={mainUrl} placeholder="https://health.example.com" inputMode="url" autoCapitalize="none" spellCheck={false} onChange={(e) => setMainUrl(e.target.value)} /></Field>
        <Field label="Pairing code"><input value={code} placeholder="ABCDE-FGHJK" autoCapitalize="characters" autoComplete="off" spellCheck={false} onChange={(e) => setCode(e.target.value)} /></Field>
        <Field label="This server's address" help="How the main reaches this one. Blank: this server's public address.">
          <input value={thisUrl} placeholder="https://standby.example.com" inputMode="url" autoCapitalize="none" spellCheck={false} onChange={(e) => setThisUrl(e.target.value)} />
        </Field>
        <div className="notice notice-error ha-warning">
          <TriangleAlert size={18} aria-hidden="true" />
          <span><strong>Everything on this server is replaced by the main's.</strong> Every account, everything anyone logged here and its settings go. Pair a new server, or one whose data you don't need.</span>
        </div>
        {problem && <ProblemNotice problem={problem} />}
        <div><Button variant="danger" disabled={!ready} onClick={() => setAsking(true)}>Pair as standby</Button></div>
      </div>
      {asking && (
        <Modal title="Replace everything here?" onClose={() => setAsking(false)} footer={<>
          <Button variant="ghost" onClick={() => setAsking(false)}>Cancel</Button>
          <Button variant="danger" busy={busy} onClick={pair}>Replace and pair</Button>
        </>}>
          <p>Everything on this server is replaced by the main's copy, from <code>{mainUrl.trim()}</code>. This can't be undone here.</p>
          <p className="muted">From then on this server copies the main within seconds, and takes over if the main stops.</p>
        </Modal>
      )}
    </>
  );
}

// ---------------------------------------------------------------- Main and standby controls

interface Ask {
  title: string;
  body: ReactNode;
  action: string;
  danger?: boolean;
  run: () => Promise<HaStatus>;
  done: string;
}

/** A control's confirmation, with its error kept in the dialog. */
function Confirm({ ask, onClose, onDone, onProblem }: { ask: Ask; onClose: () => void; onDone: (s: HaStatus) => void; onProblem?: (p: HaProblem) => boolean }) {
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<HaProblem | null>(null);
  const go = async () => {
    setBusy(true);
    setProblem(null);
    try {
      onDone(await ask.run());
      toast(ask.done);
      onClose();
    } catch (e) {
      const p = problemOf(e);
      if (!onProblem?.(p)) setProblem(p);
    }
    setBusy(false);
  };
  return (
    <Modal title={ask.title} onClose={onClose} footer={<>
      <Button variant="ghost" onClick={onClose}>Cancel</Button>
      <Button variant={ask.danger ? "danger" : "primary"} busy={busy} onClick={go}>{ask.action}</Button>
    </>}>
      {ask.body}
      {problem && <ProblemNotice problem={problem} />}
    </Modal>
  );
}

const unpairAsk = (s: HaStatus): Ask => ({
  title: "Unpair the two servers?",
  body: <p>Both go back to being on their own, each with everything it has now. Nothing is deleted, but changes stop being copied. {s.role === "STANDBY" ? "People's apps go back to the main." : ""}</p>,
  action: "Unpair", danger: true, run: () => api.haUnpair(), done: "Unpaired",
});

const pauseAsk = (s: HaStatus): Ask => ({
  title: s.role === "MAIN" ? "Pause sending changes?" : "Pause copying?",
  body: <p>{s.role === "MAIN"
    ? "The main stops handing out changes, but stays in touch, so the standby doesn't take over. The standby falls behind until you resume."
    : "This server stops copying the main, and doesn't take over while paused."}</p>,
  action: "Pause", run: () => api.haPause(true), done: "Paused",
});

function PauseButton({ s, onAsk, onChanged }: { s: HaStatus; onAsk: (a: Ask) => void; onChanged: (s: HaStatus) => void }) {
  const [busy, setBusy] = useState(false);
  if (!s.paused) return <Button onClick={() => onAsk(pauseAsk(s))}><Pause size={16} aria-hidden="true" /> Pause</Button>;
  return (
    <Button busy={busy} onClick={async () => {
      setBusy(true);
      try { onChanged(await api.haPause(false)); toast("Copying again"); } catch (e) { toast(problemOf(e).text, "error"); }
      setBusy(false);
    }}><Play size={16} aria-hidden="true" /> Resume</Button>
  );
}

function MainControls({ s, onChanged }: { s: HaStatus; onChanged: (s: HaStatus) => void }) {
  const [ask, setAsk] = useState<Ask | null>(null);
  return (
    <>
      <h3>Controls</h3>
      <div className="button-row">
        <Button onClick={() => setAsk({
          title: "Make this the standby?",
          body: <p>The standby takes over cleanly as the main, and this server becomes its standby, copying it from then on. Changes wait a few seconds meanwhile; people's apps follow by themselves.</p>,
          action: "Make this the standby", run: () => api.haMakeStandby(), done: "The other server is the main now",
        })}><ArrowRightLeft size={16} aria-hidden="true" /> Make this the standby</Button>
        <PauseButton s={s} onAsk={setAsk} onChanged={onChanged} />
        <Button variant="ghost" onClick={() => setAsk(unpairAsk(s))}><Unlink size={16} aria-hidden="true" /> Unpair</Button>
      </div>
      <h3>Pair a new standby</h3>
      <CodeMaker label="Make a pairing code" help="Pairing another server with a new code replaces the standby you have now." />
      {ask && <Confirm ask={ask} onClose={() => setAsk(null)} onDone={onChanged} />}
    </>
  );
}

function StandbyControls({ s, onChanged }: { s: HaStatus; onChanged: (s: HaStatus) => void }) {
  const [ask, setAsk] = useState<Ask | null>(null);
  // The main didn't answer: a second question, to promote anyway.
  const [force, setForce] = useState<HaProblem | null>(null);
  const promote: Ask = {
    title: "Make this server the main?",
    body: <p>The main is asked to hand over: it stops taking changes, this server copies the last of them and becomes the main, and the old main becomes its standby. People's apps follow by themselves.</p>,
    action: "Promote", run: () => api.haPromote({ confirm: true }), done: "This server is the main now",
  };
  return (
    <>
      <h3>Controls</h3>
      <div className="button-row">
        <Button variant="primary" onClick={() => setAsk(promote)}><ServerCog size={16} aria-hidden="true" /> Promote to main</Button>
        <PauseButton s={s} onAsk={setAsk} onChanged={onChanged} />
        <Button variant="ghost" onClick={() => setAsk(unpairAsk(s))}><Unlink size={16} aria-hidden="true" /> Unpair</Button>
      </div>
      {ask && (
        <Confirm ask={ask} onClose={() => setAsk(null)} onDone={onChanged}
          onProblem={(p) => { if (!p.askForce) return false; setAsk(null); setForce(p); return true; }} />
      )}
      {force && (
        <Confirm onClose={() => setForce(null)} onDone={onChanged} ask={{
          title: force.title,
          body: <><p>{force.text}</p><p className="muted">Only if the main is really down: if it's still running somewhere and taking changes, they'll be merged later, and where both servers changed the same thing, the later change wins.</p></>,
          action: "Promote anyway", danger: true, run: () => api.haPromote({ confirm: true, force: true }), done: "This server is the main now",
        }} />
      )}
    </>
  );
}

// ---------------------------------------------------------------- Failover settings

function FailoverSettings({ s, onSaved }: { s: HaStatus; onSaved: (s: HaStatus) => void }) {
  const [auto, setAuto] = useState(s.autoFailover);
  const [wait, setWait] = useState<number | null>(s.failoverWaitMinutes);
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<HaProblem | null>(null);
  useEffect(() => { setAuto(s.autoFailover); setWait(s.failoverWaitMinutes); }, [s.autoFailover, s.failoverWaitMinutes]);
  const valid = failoverWait(wait);
  const changed = auto !== s.autoFailover || wait !== s.failoverWaitMinutes;
  const save = async () => {
    if (valid == null) return;
    setBusy(true);
    setProblem(null);
    try { onSaved(await api.haSettings({ autoFailover: auto, failoverWaitMinutes: valid })); toast("Saved"); } catch (e) { setProblem(problemOf(e)); }
    setBusy(false);
  };
  return (
    <>
      <h3>Failover</h3>
      <div className="form-stack">
        <p className="muted">{failoverLine(s)}{s.role === "STANDBY" ? " The main's settings win: a change here is sent to it." : ""}</p>
        <Toggle label="Take over by itself" help="Off: the standby takes over only when an admin promotes it." checked={auto} onChange={setAuto} />
        {auto && (
          <Field label="Wait before taking over (minutes)" help={valid == null ? "From 2 to 1440 (a day)." : "How long the standby waits without hearing from the main. From 2 to 1440."}>
            <NumberInput value={wait} min={2} max={1440} step={1} onChange={setWait} aria-invalid={valid == null} />
          </Field>
        )}
        {problem && <ProblemNotice problem={problem} />}
        {changed && <div><Button variant="primary" busy={busy} disabled={valid == null} onClick={save}>Save failover settings</Button></div>}
      </div>
    </>
  );
}

// ---------------------------------------------------------------- Merges and events

function Reports({ reports }: { reports: HaReconcileReport[] }) {
  return (
    <>
      <h3>Merges</h3>
      <p className="muted">Changes an old main took while the two were cut off, merged in here. Tables and times only.</p>
      <ul className="ha-reports">
        {reports.map((r) => (
          <li key={`${r.at}:${r.fromTerm}`}>
            <details>
              <summary>
                <span className="ha-report-when">{dayTime(r.at)}</span>
                <span className={`tone-chip ${r.conflicts > 0 ? "tone-warn" : "tone-good"}`}>{conflictsText(r.conflicts)}</span>
                <span className="ha-report-line">{reportLine(r)}</span>
              </summary>
              {r.items.length > 0 ? (
                <div className="table-wrap">
                  <table className="table ha-conflicts">
                    <thead><tr><th>Table</th><th>Old main</th><th>At</th><th>This server at</th><th>Kept</th></tr></thead>
                    <tbody>
                      {r.items.map((c, i) => {
                        const t = conflictText(c);
                        return (
                          <tr key={i}>
                            <td><code>{c.table}</code></td><td>{t.change}</td><td>{dayTime(c.theirsAt)}</td><td>{dayTime(c.oursAt)}</td><td>{t.kept}</td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              ) : <p className="muted small">Nothing both servers changed: every change went straight in.</p>}
            </details>
          </li>
        ))}
      </ul>
    </>
  );
}

function Events({ s }: { s: HaStatus }) {
  const [all, setAll] = useState(false);
  const shown = all ? s.events : s.events.slice(0, 6);
  return (
    <>
      <h3>What happened</h3>
      <ul className="ha-events">
        {shown.map((e, i) => (
          <li key={`${e.at}:${i}`}>
            <span className="ha-event-when">{dayTime(e.at)}</span>
            <span className="ha-event-text">{e.detail}{e.by ? <span className="muted"> · {e.by}</span> : null}</span>
          </li>
        ))}
      </ul>
      {s.events.length > 6 && <Button variant="ghost" onClick={() => setAll(!all)}>{all ? "Show fewer" : `Show all ${s.events.length}`}</Button>}
    </>
  );
}
