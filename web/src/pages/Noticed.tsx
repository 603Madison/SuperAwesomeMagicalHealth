import { useEffect, useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { CheckCircle2, Cpu, RefreshCw, Sparkles, ThumbsDown, ThumbsUp, Wrench, X, XCircle } from "lucide-react";
import { api } from "../lib/api";
import { when } from "../lib/format";
import { NAMES } from "../lib/nav";
import { byline, kindLabel, noticedLine, pullCommand, shown, whereLine } from "../lib/noticed";
import type { AiInsight, AiInsightSettings, AiInsights, AiModelGuide, AiModelTestResult } from "../lib/types";
import { featureName } from "../components/features";
import { pagePath } from "../components/Insights";
import { Button, Card, Empty, Modal, PageHeader, Spinner, Toggle, errorToast, toast, useLoad } from "../components/ui";
import { useAiStatus } from "./Assistant";
import "./assistant.css";

/*
 * Body › What your assistant noticed: notes the assistant wrote from a short summary of the
 * person's own data (every few hours, only when they turned it on), and the app's own checks on
 * their data (no AI, nothing leaves the server). A fix is always asked first, through what the app
 * already does (deleting an entry made by hand); nothing changes on its own. Never while viewing a share.
 */

export function Noticed() {
  const load = useLoad(() => api.aiInsights(), []);
  const status = useAiStatus();
  const [showAway, setShowAway] = useState(false);
  const [busy, setBusy] = useState(false);
  const data = load.data;
  // Opening the page counts as having seen what's on it: Right now moves on.
  useEffect(() => { if (data && data.insights.length > 0) void api.aiInsightsSeen().catch(() => undefined); }, [data]);
  const save = async (settings: AiInsightSettings) => {
    try { await api.saveAiInsightSettings(settings); load.reload(); } catch (e) { errorToast(e); }
  };
  const lookNow = async () => {
    setBusy(true);
    try { load.setData(await api.aiInsightsRun()); toast("Looked again"); } catch (e) { errorToast(e); } finally { setBusy(false); }
  };
  if (!data) return <div className="page"><PageHeader title={NAMES.noticed} />{load.loading ? <Spinner /> : <Card><p className="muted">{load.error ?? "Couldn't load this."}</p></Card>}</div>;
  const list = shown(data.insights, showAway);
  const awayCount = data.insights.filter((i) => i.dismissedAt).length;
  const on = data.settings.enabled || data.settings.dataChecks;
  return (
    <div className="page noticed-page">
      <PageHeader title={NAMES.noticed} subtitle={noticedLine(data)}
        actions={on ? <Button variant="ghost" busy={busy} onClick={lookNow}><RefreshCw size={16} /> Look now</Button> : undefined} />
      <Card title="What it does" icon={<Sparkles size={18} />}>
        <Toggle label="Notes from your assistant"
          help={status?.insightsAllowed === false ? "Your server's admin has turned these off." : "Every few hours, when there's something new, the assistant reads a short summary of the features you let it see, and points out a trend, a pattern or something going well. Each note is checked: only numbers from your own data, never a diagnosis or medicine advice."}
          checked={data.settings.enabled} disabled={status?.insightsAllowed === false && !data.settings.enabled}
          onChange={(enabled) => void save({ ...data.settings, enabled })} />
        <Toggle label="Check my data for gaps and slips"
          help="The app itself looks for a device that stopped sending, something entered twice, or a reading that can't be right. No AI: nothing leaves this server. It never changes anything without asking."
          checked={data.settings.dataChecks} onChange={(dataChecks) => void save({ ...data.settings, dataChecks })} />
        {data.settings.enabled && whereLine(data) && <p className="muted small">{whereLine(data)}</p>}
        {data.settings.enabled && data.waiting && <p className="notice notice-warn small">{data.waiting} {data.waiting.includes("Settings › AI assistant") && <Link to="/assistant">Open the assistant</Link>}</p>}
        {data.lastRunAt && <p className="muted small">Last looked {when(data.lastRunAt)}.</p>}
      </Card>
      {on && list.length === 0 && (
        <Card><Empty icon={<CheckCircle2 size={32} />} title="Nothing to show">Nothing new yet. It looks again every few hours.</Empty></Card>
      )}
      <div className="noticed-list">
        {list.map((i) => <NoticedCard key={i.id} insight={i} onChanged={(next) => load.setData({ ...data, insights: data.insights.map((x) => (x.id === next.id ? next : x)) })} />)}
      </div>
      {awayCount > 0 && <button type="button" className="link-btn" onClick={() => setShowAway(!showAway)}>{showAway ? "Hide those put away" : `Show ${awayCount} put away`}</button>}
      <p className="muted small">These notes can be wrong, and they aren't medical advice. Anything that worries you is worth raising with your clinician.</p>
    </div>
  );
}

/** One note: what it is, who wrote it, a fix where there is one, and whether it helped. */
function NoticedCard({ insight, onChanged }: { insight: AiInsight; onChanged: (i: AiInsight) => void }) {
  const navigate = useNavigate();
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const act = async (action: Parameters<typeof api.aiInsightAct>[1]) => {
    try { onChanged(await api.aiInsightAct(insight.id, action)); } catch (e) { errorToast(e); }
  };
  const fix = insight.fix;
  const applyFix = async () => {
    if (!fix?.ref) return;
    setBusy(true);
    try {
      if (fix.kind === "DELETE_MEASUREMENT") await api.deleteMeasurement(Number(fix.ref));
      else if (fix.kind === "DELETE_SLEEP") await api.deleteSleep(fix.ref);
      else if (fix.kind === "DELETE_WORKOUT") await api.deleteWorkout(fix.ref);
      await act({ feedback: "FIXED" });
      toast("Done");
      setConfirming(false);
    } catch (e) { errorToast(e); } finally { setBusy(false); }
  };
  return (
    <article id={insight.id} className={`panel-card noticed-card is-${insight.kind.toLowerCase()} ${insight.dismissedAt ? "is-away" : ""}`}>
      <div className="noticed-head">
        <span className="chip is-static small">{kindLabel(insight.kind)}{insight.module ? ` · ${featureName(insight.module)}` : ""}</span>
        {!insight.dismissedAt && <button type="button" className="icon-btn" aria-label="Put away" title="Put away" onClick={() => void act({ dismiss: true })}><X size={18} /></button>}
      </div>
      <h3>{insight.title}</h3>
      {insight.body && <p>{insight.body}</p>}
      <p className="muted small">{byline(insight)} · {when(insight.createdAt)}</p>
      <div className="button-row">
        {fix && fix.kind !== "OPEN" && !insight.dismissedAt && <Button variant="tonal" onClick={() => setConfirming(true)}><Wrench size={16} /> {fix.label}</Button>}
        {fix?.kind === "OPEN" && fix.page && <Button variant="tonal" onClick={() => navigate(pagePath(fix.page!))}>{fix.label}</Button>}
        {!fix && insight.page && <Button variant="ghost" onClick={() => navigate(pagePath(insight.page!))}>Open</Button>}
        {insight.kind !== "DATA" && (
          <span className="feedback">
            <button type="button" className={`icon-btn ${insight.feedback === "HELPFUL" ? "is-on" : ""}`} aria-pressed={insight.feedback === "HELPFUL"} aria-label="Helpful" title="Helpful" onClick={() => void act({ feedback: "HELPFUL" })}><ThumbsUp size={18} /></button>
            <button type="button" className={`icon-btn ${insight.feedback === "NOT_HELPFUL" ? "is-on" : ""}`} aria-pressed={insight.feedback === "NOT_HELPFUL"} aria-label="Not helpful" title="Not helpful" onClick={() => void act({ feedback: "NOT_HELPFUL", dismiss: true })}><ThumbsDown size={18} /></button>
          </span>
        )}
      </div>
      {confirming && fix && (
        <Modal title={fix.label} onClose={() => setConfirming(false)} footer={<>
          <Button variant="ghost" onClick={() => setConfirming(false)}>Keep it</Button>
          <Button variant="danger" busy={busy} onClick={applyFix}>{fix.label}</Button>
        </>}>
          <p>{fix.confirm ?? "This can't be undone."}</p>
        </Modal>
      )}
    </article>
  );
}

/** Suggested open models for a self-hosted assistant, by the machine's memory. */
export function ModelGuideCard() {
  const guide = useLoad(() => api.aiModels(), []);
  const g: AiModelGuide | undefined = guide.data;
  if (!g) return guide.loading ? <Spinner /> : null;
  return (
    <div className="model-guide">
      <p className="muted small">Open models that work well with this app, by how much memory the machine running them has (a graphics card's, or a Mac's). Checked {g.checked}.</p>
      {g.tiers.map((t) => (
        <details key={t.memory} className="model-tier">
          <summary><strong>{t.memory}</strong> <span className="muted small">{t.note}</span></summary>
          <ul className="plain-list">
            {t.models.map((m) => (
              <li key={m.pull}>
                <strong>{m.name}</strong> <code>{pullCommand(m)}</code> <span className="muted small">{m.download}{m.contextK ? ` · ${m.contextK}K context` : ""}{m.vision ? " · sees photos" : ""}{m.tools ? " · tools" : ""}</span>
                <br /><span className="small">{m.why}</span>
              </li>
            ))}
          </ul>
        </details>
      ))}
      <ul className="plain-list small muted">{g.notes.map((n) => <li key={n}>{n}</li>)}</ul>
      <p className="small muted">Sources: {g.sources.map((s, i) => <span key={s}>{i > 0 && ", "}<a href={s} target="_blank" rel="noreferrer">{new URL(s).hostname}</a></span>)}</p>
    </div>
  );
}

/** A model test's result: each check, and what to make of it. */
export function ModelTestResultView({ result }: { result: AiModelTestResult }) {
  return (
    <div className={`model-test ${result.ok ? "is-ok" : "is-poor"}`} role="status">
      <p><Cpu size={16} /> <strong>{result.model}</strong> · {(result.millis / 1000).toFixed(1)} s</p>
      <ul className="plain-list">
        {result.checks.map((c) => (
          <li key={c.name}>{c.passed ? <CheckCircle2 size={14} className="ok" /> : <XCircle size={14} className="bad" />} <strong>{c.name}</strong>: {c.detail}</li>
        ))}
      </ul>
      <p>{result.summary}</p>
      <p className="muted small">The test uses a made-up month, never anyone's real data.</p>
    </div>
  );
}

export type { AiInsights };
