import { useEffect, useRef, useState } from "react";
import { Link } from "react-router-dom";
import { create } from "zustand";
import { AlertTriangle, Bot, CirclePause, Cpu, Eraser, ExternalLink, FileSearch, KeyRound, Send, ShieldCheck, Trash2 } from "lucide-react";
import { api } from "../lib/api";
import { forgetConversations, loadConversation, saveConversation, type Conversation } from "../lib/assistant";
import { when } from "../lib/format";
import { onUserChange, useSession } from "../lib/session";
import type { AiConsent, AiEndpoint, AiMessage, AiModelTestResult, AiOwnModel, AiOwnModelInput, AiProviderKind, AiSettings, AiStatus, Module } from "../lib/types";
import { SENSITIVE } from "../lib/types";
import { FEATURES, featureName } from "../components/features";
import { Button, Card, Empty, Field, Modal, PageHeader, PausedNote, Spinner, Toggle, errorToast, toast, useLoad } from "../components/ui";
import { ModelGuideCard, ModelTestResultView } from "./Noticed";
import "./assistant.css";

/*
 * The optional AI assistant. Nothing here goes anywhere until the admin has turned it on and
 * the person has read what it means and said yes. Even then it sees only the features they
 * tick (private ones never pre-ticked), never progress photos, and every reply says what it looked at.
 * A photo of food goes only when the person snaps one to estimate a meal (pages/FoodPhoto.tsx).
 */

const useAiStore = create<{ status: AiStatus | null; loaded: boolean }>(() => ({ status: null, loaded: false }));
let loading: Promise<void> | null = null;
let asked = 0;

export function loadAiStatus(force = false): Promise<void> {
  if (loading && !force) return loading;
  const mine = ++asked;
  loading = api.aiStatus()
    .then((status) => {
      if (mine !== asked) return;
      // Off for this person (by them, or by the admin): their conversations go too.
      if (!status.available || !status.consent?.acknowledged) forgetConversations();
      useAiStore.setState({ status, loaded: true });
    })
    .catch(() => { if (mine === asked) useAiStore.setState({ status: null, loaded: true }); });
  return loading;
}

// Someone else signed in (or nobody is): their status, asked afresh.
onUserChange(() => {
  asked++;
  loading = null;
  useAiStore.setState({ status: null, loaded: false });
});

/** Turns the assistant off for this person, and forgets their conversations here. */
async function turnOff() {
  try {
    await api.withdrawAiConsent();
    forgetConversations();
    toast("The assistant is off for you");
    void loadAiStatus(true);
  } catch (e) { errorToast(e); }
}

/** The status, loading it the first time it's asked for. */
export function useAiStatus(): AiStatus | null {
  const status = useAiStore((s) => s.status);
  const loaded = useAiStore((s) => s.loaded);
  if (!loaded && !loading) void loadAiStatus();
  return status;
}

/** Whether the assistant is on for this person: the admin turned it on, they said yes, and they haven't paused it. */
export function useAiAvailable(): boolean {
  const s = useAiStatus();
  return !!s?.available && !!s.consent?.acknowledged && !s.paused;
}

/** Features the assistant may be offered; photos never are. */
const OFFERED = FEATURES.filter((f) => f.id !== "PHOTOS");

