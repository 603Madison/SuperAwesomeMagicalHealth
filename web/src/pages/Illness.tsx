import { useEffect, useState } from "react";
import { Link, useNavigate, useParams, useSearchParams } from "react-router-dom";
import {
  Activity, CalendarRange, ClipboardCheck, FlaskConical, HeartHandshake, History, LineChart as LineIcon, Pencil, Phone, Pill, Plus, Smile, Sparkles,
  Stethoscope, Thermometer, Trash2,
} from "lucide-react";
import { useModules } from "../App";
import { api } from "../lib/api";
import { clock, dayLabel, isoDate, shortDate, useUnits } from "../lib/format";
import { ILLNESS_PATH, load, nextLevel, startFrom, symptomWords, tempText, tempToC } from "../lib/illness";
import {
  ILLNESS_FEELINGS, ILLNESS_HELPS, ILLNESS_LEVELS, ILLNESS_LIKE, ILLNESS_ONSETS, ILLNESS_SYMPTOMS, ILLNESS_TESTS, layoutKey,
  type IllnessCheckIn, type IllnessEpisode, type IllnessLike, type IllnessOnset, type IllnessPast, type IllnessTestKind, type IllnessTestResult, type IllnessView,
} from "../lib/types";
import { useReadOnly } from "../lib/viewing";
import { BarChart, LineChart } from "../components/charts";
import { loggedSomething, useLogged } from "../components/logStore";
import { Button, Card, DateTimeInput, Empty, ErrorNotice, Field, Menu, Modal, PageHeader, Spinner, Stat, errorToast, toast, useLoad } from "../components/ui";
import { useArrange, type Section } from "../components/Arrange";
import "./illness.css";

/*
 * Feeling ill: a cold, flu or COVID, from when it began to feeling better. The server works out
 * which it looks most like, the stage, the trend and what often comes next (insights/Illness.kt);
 * this page says it, plainly, and always says when to get help. Never a diagnosis: only a test can
 * tell COVID and flu apart. /symptoms/illness is the one going on (or a way to start one);
 * /symptoms/illness/:id is one from before.
 */

const LABELS: Record<string, string> = Object.fromEntries(ILLNESS_SYMPTOMS.map((s) => [s.id, s.label]));
const LIKES = Object.keys(ILLNESS_LIKE) as IllnessLike[];