export function Assistant() {
  const status = useAiStatus();
  const loaded = useAiStore((s) => s.loaded);
  const [changing, setChanging] = useState(false);
  if (!loaded) return <div className="page"><PageHeader title="Assistant" /><Spinner /></div>;
  if (!status?.available) {
    return (
      <div className="page">
        <PageHeader title="Assistant" />
        <Card><Empty icon={<Bot size={36} />} title="The assistant isn't on">
          Your server's admin can turn on an AI assistant. It's off unless they do, and even then it's off for you unless you choose it.
          {status?.ownModelsAllowed && <> You can also use a self-hosted model of your own: <Link to="/settings#assistant">set it up in Settings</Link>.</>}
        </Empty></Card>
      </div>
    );
  }
  // Paused in Where your data goes: nothing can be sent, so there's nothing to ask it until it's resumed.
  if (status.paused && !changing) {
    return (
      <div className="page">
        <PageHeader title="Assistant" actions={status.consent?.acknowledged ? <Link className="btn btn-ghost" to="/assistant/sent"><FileSearch size={16} /> What it's sent</Link> : null} />
        <Card>
          <Empty icon={<CirclePause size={36} />} title="The assistant is paused">
            <PausedNote />
          </Empty>
        </Card>
      </div>
    );
  }
  if (!status.consent?.acknowledged || changing) {
    return <Consent status={status} onDone={() => { setChanging(false); void loadAiStatus(true); }} onCancel={status.consent?.acknowledged ? () => setChanging(false) : undefined} />;
  }
  return <Chat status={status} onChangeConsent={() => setChanging(true)} />;
}

/** What the assistant is, what it sends where, and the features it may look at. */
function Consent({ status, onDone, onCancel }: { status: AiStatus; onDone: () => void; onCancel?: () => void }) {
  const on = useSession((s) => s.profile?.modules ?? []);
  const was = status.consent;
  const [modules, setModules] = useState<Module[]>(was?.modules ?? on.filter((m) => !SENSITIVE.includes(m)));
  const [allowLogging, setAllowLogging] = useState(was?.allowLogging ?? false);
  const [understood, setUnderstood] = useState(false);
  const [sensitiveOk, setSensitiveOk] = useState(was?.sensitiveAcknowledged ?? false);
  const [busy, setBusy] = useState(false);
  const picksSensitive = modules.some((m) => SENSITIVE.includes(m));
  const save = async () => {
    setBusy(true);
    try {
      await api.saveAiConsent({ modules, allowLogging: allowLogging && status.loggingAllowed, acknowledged: true, sensitiveAcknowledged: picksSensitive && sensitiveOk });
      toast("The assistant is on for you");
      onDone();
    } catch (e) { errorToast(e); } finally { setBusy(false); }
  };
  const toggle = (m: Module) => setModules(modules.includes(m) ? modules.filter((x) => x !== m) : [...modules, m]);
  return (
    <div className="page">
      <PageHeader title="Before you use the assistant" subtitle="Please read this: it's about where your health information goes" />
      <div className="grid grid-2">
        <Card title="What happens" icon={<AlertTriangle size={18} />} className="span-2 warning-card">
          <ul className="plain-list">
            {status.cloud ? (
              <>
                <li>Your questions, and the parts of your health data the assistant looks at to answer them, are sent to <strong>{status.provider}</strong>, a company outside this server{status.model ? `, to its ${status.model} model` : ""}.</li>
                {status.termsUrl && status.privacyUrl && (
                  <li>They're handled under {status.provider}'s <a href={status.termsUrl} target="_blank" rel="noreferrer">terms <ExternalLink size={12} /></a> and <a href={status.privacyUrl} target="_blank" rel="noreferrer">privacy policy <ExternalLink size={12} /></a>, and the admin's account settings with them.</li>
                )}
              </>
            ) : (
              <li>Your questions, and the parts of your health data the assistant looks at to answer them, go to <strong>{status.ownModel ? "your own model" : "a model your server's admin runs"}</strong>{status.model ? ` (${status.model})` : ""}, not a company's cloud. Whoever runs that machine could see them.</li>
            )}
            <li>It only looks at the features you tick below. It never sees your progress photos, medical records or claims.</li>
            {status.vision && <li>With Food ticked, you can snap a photo of a meal to estimate what's in it: that photo goes to {status.cloud ? status.provider : "the model"} only when you take one, and isn't kept on this server.</li>}
            <li>Every reply shows what it looked at, and <Link to="/assistant/sent">What it's sent</Link> keeps a list. Your conversations stay in this browser tab, and go when you close it, sign out or turn the assistant off.</li>
            <li>It can be wrong. It isn't a doctor, and it isn't for emergencies.</li>
          </ul>
          {status.dataNotice && <p className="muted small">{status.dataNotice}</p>}
          {status.cloud
            ? <p><strong>If you'd rather your health information didn't leave your server, don't turn this on.</strong> Everything else in the app works without it.</p>
            : <p>Nothing here goes to a company's cloud. Everything else in the app works without the assistant, too.</p>}
        </Card>
        <Card title="What it may look at" className="span-2">
          <div className="tag-list">
            {OFFERED.filter((f) => on.includes(f.id)).map((f) => (
              <button key={f.id} type="button" aria-pressed={modules.includes(f.id)} className={`chip ${modules.includes(f.id) ? "is-on" : ""} ${SENSITIVE.includes(f.id) ? "is-private" : ""}`} onClick={() => toggle(f.id)}>
                <f.icon size={14} /> {f.name}{SENSITIVE.includes(f.id) ? " (private)" : ""}
              </button>
            ))}
          </div>
          {picksSensitive && (
            <div className="notice notice-warn">
              <Toggle label={`I understand that private features I've ticked (like mind, cycle, bladder and bowel or medications) will be sent to ${status.cloud ? status.provider : "the model"} when the assistant looks at them`}
                checked={sensitiveOk} onChange={setSensitiveOk} />
            </div>
          )}
          {status.loggingAllowed && (
            <Toggle label="Let it log things for me"
              help={allowLogging ? "It can add entries you ask for, like a meal or a mood" : "Off: it only reads"}
              checked={allowLogging} onChange={setAllowLogging} />
          )}
          <hr className="rule" />
          <Toggle label="I've read this, and I want to use the assistant" checked={understood} onChange={setUnderstood} />
          <div className="button-row">
            {onCancel && <Button variant="ghost" onClick={onCancel}>Cancel</Button>}
            <Button variant="primary" busy={busy} disabled={!understood || (picksSensitive && !sensitiveOk)} onClick={save}><ShieldCheck size={16} /> Turn it on for me</Button>
          </div>
        </Card>
      </div>
    </div>
  );
}

function Chat({ status, onChangeConsent }: { status: AiStatus; onChangeConsent: () => void }) {
  const user = useSession((s) => s.user)!;
  const [conversation, setConversation] = useState<Conversation>(() => loadConversation(user.id));
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const [used, setUsed] = useState(status.usedToday);
  const end = useRef<HTMLDivElement>(null);
  useEffect(() => {
    saveConversation(user.id, conversation);
    end.current?.scrollIntoView({ block: "end" });
  }, [conversation, user.id]);
  const send = async () => {
    const question = text.trim();
    if (!question || busy) return;
    const messages: AiMessage[] = [...conversation.messages, { role: "user", text: question }];
    setConversation({ ...conversation, messages });
    setText("");
    setBusy(true);
    try {
      const reply = await api.aiChat(messages);
      setUsed(reply.usedToday);
      // What it looked at, by the index of the reply it goes with.
      setConversation({ messages: [...messages, { role: "assistant", text: reply.text }], looks: { ...conversation.looks, [messages.length]: reply.looked } });
    } catch (e) {
      errorToast(e);
      setConversation({ ...conversation, messages });
    } finally { setBusy(false); }
  };
  const left = Math.max(0, status.dailyLimit - used);
  return (
    <div className="page assistant-page">
      <PageHeader title="Assistant" subtitle={`${left} of ${status.dailyLimit} questions left today`} actions={<>
        <Link className="btn btn-ghost" to="/assistant/sent"><FileSearch size={16} /> What it's sent</Link>
        <Button variant="ghost" onClick={onChangeConsent}>What it may look at</Button>
        <Button variant="ghost" onClick={() => setConversation({ messages: [], looks: {} })}><Eraser size={16} /> Clear</Button>
      </>} />
      <div className={`ai-banner ${status.cloud ? "" : "is-local"}`} role="note">
        {status.cloud ? <AlertTriangle size={16} /> : <ShieldCheck size={16} />}
        {status.cloud ? `Your questions and what it looks at go to ${status.provider}.` : `${status.provider}${status.model ? ` (${status.model})` : ""}: nothing goes to a company's cloud.`} It sees: {(status.consent?.modules ?? []).map(featureName).join(", ") || "nothing yet"}.
      </div>
      <div className="chat">
        {conversation.messages.length === 0 && (
          <div className="chat-empty">
            <Bot size={32} />
            <p>Ask about your own data: “How did I sleep this week compared with last?”, “What seems to go with my headaches?”, “Help me get ready for my appointment.”</p>
          </div>
        )}
        {conversation.messages.map((m, i) => (
          <div key={i} className={`chat-message is-${m.role}`}>
            <div className="chat-bubble">{m.text.split("\n").map((line, j) => <p key={j}>{line}</p>)}</div>
            {m.role === "assistant" && (conversation.looks[i] ?? []).length > 0 && (
              <div className="looked">
                <span className="muted small">Looked at:</span>
                {conversation.looks[i].map((l, k) => <span key={k} className="chip is-static small" title={l.summary}>{l.module ? featureName(l.module) : l.tool}</span>)}
              </div>
            )}
          </div>
        ))}
        {busy && <div className="chat-message is-assistant"><div className="chat-bubble"><Spinner /></div></div>}
        <div ref={end} />
      </div>
      <form className="chat-input" onSubmit={(e) => { e.preventDefault(); void send(); }}>
        <textarea rows={2} value={text} onChange={(e) => setText(e.target.value)} placeholder="Ask about your health…" aria-label="Your question"
          onKeyDown={(e) => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); void send(); } }} disabled={left === 0} />
        <Button variant="primary" type="submit" busy={busy} disabled={!text.trim() || left === 0} aria-label="Send"><Send size={18} /></Button>
      </form>
      <p className="muted small">It can be wrong, and it isn't a doctor. In an emergency, call your local emergency number. <button className="link-btn" onClick={() => void turnOff()}>Turn the assistant off for me</button></p>
    </div>
  );
}

/** Everything the assistant has sent to the provider: when, which features, how much. */
export function AssistantSent() {
  const audit = useLoad(() => api.aiAudit(30), []);
  return (
    <div className="page">
      <PageHeader title="What the assistant has sent" subtitle="The last 30 days: each question, which features it looked at, and how much went" />
      <Card>
        {audit.loading && <Spinner />}
        {audit.data && audit.data.length === 0 && <p className="muted">Nothing has been sent.</p>}
        {audit.data && audit.data.length > 0 && (
          <div className="table-wrap">
            <table className="table">
              <thead><tr><th>When</th><th>What</th><th>Features</th><th>Model</th><th>Amount</th></tr></thead>
              <tbody>
                {[...audit.data].sort((a, b) => b.at - a.at).map((a, i) => (
                  <tr key={i}>
                    <td>{when(a.at)}</td><td>{a.kind === "breakdown" ? "Break down a task" : a.kind === "food_photo" ? "Food photo" : a.kind === "portion" ? "How much did I have?" : a.kind === "insights" ? "What it noticed (a summary)" : "Question"}</td>
                    <td>{a.modules.map(featureName).join(", ") || "None"}</td><td>{a.model}</td>
                    <td>{a.inputTokens + a.outputTokens > 0 ? `${a.inputTokens.toLocaleString()} in, ${a.outputTokens.toLocaleString()} out` : "–"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>
    </div>
  );
}

/** Where each kind of model runs, said plainly (Admin › AI assistant). */
const PROVIDERS: { id: AiProviderKind; name: string; line: string }[] = [
  { id: "SELF_HOSTED", name: "Self-hosted", line: "A model you run (Ollama, Open WebUI, LM Studio, llama.cpp, vLLM). Nothing goes to a company." },
  { id: "ANTHROPIC", name: "Anthropic", line: "Claude, in Anthropic's cloud. What it looks at is sent to Anthropic." },
  { id: "OPENAI", name: "OpenAI", line: "OpenAI's cloud. What it looks at is sent to OpenAI." },
];

const COMPANY: Record<AiProviderKind, string | null> = { SELF_HOSTED: null, ANTHROPIC: "Anthropic", OPENAI: "OpenAI" };

/** Whether turning it on with [provider] needs the admin's acknowledgement first (a company's cloud not acknowledged yet). */
export function needsAcknowledgement(s: Pick<AiSettings, "acknowledgedAt" | "acknowledgedFor">, provider: AiProviderKind): boolean {
  if (!COMPANY[provider]) return false;
  const ackFor = s.acknowledgedFor ?? (s.acknowledgedAt ? "ANTHROPIC" : undefined);
  return ackFor !== provider;
}

/** Admin › AI: off unless turned on here; a company's cloud only after reading what it means. */
export function AiAdminCard() {
  const load = useLoad(() => api.adminAi().catch(() => null), []);
  const [s, setS] = useState<AiSettings | null>(null);
  const [key, setKey] = useState("");
  const [warn, setWarn] = useState(false);
  const [ack, setAck] = useState(false);
  const [busy, setBusy] = useState(false);
  const [testing, setTesting] = useState(false);
  const [result, setResult] = useState<AiModelTestResult | null>(null);
  useEffect(() => { if (load.data && !s) setS(load.data); }, [load.data, s]);
  if (load.loading && !load.data) return <section className="panel" id="ai"><h2>AI assistant</h2><Spinner /></section>;
  if (!s) return null;
  const company = COMPANY[s.provider];
  const hasKey = s.provider === "ANTHROPIC" ? s.hasKey : s.provider === "OPENAI" ? s.openAi.hasKey : s.selfHosted.hasKey;
  const ready = s.provider === "SELF_HOSTED" ? !!s.selfHosted.baseUrl.trim() && !!s.selfHosted.model.trim() : hasKey;
  const save = async (next: AiSettings) => {
    setBusy(true);
    try { setS(await api.saveAdminAi(next)); toast("Saved"); void loadAiStatus(true); } catch (e) { errorToast(e); } finally { setBusy(false); }
  };
  const trySave = (next: AiSettings) => {
    if (next.enabled && needsAcknowledgement(next, next.provider)) { setAck(false); setWarn(true); } else void save(next);
  };
  const saveKey = async () => {
    try { setS(await api.setAiKey(key.trim(), s.provider)); setKey(""); toast("Key saved"); } catch (e) { errorToast(e); }
  };
  const removeKey = async () => {
    try { setS(await api.deleteAiKey(s.provider)); toast("Key removed"); } catch (e) { errorToast(e); }
  };
  const test = async () => {
    try { const r = await api.testAi(); toast(r.message, r.ok ? "info" : "error"); } catch (e) { errorToast(e); }
  };
  const modelTest = async () => {
    setTesting(true);
    setResult(null);
    try { setResult(await api.testAiModel()); } catch (e) { errorToast(e); } finally { setTesting(false); }
  };
  const endpoint = (patch: Partial<AiEndpoint>) => setS(s.provider === "OPENAI" ? { ...s, openAi: { ...s.openAi, ...patch } } : { ...s, selfHosted: { ...s.selfHosted, ...patch } });
  const keyLabel = s.provider === "SELF_HOSTED" ? "Its API key (if it needs one)" : `${company} API key`;
  return (
    <section className="panel" id="ai">
      <h2>AI assistant</h2>
      <p className="muted">Off unless you turn it on. When it's on, each person still chooses whether to use it, and which features it may look at. A model you run yourself keeps everything on your own machines; a company's cloud means what it looks at is sent to that company.</p>
      <div className="provider-choice" role="radiogroup" aria-label="Where the model runs">
        {PROVIDERS.map((p) => (
          <button key={p.id} type="button" role="radio" aria-checked={s.provider === p.id} className={s.provider === p.id ? "is-on" : ""}
            onClick={() => { setResult(null); setS({ ...s, provider: p.id }); }}>
            <strong>{p.name}{p.id === "SELF_HOSTED" ? " (most private)" : ""}</strong><small>{p.line}</small>
          </button>
        ))}
      </div>
      <Toggle label="Offer the AI assistant on this server" checked={s.enabled} onChange={(enabled) => trySave({ ...s, enabled })} />
      {s.provider === "SELF_HOSTED" && (
        <div className="two-col">
          <Field label="Its address" help="Ollama: http://<machine>:11434/v1 · Open WebUI: http://<machine>:<port>/api · LM Studio: http://<machine>:1234/v1. Plain http only on your home network.">
            <input value={s.selfHosted.baseUrl} onChange={(e) => endpoint({ baseUrl: e.target.value })} placeholder="http://192.168.1.20:11434/v1" autoComplete="off" />
          </Field>
          <Field label="Model" help="As your server names it, like qwen3.5:9b"><input value={s.selfHosted.model} onChange={(e) => endpoint({ model: e.target.value })} /></Field>
          <Toggle label="It can look at photos" help="For food photo estimates: only for a model with vision" checked={s.selfHosted.vision} onChange={(vision) => endpoint({ vision })} />
        </div>
      )}
      {s.provider === "OPENAI" && (
        <div className="two-col">
          <Field label="Model" help="Like gpt-5-mini"><input value={s.openAi.model} onChange={(e) => endpoint({ model: e.target.value })} /></Field>
          <Toggle label="It can look at photos" checked={s.openAi.vision} onChange={(vision) => endpoint({ vision })} />
        </div>
      )}
      {s.provider === "ANTHROPIC" && (
        <div className="two-col">
          <Field label="Model"><input value={s.model} onChange={(e) => setS({ ...s, model: e.target.value })} /></Field>
          <Field label="Effort" help="Higher thinks harder, and costs more">
            <select value={s.effort} onChange={(e) => setS({ ...s, effort: e.target.value })}><option value="low">Low</option><option value="medium">Medium</option><option value="high">High</option></select>
          </Field>
        </div>
      )}
      <Field label={keyLabel} help={hasKey ? "Saved. It's never shown again; paste a new one to replace it." : s.provider === "SELF_HOSTED" ? "Ollama needs none; Open WebUI and LM Studio may" : "Not set"}>
        <div className="inline-form">
          <input type="password" autoComplete="off" value={key} onChange={(e) => setKey(e.target.value)} placeholder={hasKey ? "••••••••" : s.provider === "ANTHROPIC" ? "sk-ant-…" : s.provider === "OPENAI" ? "sk-…" : ""} aria-label={keyLabel} />
          <Button onClick={saveKey} disabled={!key.trim()}><KeyRound size={16} /> Save key</Button>
        </div>
      </Field>
      <div className="three-col">
        <Field label="Questions a person may ask a day"><input inputMode="numeric" value={s.dailyLimit} onChange={(e) => setS({ ...s, dailyLimit: Number(e.target.value) || 0 })} /></Field>
        <Toggle label="People may let it log entries" checked={s.allowLogging} onChange={(allowLogging) => setS({ ...s, allowLogging })} />
        <Toggle label="People may turn on what it noticed" help="It reads a short summary of what each person allows, every few hours" checked={s.allowInsights} onChange={(allowInsights) => setS({ ...s, allowInsights })} />
      </div>
      <Toggle label="People may use a self-hosted model of their own" help="Their own address and model instead of this one. It reaches a home network only where webhooks may (Admin › Integrations)." checked={s.allowOwnModels} onChange={(allowOwnModels) => setS({ ...s, allowOwnModels })} />
      <div className="button-row">
        <Button variant="primary" busy={busy} onClick={() => trySave(s)}>Save</Button>
        <Button variant="ghost" disabled={!ready} onClick={test}>Test</Button>
        <Button variant="ghost" disabled={!ready} busy={testing} onClick={modelTest}><Cpu size={16} /> How well does it work?</Button>
        {hasKey && <Button variant="ghost" onClick={removeKey}><Trash2 size={16} /> Remove key</Button>}
      </div>
      {result && <ModelTestResultView result={result} />}
      {s.provider === "SELF_HOSTED" && (
        <details className="model-tier">
          <summary><strong>Which model?</strong> <span className="muted small">Suggestions by how much memory your machine has</span></summary>
          <ModelGuideCard />
        </details>
      )}
      {warn && company && (
        <Modal title={`Using ${company}'s cloud`} onClose={() => setWarn(false)} footer={<>
          <Button variant="ghost" onClick={() => setWarn(false)}>Cancel</Button>
          <Button variant="primary" disabled={!ack} onClick={() => { setWarn(false); void save({ ...s, enabled: true, acknowledgedAt: Date.now() }); }}>Turn it on</Button>
        </>}>
          <p>When people use the assistant, their questions and the health data it looks at to answer are sent to <strong>{company}</strong>, a company outside this server, using your API key and under your account's terms with {company}.</p>
          <p>That can include private health information (mental health, periods, bladder and bowel, medications) for anyone who chooses to let it, and, for those who turn on what it noticed, a summary of their numbers every few hours. Each person has to opt in themselves and choose what it may see; it never sees progress photos, medical records or claims.</p>
          <p className="muted small">A model you run yourself keeps all of this on your own machines instead.</p>
          <Toggle label="I understand, and I'm comfortable offering this on this server" checked={ack} onChange={setAck} />
        </Modal>
      )}
    </section>
  );
}

/** Settings › AI assistant: on or off for you, your own model (where allowed), and what it noticed. */
export function AssistantSettingsCard() {
  const status = useAiStatus();
  if (!status?.available && !status?.ownModelsAllowed) return null;
  const consent: AiConsent | undefined = status.consent;
  return (
    <section className="panel" id="assistant">
      <h2>AI assistant</h2>
      {!status.available ? (
        <p className="muted">Your server lets you use a self-hosted model of your own. Set it up below to use the assistant.</p>
      ) : consent?.acknowledged ? (
        <>
          <p>{status.paused ? "Turned on for you, and paused for now." : "On for you."} It may look at: {consent.modules.map(featureName).join(", ") || "nothing"}. {status.cloud ? `What it looks at goes to ${status.provider}.` : `It runs on ${status.ownModel ? "your own model" : "your server's own model"}${status.host ? ` at ${status.host}` : ""}: nothing goes to a company's cloud.`}</p>
          {status.paused && <PausedNote />}
          <div className="button-row">
            <Link className="btn btn-tonal" to="/assistant">Open</Link>
            <Link className="btn btn-ghost" to="/body/noticed">What it noticed</Link>
            <Link className="btn btn-ghost" to="/assistant/sent">What it's sent</Link>
            <Button variant="ghost" onClick={() => void turnOff()}>Turn off for me</Button>
          </div>
        </>
      ) : (
        <>
          <p className="muted">Your server offers an AI assistant. It's off for you. {status.cloud ? `Turning it on sends your questions and what it looks at to ${status.provider}.` : `It runs on ${status.provider.toLowerCase()}${status.host ? ` at ${status.host}` : ""}, not a company's cloud.`}</p>
          <div className="button-row">
            <Link className="btn btn-ghost" to="/assistant">Read more</Link>
            <Link className="btn btn-ghost" to="/body/noticed">The app's checks on your data</Link>
          </div>
        </>
      )}
      {status.ownModelsAllowed && <OwnModelSetup />}
    </section>
  );
}

/** A person's own self-hosted model: its address, name and any key (never shown again). */
function OwnModelSetup() {
  const load = useLoad(() => api.aiOwnModel().catch(() => null), []);
  const [form, setForm] = useState<AiOwnModelInput | null>(null);
  const [key, setKey] = useState("");
  const [busy, setBusy] = useState(false);
  const [testing, setTesting] = useState(false);
  const [result, setResult] = useState<AiModelTestResult | null>(null);
  useEffect(() => {
    if (!load.loading && !form) {
      const m: AiOwnModel | null | undefined = load.data;
      setForm({ baseUrl: m?.baseUrl ?? "", model: m?.model ?? "", vision: m?.vision ?? false, use: m?.use ?? true });
    }
  }, [load.loading, load.data, form]);
  if (!form) return <Spinner />;
  const saved = load.data;
  const save = async () => {
    setBusy(true);
    try {
      await api.saveAiOwnModel({ ...form, apiKey: key.trim() ? key.trim() : undefined });
      setKey("");
      load.reload();
      toast("Saved. The assistant asks you again what it may see, for this model");
      void loadAiStatus(true);
    } catch (e) { errorToast(e); } finally { setBusy(false); }
  };
  const remove = async () => {
    try { await api.deleteAiOwnModel(); setForm({ baseUrl: "", model: "", vision: false, use: true }); load.reload(); toast("Removed"); void loadAiStatus(true); } catch (e) { errorToast(e); }
  };
  const test = async () => {
    setTesting(true);
    setResult(null);
    try { setResult(await api.testAiOwnModel()); } catch (e) { errorToast(e); } finally { setTesting(false); }
  };
  return (
    <details className="model-tier" open={!!saved}>
      <summary><strong>Your own model</strong> <span className="muted small">{saved ? `${saved.model}, ${saved.use ? "in use" : "not in use"}` : "Use a model you run, instead of the server's"}</span></summary>
      <p className="muted small">Your questions and what the assistant looks at go only to the address you give here: make sure the machine is yours.</p>
      <div className="two-col">
        <Field label="Its address" help="Like http://192.168.1.20:11434/v1 (Ollama) or https://ai.example.org/api (Open WebUI)">
          <input value={form.baseUrl} onChange={(e) => setForm({ ...form, baseUrl: e.target.value })} autoComplete="off" />
        </Field>
        <Field label="Model"><input value={form.model} onChange={(e) => setForm({ ...form, model: e.target.value })} placeholder="qwen3.5:9b" /></Field>
        <Field label="Its API key (if it needs one)" help={saved?.hasKey ? "Saved. Paste a new one to replace it." : undefined}>
          <input type="password" autoComplete="off" value={key} onChange={(e) => setKey(e.target.value)} placeholder={saved?.hasKey ? "••••••••" : ""} />
        </Field>
        <div>
          <Toggle label="It can look at photos" checked={form.vision} onChange={(vision) => setForm({ ...form, vision })} />
          <Toggle label="Use it for my assistant" checked={form.use} onChange={(use) => setForm({ ...form, use })} />
        </div>
      </div>
      <div className="button-row">
        <Button variant="primary" busy={busy} disabled={!form.baseUrl.trim() || !form.model.trim()} onClick={save}>Save</Button>
        {saved && <Button variant="ghost" busy={testing} onClick={test}><Cpu size={16} /> How well does it work?</Button>}
        {saved && <Button variant="ghost" onClick={remove}><Trash2 size={16} /> Remove</Button>}
      </div>
      {result && <ModelTestResultView result={result} />}
      <details className="model-tier">
        <summary><strong>Which model?</strong></summary>
        <ModelGuideCard />
      </details>
    </details>
  );
}