export function Illness() {
  const { id } = useParams();
  const [params, setParams] = useSearchParams();
  const readOnly = useReadOnly();
  const logged = useLogged();
  const overview = useLoad(() => (id ? Promise.resolve(null) : api.illness()), [id, logged]);
  const one = useLoad(() => (id ? api.illnessEpisode(id) : Promise.resolve(null)), [id, logged]);
  const view = id ? one.data : overview.data?.open ?? null;
  const past = overview.data?.past ?? [];
  const loading = id ? one.loading && !one.data : overview.loading && !overview.data;
  const error = id ? one.error : overview.error;
  const reload = () => { overview.reload(); one.reload(); loggedSomething(); };

  const [starting, setStarting] = useState<number | null>(null);
  const [checking, setChecking] = useState<IllnessCheckIn | null>(null);
  const [testing, setTesting] = useState(false);
  const [editing, setEditing] = useState(false);
  const [ending, setEnding] = useState(false);

  // ?checkin=1 (Today, the +, Care) and ?start=<when signs began> (a health alert): once loaded, the dialog it asks for.
  useEffect(() => {
    if (readOnly || id || !overview.data) return;
    const start = params.get("start");
    const checkin = params.get("checkin");
    if (!start && !checkin) return;
    const open = overview.data.open;
    if (open && open.episode.end == null) setChecking(startFrom(open.checkIns[open.checkIns.length - 1], Date.now()));
    else setStarting(start && Number(start) > 1 ? Number(start) : Date.now());
    setParams({}, { replace: true });
  }, [overview.data, params, readOnly, id, setParams]);

  const sections = useSections(view ?? null, id ? [] : past, readOnly, {
    onCheckIn: setChecking, onTest: () => setTesting(true), onEdit: () => setEditing(true), onEnd: () => setEnding(true), onChanged: reload,
  });
  const arranged = useArrange(layoutKey("illness"), "Feeling ill", sections);
  const ongoing = view != null && view.episode.end == null;

  return (
    <div className="page illness-page">
      <PageHeader title="Feeling ill" subtitle={view ? view.line : "A cold, flu or COVID, day by day"} actions={<>
        {!readOnly && ongoing && <Button variant="primary" onClick={() => setChecking(startFrom(view.checkIns[view.checkIns.length - 1], Date.now()))}><ClipboardCheck size={18} /> Check in</Button>}
        {!readOnly && !view && !id && !loading && <Button variant="primary" onClick={() => setStarting(Date.now())}><Plus size={18} /> I'm feeling ill</Button>}
        {view && arranged.button}
      </>} />
      {error && <ErrorNotice message={error} onRetry={reload} />}
      {loading && <Spinner />}
      {!loading && !error && !view && !id && (
        <div className="grid grid-2">
          <Card className="span-2">
            <Empty icon={<Thermometer size={28} />} title="Not feeling well?">
              <p>Track a cold, flu or COVID day by day: what you feel, any tests, and what helps. You'll see which it looks most like, where it usually is by now, and when people tend to feel better.</p>
            </Empty>
          </Card>
          {past.length > 0 && <PastList past={past} />}
        </div>
      )}
      {view && (
        <>
          {view.course.callDoctor && <CallDoctor text={view.course.callDoctor} />}
          <HelpCard view={view} />
          {arranged.render()}
        </>
      )}

      {starting != null && <StartDialog onset={starting} onClose={() => setStarting(null)} onSaved={reload} />}
      {checking && view && <CheckInDialog view={view} initial={checking} onClose={() => setChecking(null)} onSaved={reload} />}
      {testing && view && <TestDialog episodeId={view.episode.id!} onset={view.episode.onset} onClose={() => setTesting(false)} onSaved={reload} />}
      {editing && view && <EpisodeDialog episode={view.episode} onClose={() => setEditing(false)} onSaved={reload} />}
      {ending && view && <EndDialog episode={view.episode} onClose={() => setEnding(false)} onSaved={reload} />}
    </div>
  );
}

interface Handlers {
  onCheckIn: (c: IllnessCheckIn) => void;
  onTest: () => void;
  onEdit: () => void;
  onEnd: () => void;
  onChanged: () => void;
}

/** The page's sections, for the person's order (layout "web.illness"; the ids are saved: never rename one). None without an episode. */
function useSections(view: IllnessView | null, past: IllnessPast[], readOnly: boolean, h: Handlers): Section[] {
  const units = useUnits();
  const on = useModules();
  const navigate = useNavigate();
  if (!view) return [];
  const imperial = units === "IMPERIAL";
  const { onCheckIn, onTest, onEdit, onEnd, onChanged } = h;
  const { episode: e, picture: p, course: c } = view;
  const ongoing = e.end == null;
  const tests = [...e.tests].sort((a, b) => b.at - a.at);
  const checkIns = [...view.checkIns].sort((a, b) => b.at - a.at);
  const helped = countHelps(view.checkIns);
  const temps = view.days.some((d) => d.temperatureC != null);
  const heart = view.days.some((d) => d.restingHr != null);
  const remove = async () => {
    if (!e.id || !window.confirm("Delete this illness, with its check-ins and tests? This can't be undone.")) return;
    try { await api.deleteIllness(e.id); toast("Deleted"); onChanged(); navigate(ILLNESS_PATH, { replace: true }); } catch (err) { errorToast(err); }
  };
  const run = (work: () => Promise<unknown>, done: string) => async () => { try { await work(); toast(done); onChanged(); } catch (err) { errorToast(err); } };

  const sections: Section[] = [
    { id: "now", label: "How it's going", node: (
      <Card title={ongoing ? `Day ${c.day}` : `Felt ill for ${c.day} ${c.day === 1 ? "day" : "days"}`} icon={<Activity size={18} />} className="span-2 illness-now"
        action={!readOnly && <Menu label="More for this illness" trigger={<Pencil size={16} />} items={[
          { label: "Change when it began", icon: <Pencil size={18} />, onSelect: onEdit },
          ...(ongoing ? [{ label: "I feel better", icon: <Smile size={18} />, onSelect: onEnd }] : [
            { label: "Not over yet", icon: <Activity size={18} />, onSelect: run(() => api.updateIllness({ ...e, end: undefined }), "Opened again") },
          ]),
          { label: "Delete", icon: <Trash2 size={18} />, danger: true, onSelect: () => void remove() },
        ]} />}>
        <div className="stats">
          <Stat label="Most like" value={p.mostLike ? ILLNESS_LIKE[p.mostLike].label : "Too early to say"} sub={p.tested ? "From your test" : p.alsoPossible.length ? `${p.alsoPossible.map((l) => ILLNESS_LIKE[l].label).join(" or ")} also possible` : undefined} />
          <Stat label="Trend" value={TREND_WORDS[c.trend]} sub={c.trend === "UNKNOWN" ? c.trendText : undefined} />
          {c.feverDays > 0 && <Stat label="Days with a fever" value={c.feverDays} sub={c.lastFeverAt ? `The last: ${dayLabel(isoDate(new Date(c.lastFeverAt))).toLowerCase()}` : undefined} />}
        </div>
        <p className="illness-stage">{c.stage}</p>
        {c.betterBy && <p>{c.betterBy}</p>}
        {ongoing && !view.checkedInToday && !readOnly && <Button variant="primary" onClick={() => onCheckIn(startFrom(view.checkIns[view.checkIns.length - 1], Date.now()))}><ClipboardCheck size={18} /> How are you feeling today?</Button>}
        {ongoing && view.checkedInToday && !readOnly && <p className="muted small">Checked in today. Check in again any time things change.</p>}
        {!ongoing && e.end != null && <p className="muted small">Felt better {dayLabel(isoDate(new Date(e.end))).toLowerCase()}.</p>}
      </Card>
    ) },
    { id: "picture", label: "Which it looks most like", node: (
      <Card title={p.headline} icon={<Sparkles size={18} />}>
        {p.reasons.length > 0 && (
          <ul className="illness-reasons">
            {p.reasons.map((r, i) => <li key={i} className={r.supports ? "is-for" : "is-against"}><span className={`illness-like like-${r.like.toLowerCase()}`}>{ILLNESS_LIKE[r.like].label}</span> {r.text}</li>)}
          </ul>
        )}
        {p.testAdvice && <p className="illness-test-advice">{p.testAdvice}</p>}
        <p className="muted small">{p.onlyATest} This is a guide from public-health advice, not a diagnosis.</p>
      </Card>
    ) },
    { id: "next", label: "What's next", node: (
      <Card title="What often comes next" icon={<CalendarRange size={18} />}>
        {c.next.length > 0 ? <ul className="illness-list">{c.next.map((n) => <li key={n}>{n}</li>)}</ul> : <p className="muted">Check in a few times to see what's next.</p>}
        {ongoing && <><h4 className="illness-sub">Being around others</h4><p>{c.aroundOthers}</p></>}
      </Card>
    ) },
    { id: "chart", label: "Day by day", when: view.days.length > 0, node: (
      <Card title="Day by day" icon={<LineIcon size={18} />} className="span-2">
        {view.days.some((d) => d.load != null) ? (
          <BarChart label="How unwell, from your check-ins (higher is worse)" color="var(--c3)" height={140} labelEvery={Math.ceil(view.days.length / 10)}
            formatY={(v) => `${v} · ${v === 0 ? "well" : v <= 4 ? "a little unwell" : v <= 9 ? "unwell" : "very unwell"}`}
            bars={view.days.map((d, i) => ({ key: d.date, label: `Day ${i + 1}`, value: d.load ?? null, detail: shortDate(d.date) }))} />
        ) : <p className="muted">Your check-ins will show here, day by day.</p>}
        {temps && (
          <LineChart label="Temperature" color="var(--c1)" dots height={140}
            points={view.days.map((d, i) => ({ x: i + 1, y: d.temperatureC != null ? (imperial ? d.temperatureC * 1.8 + 32 : d.temperatureC) : null }))}
            formatX={(x) => `Day ${x}`} formatY={(y) => `${y.toFixed(1)} ${imperial ? "°F" : "°C"}`} usual={imperial ? 100.4 : 38} />
        )}
        {heart && (
          <LineChart label="Resting heart rate" color="var(--c2)" dots height={120}
            points={view.days.map((d, i) => ({ x: i + 1, y: d.restingHr ?? null }))}
            formatX={(x) => `Day ${x}`} formatY={(y) => `${Math.round(y)} bpm`} usual={view.usual?.restingHr} />
        )}
        {(temps || heart) && <p className="muted small">{temps ? `The dotted line on temperature is ${tempText(38, imperial)}, where a fever starts. ` : ""}{heart && view.usual?.restingHr ? "On heart rate, it's your usual before this began." : ""}</p>}
      </Card>
    ) },
    { id: "tests", label: "Tests", node: (
      <Card title="Tests" icon={<FlaskConical size={18} />} action={!readOnly && <Button variant="ghost" onClick={onTest}><Plus size={16} /> Add a test</Button>}>
        {tests.length === 0 ? <p className="muted">No tests yet. A COVID or flu test is the only way to tell them apart.</p> : (
          <ul className="rows">
            {tests.map((t) => (
              <li key={t.id ?? t.at} className="row">
                <div className={`row-icon illness-result is-${t.result.toLowerCase()}`}><FlaskConical size={16} /></div>
                <div className="row-main">
                  <div className="row-title">{ILLNESS_TESTS.find((k) => k.id === t.kind)?.label} · {t.result === "POSITIVE" ? "positive" : "negative"}</div>
                  <div className="row-sub">{dayLabel(isoDate(new Date(t.at)))}, {clock(t.at)}</div>
                </div>
                {!readOnly && t.id && <div className="row-actions">
                  <Menu label="More for this test" trigger={<Pencil size={16} />} items={[
                    { label: "Delete", icon: <Trash2 size={18} />, danger: true, onSelect: run(() => api.deleteIllnessTest(e.id!, t.id!), "Test deleted") },
                  ]} />
                </div>}
              </li>
            ))}
          </ul>
        )}
      </Card>
    ) },
    { id: "checkins", label: "Check-ins", node: (
      <Card title="Check-ins" icon={<ClipboardCheck size={18} />}>
        {checkIns.length === 0 ? <p className="muted">None yet.</p> : (
          <ul className="rows">
            {checkIns.slice(0, 30).map((ci) => (
              <li key={ci.id ?? ci.at} className="row">
                <div className="row-icon illness-load">{load(ci)}</div>
                <div className="row-main">
                  <div className="row-title">{symptomWords(ci, LABELS, ILLNESS_LEVELS)}</div>
                  <div className="row-sub">
                    {[`${dayLabel(isoDate(new Date(ci.at)))}, ${clock(ci.at)}`, ci.feeling != null && ILLNESS_FEELINGS[ci.feeling - 1]?.toLowerCase(),
                      ci.temperatureC != null && tempText(ci.temperatureC, imperial), (ci.helps ?? []).length > 0 && `helped: ${(ci.helps ?? []).join(", ")}`, ci.note].filter(Boolean).join(" · ")}
                  </div>
                </div>
                {!readOnly && ci.id && <div className="row-actions">
                  <Menu label="More for this check-in" trigger={<Pencil size={16} />} items={[
                    { label: "Edit", icon: <Pencil size={18} />, onSelect: () => onCheckIn(ci) },
                    { label: "Delete", icon: <Trash2 size={18} />, danger: true, onSelect: run(() => api.deleteIllnessCheckIn(e.id!, ci.id!), "Check-in deleted") },
                  ]} />
                </div>}
              </li>
            ))}
          </ul>
        )}
      </Card>
    ) },
    { id: "helps", label: "What helps", when: helped.length > 0 || view.medicines.length > 0, node: (
      <Card title="What helps" icon={<HeartHandshake size={18} />}>
        {helped.length > 0 && <div className="tag-list">{helped.map(([h, n]) => <span key={h} className="chip is-static">{h} <span className="muted">{n}</span></span>)}</div>}
        {view.medicines.length > 0 && (
          <>
            <h4 className="illness-sub">From Medications</h4>
            <div className="tag-list">{view.medicines.map((m) => <span key={m} className="chip is-static"><Pill size={14} aria-hidden="true" /> {m}</span>)}</div>
          </>
        )}
        {on.includes("MEDICATIONS") && !readOnly && ongoing && <p className="muted small">Medicines you take go in <Link to="/meds">Medications</Link>, and show here.</p>}
      </Card>
    ) },
    { id: "devices", label: "What your devices noticed", when: view.signs.length > 0, node: (
      <Card title="What your devices noticed" icon={<Stethoscope size={18} />}>
        <ul className="illness-list">{view.signs.map((s) => <li key={s}>{s}</li>)}</ul>
      </Card>
    ) },
    { id: "past", label: "Before", when: past.length > 0, node: <PastList past={past} /> },
  ];
  return sections;
}

const TREND_WORDS: Record<IllnessView["course"]["trend"], string> = {
  UNKNOWN: "Not yet", EASING: "Easing", STEADY: "About the same", WORSENING: "Getting worse", WORSE_AGAIN: "Worse again",
};

/** What helped, most often first. */
function countHelps(checkIns: IllnessCheckIn[]): [string, number][] {
  const counts = new Map<string, number>();
  for (const c of checkIns) for (const h of c.helps ?? []) counts.set(h, (counts.get(h) ?? 0) + 1);
  return [...counts.entries()].sort((a, b) => b[1] - a[1]);
}

/** The gentle nudge: longer than usual, or worse after getting better. */
function CallDoctor({ text }: { text: string }) {
  return (
    <div className="illness-doctor" role="status">
      <Phone size={20} aria-hidden="true" />
      <div><h4>Worth a call to your doctor</h4><p>{text}</p></div>
    </div>
  );
}

/** When to get help: always on the page, never arranged away. */
function HelpCard({ view }: { view: IllnessView }) {
  const h = view.help;
  return (
    <section className="illness-help" aria-labelledby="illness-help">
      <h2 id="illness-help" className="illness-help-title">When to get help</h2>
      {h.earlyCall && (
        <div className="illness-early">
          <p><strong>{h.earlyCall}</strong></p>
          {h.earlyReasons.length > 0 && <p className="muted small">Why: {h.earlyReasons.join(", ")}.</p>}
        </div>
      )}
      <div className="alert-urgent">
        <Phone size={20} aria-hidden="true" />
        <div>
          <h4>{h.emergencyTitle}</h4>
          <ul>{h.emergency.map((x) => <li key={x}>{x}</li>)}</ul>
        </div>
      </div>
      <div className="illness-doctor-list">
        <h4>{h.doctorTitle}</h4>
        <ul>{h.doctor.map((x) => <li key={x}>{x}</li>)}</ul>
      </div>
    </section>
  );
}

function PastList({ past }: { past: IllnessPast[] }) {
  return (
    <Card title="Before" icon={<History size={18} />} className="span-2">
      <ul className="rows">
        {past.map((x) => (
          <li key={x.id}>
            <Link to={`${ILLNESS_PATH}/${encodeURIComponent(x.id)}`} className="row illness-past">
              <div className="row-icon"><Thermometer size={16} /></div>
              <div className="row-main">
                <div className="row-title">{x.mostLike ? (x.tested ? `${ILLNESS_LIKE[x.mostLike].label}, from a test` : `Most like ${ILLNESS_LIKE[x.mostLike].inSentence}`) : "Feeling ill"}</div>
                <div className="row-sub">{shortDate(isoDate(new Date(x.onset)))} · {x.days} {x.days === 1 ? "day" : "days"}{x.end == null ? " · not marked better" : ""}</div>
              </div>
            </Link>
          </li>
        ))}
      </ul>
    </Card>
  );
}

// ---------------------------------------------------------------- Dialogs

/** The symptoms, as chips: each tap goes a little, quite bad, very bad, then off. */
function SymptomChips({ value, onChange }: { value: Partial<Record<string, number>>; onChange: (v: Partial<Record<string, number>>) => void }) {
  return (
    <Field label="What you feel" help="Tap again for worse; a fourth tap takes it off.">
      <div className="tag-list illness-chips">
        {ILLNESS_SYMPTOMS.map((s) => {
          const level = value[s.id] ?? 0;
          return (
            <button key={s.id} type="button" className={`chip ${level > 0 ? `is-on level-${level}` : ""}`} aria-pressed={level > 0}
              aria-label={`${s.label}: ${level > 0 ? ILLNESS_LEVELS[level - 1].toLowerCase() : "not there"}`}
              onClick={() => { const n = nextLevel(level); const next = { ...value }; if (n === 0) delete next[s.id]; else next[s.id] = n; onChange(next); }}>
              {s.label}{level > 0 && <span className="illness-level"> · {ILLNESS_LEVELS[level - 1].toLowerCase()}</span>}
            </button>
          );
        })}
      </div>
    </Field>
  );
}

function Words({ label, options, value, onChange, placeholder }: { label: string; options: string[]; value: string[]; onChange: (v: string[]) => void; placeholder: string }) {
  const [custom, setCustom] = useState("");
  const add = () => { const t = custom.trim().toLowerCase(); if (t && !value.includes(t)) onChange([...value, t]); setCustom(""); };
  return (
    <Field label={label}>
      <div className="tag-list">
        {[...new Set([...options, ...value])].map((o) => (
          <button key={o} type="button" className={`chip ${value.includes(o) ? "is-on" : ""}`} aria-pressed={value.includes(o)} onClick={() => onChange(value.includes(o) ? value.filter((x) => x !== o) : [...value, o])}>{o}</button>
        ))}
        <span className="chip-add">
          <input value={custom} onChange={(e) => setCustom(e.target.value)} onBlur={add} onKeyDown={(e) => { if (e.key === "Enter") { e.preventDefault(); add(); } }} placeholder={placeholder} aria-label={`Add to ${label.toLowerCase()}`} />
        </span>
      </div>
    </Field>
  );
}

function Feeling({ value, onChange }: { value?: number; onChange: (n?: number) => void }) {
  return (
    <Field label="Overall">
      <div className="tag-list" role="radiogroup" aria-label="How you feel overall">
        {ILLNESS_FEELINGS.map((f, i) => (
          <button key={f} type="button" role="radio" aria-checked={value === i + 1} className={`chip ${value === i + 1 ? "is-on" : ""}`} onClick={() => onChange(value === i + 1 ? undefined : i + 1)}>{f}</button>
        ))}
      </div>
    </Field>
  );
}

/** What's asked at each check-in (and when starting). */
function CheckInFields({ c, onChange, temp, onTemp }: { c: IllnessCheckIn; onChange: (c: IllnessCheckIn) => void; temp: string; onTemp: (t: string) => void }) {
  const imperial = useUnits() === "IMPERIAL";
  const on = useModules();
  const typed = tempToC(temp, imperial);
  return (
    <>
      <SymptomChips value={c.symptoms} onChange={(symptoms) => onChange({ ...c, symptoms })} />
      {(c.symptoms.SHORT_OF_BREATH ?? 0) >= 2 && (
        <p className="illness-warn" role="note">If it's hard to breathe, or getting harder, call your local emergency number now.</p>
      )}
      <Words label="Anything else" options={[]} value={c.other ?? []} onChange={(other) => onChange({ ...c, other })} placeholder="e.g. earache" />
      <Feeling value={c.feeling} onChange={(feeling) => onChange({ ...c, feeling })} />
      <div className="two-col">
        <Field label={`Temperature (${imperial ? "°F" : "°C"})`} help={temp && typed == null ? "That doesn't look like a body temperature" : "Optional: a thermometer's own readings come in by themselves"}>
          <input inputMode="decimal" value={temp} onChange={(e) => onTemp(e.target.value)} placeholder={imperial ? "e.g. 100.4" : "e.g. 38.0"} />
        </Field>
        <Field label="Note"><input value={c.note ?? ""} onChange={(e) => onChange({ ...c, note: e.target.value || undefined })} /></Field>
      </div>
      <Words label="What helped" options={ILLNESS_HELPS} value={c.helps ?? []} onChange={(helps) => onChange({ ...c, helps })} placeholder="Add your own" />
      {on.includes("MEDICATIONS") && <p className="muted small">Took a medicine? Log it in <Link to="/meds">Medications</Link> and it shows here too.</p>}
    </>
  );
}

function StartDialog({ onset: given, onClose, onSaved }: { onset: number; onClose: () => void; onSaved: () => void }) {
  const imperial = useUnits() === "IMPERIAL";
  const [onset, setOnset] = useState(given);
  const [kind, setKind] = useState<IllnessOnset | undefined>();
  const [exposure, setExposure] = useState<IllnessLike[]>([]);
  const [c, setC] = useState<IllnessCheckIn>({ at: Date.now(), symptoms: {}, other: [], helps: [] });
  const [temp, setTemp] = useState("");
  const [busy, setBusy] = useState(false);
  const save = async () => {
    setBusy(true);
    try {
      const any = Object.keys(c.symptoms).length > 0 || (c.other ?? []).length > 0 || c.feeling != null || temp.trim() !== "";
      const temperatureC = tempToC(temp, imperial) ?? undefined;
      await api.startIllness({ onset, onsetKind: kind, exposure, checkIn: any ? { ...c, at: Date.now(), temperatureC } : undefined });
      toast("Started. Rest up, and check in each day.");
      onSaved();
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal wide title="I'm feeling ill" subtitle="A few things to start with; all of it can change later." onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={save}>Start</Button></>}>
      <Field label="When it began"><DateTimeInput value={onset} max={localMax()} onChange={setOnset} /></Field>
      <Field label="How it began">
        <div className="tag-list" role="radiogroup" aria-label="How it began">
          {ILLNESS_ONSETS.map((o) => <button key={o.id} type="button" role="radio" aria-checked={kind === o.id} className={`chip ${kind === o.id ? "is-on" : ""}`} onClick={() => setKind(kind === o.id ? undefined : o.id)}>{o.label}</button>)}
        </div>
      </Field>
      <Field label="Someone you've been around had" help="Only if a test or a doctor said so.">
        <div className="tag-list">
          {LIKES.map((l) => <button key={l} type="button" className={`chip ${exposure.includes(l) ? "is-on" : ""}`} aria-pressed={exposure.includes(l)} onClick={() => setExposure(exposure.includes(l) ? exposure.filter((x) => x !== l) : [...exposure, l])}>{ILLNESS_LIKE[l].label}</button>)}
        </div>
      </Field>
      <CheckInFields c={c} onChange={setC} temp={temp} onTemp={setTemp} />
    </Modal>
  );
}

function CheckInDialog({ view, initial, onClose, onSaved }: { view: IllnessView; initial: IllnessCheckIn; onClose: () => void; onSaved: () => void }) {
  const imperial = useUnits() === "IMPERIAL";
  const [c, setC] = useState<IllnessCheckIn>(initial);
  const [temp, setTemp] = useState(initial.temperatureC != null ? (imperial ? initial.temperatureC * 1.8 + 32 : initial.temperatureC).toFixed(1) : "");
  const [busy, setBusy] = useState(false);
  const save = async () => {
    setBusy(true);
    try {
      await api.saveIllnessCheckIn(view.episode.id!, { ...c, temperatureC: tempToC(temp, imperial) ?? undefined });
      toast("Checked in");
      onSaved();
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal wide title={initial.id ? "Edit check-in" : "How are you feeling?"} subtitle={initial.id ? undefined : `Day ${view.course.day}. Yesterday's symptoms are filled in: change what's different.`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={save}>Save</Button></>}>
      {initial.id && <Field label="When"><DateTimeInput value={c.at} onChange={(at) => setC({ ...c, at })} /></Field>}
      <CheckInFields c={c} onChange={setC} temp={temp} onTemp={setTemp} />
    </Modal>
  );
}

function TestDialog({ episodeId, onset, onClose, onSaved }: { episodeId: string; onset: number; onClose: () => void; onSaved: () => void }) {
  const [at, setAt] = useState(Date.now());
  const [kind, setKind] = useState<IllnessTestKind>("COVID_HOME");
  const [result, setResult] = useState<IllnessTestResult | null>(null);
  const [busy, setBusy] = useState(false);
  const save = async () => {
    if (!result) return;
    setBusy(true);
    try { await api.addIllnessTest(episodeId, { at, kind, result }); toast("Test added"); onSaved(); onClose(); } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title="Add a test" onClose={onClose} footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={!result} onClick={save}>Save</Button></>}>
      <Field label="Which test">
        <div className="tag-list" role="radiogroup" aria-label="Which test">
          {ILLNESS_TESTS.map((t) => <button key={t.id} type="button" role="radio" aria-checked={kind === t.id} className={`chip ${kind === t.id ? "is-on" : ""}`} onClick={() => setKind(t.id)}>{t.label}</button>)}
        </div>
      </Field>
      <Field label="Result">
        <div className="tag-list" role="radiogroup" aria-label="Result">
          {(["POSITIVE", "NEGATIVE"] as const).map((r) => <button key={r} type="button" role="radio" aria-checked={result === r} className={`chip ${result === r ? "is-on" : ""}`} onClick={() => setResult(r)}>{r === "POSITIVE" ? "Positive" : "Negative"}</button>)}
        </div>
      </Field>
      <Field label="When"><DateTimeInput value={at} min={localMin(onset)} max={localMax()} onChange={setAt} /></Field>
      {kind === "COVID_HOME" && result === "NEGATIVE" && <p className="muted small">One negative home test isn't the final word: testing again 48 hours later tells you more.</p>}
    </Modal>
  );
}

function EpisodeDialog({ episode, onClose, onSaved }: { episode: IllnessEpisode; onClose: () => void; onSaved: () => void }) {
  const [e, setE] = useState(episode);
  const [busy, setBusy] = useState(false);
  const save = async () => {
    setBusy(true);
    try { await api.updateIllness(e); toast("Saved"); onSaved(); onClose(); } catch (err) { errorToast(err); setBusy(false); }
  };
  return (
    <Modal title="When it began" onClose={onClose} footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={save}>Save</Button></>}>
      <Field label="Symptoms began"><DateTimeInput value={e.onset} max={localMax()} onChange={(onset) => setE({ ...e, onset })} /></Field>
      <Field label="How it began">
        <div className="tag-list" role="radiogroup" aria-label="How it began">
          {ILLNESS_ONSETS.map((o) => <button key={o.id} type="button" role="radio" aria-checked={e.onsetKind === o.id} className={`chip ${e.onsetKind === o.id ? "is-on" : ""}`} onClick={() => setE({ ...e, onsetKind: e.onsetKind === o.id ? undefined : o.id })}>{o.label}</button>)}
        </div>
      </Field>
      <Field label="Someone you've been around had" help="Only if a test or a doctor said so.">
        <div className="tag-list">
          {LIKES.map((l) => <button key={l} type="button" className={`chip ${e.exposure.includes(l) ? "is-on" : ""}`} aria-pressed={e.exposure.includes(l)} onClick={() => setE({ ...e, exposure: e.exposure.includes(l) ? e.exposure.filter((x) => x !== l) : [...e.exposure, l] })}>{ILLNESS_LIKE[l].label}</button>)}
        </div>
      </Field>
      {e.end != null && <Field label="Felt better"><DateTimeInput value={e.end} min={localMin(e.onset)} max={localMax()} onChange={(end) => setE({ ...e, end })} /></Field>}
      <Field label="Note"><textarea rows={2} value={e.note ?? ""} onChange={(x) => setE({ ...e, note: x.target.value || undefined })} /></Field>
    </Modal>
  );
}

function EndDialog({ episode, onClose, onSaved }: { episode: IllnessEpisode; onClose: () => void; onSaved: () => void }) {
  const [at, setAt] = useState(Date.now());
  const [busy, setBusy] = useState(false);
  const save = async () => {
    setBusy(true);
    try { await api.endIllness(episode.id!, at); toast("Glad you're feeling better. It's kept in your history."); onSaved(); onClose(); } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title="I feel better" onClose={onClose} footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={save}>Save</Button></>}>
      <p>Glad to hear it. A cough or tiredness can hang on for a while after the rest clears; that's common.</p>
      <Field label="Since"><DateTimeInput value={at} min={localMin(episode.onset)} max={localMax()} onChange={setAt} /></Field>
    </Modal>
  );
}

const pad = (n: number) => String(n).padStart(2, "0");
/** A datetime-local bound from a time. */
function localMin(ms: number): string {
  const d = new Date(ms);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}
const localMax = () => localMin(Date.now() + 60_000);
