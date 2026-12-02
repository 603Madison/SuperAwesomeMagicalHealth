import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Navigate, useLocation, useNavigate } from "react-router-dom";
import { ArrowLeft, Pause, Play, Square } from "lucide-react";
import { api } from "../lib/api";
import { F, setField, useFields } from "../lib/fields";
import {
  BACKGROUNDS, BACKGROUND_LEVELS, FADE_OUT_S, FELT_WORDS, PACER_WORDS, START, TEXT_ONLY, advance, afterWords, buildTimeline, clipsFor, clockText,
  heardAs, isDone, listenChoices, loggedMinutes, pacerAt, resolveBackground, resolveLevel, resolveListen, splitSentences, timeLeft, timingVoice,
  totalSeconds, voiceOverdue, worthLogging, type Background, type BackgroundLevel, type Heard, type Position,
} from "../lib/meditation";
import { ClipLoader, SoundStage, prepareClips } from "../lib/meditationAudio";
import {
  hush, rememberBackground, rememberLevel, rememberListen, rememberedBackground, rememberedLevel, rememberedListen, speak, speechSupported,
  useLocalVoice, useReducedMotion, useWakeLock,
} from "../lib/speech";
import type { Meditation, MeditationSession } from "../lib/types";
import { useReadOnly } from "../lib/viewing";
import { loggedSomething } from "../components/logStore";
import { Spinner, errorToast, useLoad } from "../components/ui";
import { loadMeditations } from "./Meditation";
import "./meditation.css";

/*
 * Playing a guided meditation (/meditation/play/<id>), filling the screen: always dark and dim,
 * whatever the theme. Before it begins, the voice (Warm, Soft, or text only: remembered here) and
 * an optional background sound (soft rain or a low hum, made on this device, at one of two levels).
 * Begin fetches and decodes the voice's recordings first ("Getting ready…"; they're kept on the
 * device for good, so the next time is instant and works offline).
 *
 * For each step its words show, large and calm, while its recording plays to the end; a recording
 * that can't be played is read by this device's own offline voice instead, or just shown. Then the
 * breathing pacer, a slowly growing and shrinking circle ("Breathe in", "Breathe out"; just the
 * words for anyone who'd rather less moved); then quiet. A soft chime at the start and the end.
 * Pause, carry on or stop, with the time left; the screen stays on.
 *
 * At the end (or stopped after a minute or more), the session is logged; then, while the field
 * shows, a gentle "How do you feel?" that can be skipped.
 */

const TICK_MS = 200;
/** Between sentences of the device's voice, a breath's quiet. */
const SENTENCE_GAP_MS = 350;
/** "Getting ready…" waits at most this long; recordings still on their way are used as they come. */
const READY_LIMIT_MS = 25_000;

type Phase = "ready" | "loading" | "playing" | "ended";

export function MeditationPlayer() {
  const location = useLocation();
  const navigate = useNavigate();
  const readOnly = useReadOnly();
  const id = decodeURIComponent(location.pathname.split("/")[3] ?? "");
  const list = useLoad(() => loadMeditations(), []);
  const meditation = list.data?.find((m) => m.id === id);

  const leave = useCallback(() => (location.key !== "default" ? navigate(-1) : navigate("/meditation", { replace: true })), [location.key, navigate]);

  if (readOnly) return <Navigate to="/meditation" replace />;
  return (
    <div className="med-player" role="main" aria-label="Meditation">
      {meditation ? <Player key={meditation.id} meditation={meditation} onLeave={leave} />
        : list.error ? <Gone text="This meditation couldn't load. Check the connection, then try again." onLeave={leave} />
        : list.data ? <Gone text="That meditation isn't here any more." onLeave={leave} />
        : <div className="med-center"><Spinner size={28} /></div>}
    </div>
  );
}

function Gone({ text, onLeave }: { text: string; onLeave: () => void }) {
  return (
    <>
      <div className="med-top"><BackButton onClick={onLeave} /></div>
      <div className="med-center"><p className="med-say is-small">{text}</p></div>
    </>
  );
}

function BackButton({ onClick, label = "Back" }: { onClick: () => void; label?: string }) {
  return <button type="button" className="med-icon-btn" onClick={onClick} aria-label={label} title={label}><ArrowLeft size={22} /></button>;
}

function Player({ meditation, onLeave }: { meditation: Meditation; onLeave: () => void }) {
  const voices = useMemo(() => meditation.voices ?? [], [meditation]);
  const [choice, setChoice] = useState(() => resolveListen(rememberedListen(), voices));
  const [background, setBackground] = useState<Background>(() => resolveBackground(rememberedBackground()));
  const [level, setLevel] = useState<BackgroundLevel>(() => resolveLevel(rememberedLevel()));
  const timeline = useMemo(() => buildTimeline(meditation, timingVoice(choice, voices)), [meditation, choice, voices]);
  const clips = useMemo(() => clipsFor(meditation, choice), [meditation, choice]);
  const { voice } = useLocalVoice();
  const reduced = useReducedMotion();
  const { has } = useFields();
  const [phase, setPhase] = useState<Phase>("ready");
  const [running, setRunning] = useState(false);
  const [pos, setPos] = useState<Position>(START);
  // Text only for now, partway through (the choice itself stays as it was).
  const [muted, setMuted] = useState(false);
  const [finished, setFinished] = useState(false);
  const [readyCount, setReadyCount] = useState(0);
  const [loadNote, setLoadNote] = useState<string | null>(null);

  // The engine's own state, read by its timers.
  const posRef = useRef<Position>(START);
  const spent = useRef(0);
  const last = useRef(0);
  const startedAt = useRef(0);
  const stage = useRef<SoundStage | null>(null);
  const loader = useRef(new ClipLoader());
  const sounds = useRef(new Map<number, AudioBuffer>());
  const loadToken = useRef(0);
  /** The segment whose voice has been started (-1: none yet). */
  const voicedFor = useRef(-1);
  /** How that segment is being heard. */
  const heardNow = useRef<Heard>("text");
  const wordsDone = useRef(false);
  const overrun = useRef(0);
  const sentence = useRef(0);
  const stopClip = useRef<(() => void) | null>(null);
  const stopSpeech = useRef<(() => void) | null>(null);
  const gap = useRef<number | undefined>(undefined);
  const runningRef = useRef(false);
  const mutedRef = useRef(false);
  // The timers read the device's voice as it is now (the browser may list its voices a moment late).
  const voiceRef = useRef(voice);
  voiceRef.current = voice;
  const logged = useRef(false);
  const phaseRef = useRef<Phase>("ready");
  phaseRef.current = phase;

  // Fetch the chosen voice's recordings while the person settles in (decoding waits for Begin).
  useEffect(() => {
    if (phase === "ready") loader.current.prefetch(clips.map((c) => c.path));
  }, [clips, phase]);

  // ---- Logging ----
  const [saved, setSaved] = useState<MeditationSession | null>(null);
  const [saveFailed, setSaveFailed] = useState(false);
  const session = (done: boolean): MeditationSession => ({ startedAt: startedAt.current, minutes: loggedMinutes(spent.current), finished: done, meditationId: meditation.id });
  const log = useCallback(async (done: boolean) => {
    if (logged.current) return;
    logged.current = true;
    setSaveFailed(false);
    try {
      setSaved(await api.saveMeditationSession(session(done)));
      loggedSomething();
    } catch {
      logged.current = false;
      setSaveFailed(true);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [meditation.id]);

  // ---- The voice ----
  const heardFor = (step: number): Heard => (mutedRef.current ? "text" : heardAs(choice, sounds.current.has(step), !!voiceRef.current));

  const wordsFinished = (index: number) => {
    if (posRef.current.index !== index) return;
    wordsDone.current = true;
    stage.current?.duck(false);
  };

  /** Stops whatever voice is going: the recording with a short fade, the device's voice at once. */
  const silence = () => {
    stopClip.current?.();
    stopClip.current = null;
    stopSpeech.current?.();
    stopSpeech.current = null;
    window.clearTimeout(gap.current);
    hush();
    stage.current?.duck(false);
  };

  const readSentence = (index: number, step: number) => {
    const device = voiceRef.current;
    if (!device) { wordsFinished(index); return; }
    const parts = splitSentences(meditation.steps[step].say);
    if (sentence.current >= parts.length) { wordsFinished(index); return; }
    stopSpeech.current = speak(parts[sentence.current], device, () => {
      stopSpeech.current = null;
      if (posRef.current.index !== index) return;
      sentence.current++;
      if (sentence.current >= parts.length) { wordsFinished(index); return; }
      gap.current = window.setTimeout(() => { if (runningRef.current && posRef.current.index === index) readSentence(index, step); }, SENTENCE_GAP_MS);
    });
  };

  /** Starts the voice for the words at [p]: the recording from where the words are, else the device's voice, else nothing. */
  const startVoice = (p: Position) => {
    const seg = timeline[p.index];
    voicedFor.current = p.index;
    let heard = heardFor(seg.step);
    if (heard === "clip") {
      const sound = sounds.current.get(seg.step)!;
      if (p.elapsed >= sound.duration - 0.05) { heardNow.current = "clip"; wordsFinished(p.index); return; }
      try {
        const index = p.index;
        stopClip.current = stage.current!.play(sound, p.elapsed, () => { stopClip.current = null; wordsFinished(index); });
        stage.current!.duck(true);
        heardNow.current = "clip";
        return;
      } catch {
        // This one won't play: the device's voice reads it, or it's shown.
        sounds.current.delete(seg.step);
        heard = heardFor(seg.step);
      }
    }
    heardNow.current = heard;
    if (heard === "speech") {
      stage.current?.duck(true);
      readSentence(p.index, seg.step);
    }
  };

  // ---- The clock ----
  const halt = () => {
    runningRef.current = false;
    setRunning(false);
    silence();
  };

  const finish = () => {
    halt();
    setFinished(true);
    setPhase("ended");
    stage.current?.endBackground(FADE_OUT_S);
    stage.current?.chime("end");
    void log(true);
  };

  const tick = () => {
    const now = performance.now();
    // (A long gap, a laptop asleep say, counts for at most a minute and a half.)
    const dt = Math.min(90, (now - last.current) / 1000);
    last.current = now;
    spent.current += dt;
    let p = posRef.current;
    const before = p.index;
    const seg = timeline[p.index];
    if (seg?.kind === "say" && voicedFor.current !== p.index) startVoice(p);
    const heard = seg?.kind === "say" ? heardNow.current : "text";
    if (seg?.kind === "say" && heard !== "text") {
      if (wordsDone.current) p = afterWords(timeline, p);
      else {
        overrun.current += Math.max(0, Math.min(dt, p.elapsed + dt - seg.seconds));
        p = advance(timeline, p, dt, true);
        // The voice never said it was done: go on rather than wait for ever.
        if (voiceOverdue(heard, seg.seconds, overrun.current)) { silence(); p = afterWords(timeline, p); }
      }
    } else {
      p = advance(timeline, p, dt, false);
    }
    if (p.index !== before) {
      if (stopClip.current || stopSpeech.current) silence();
      sentence.current = 0; wordsDone.current = false; overrun.current = 0; voicedFor.current = -1;
    }
    posRef.current = p;
    if (isDone(timeline, p)) { setPos(p); finish(); return; }
    if (timeline[p.index].kind === "say" && voicedFor.current !== p.index) startVoice(p);
    setPos(p);
  };

  useEffect(() => {
    if (!running) return;
    last.current = performance.now();
    const timer = window.setInterval(tick, TICK_MS);
    return () => window.clearInterval(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [running]);

  const start = () => {
    stage.current?.startBackground(background, level);
    stage.current?.chime("start");
    startedAt.current = Date.now();
    spent.current = 0;
    posRef.current = START;
    setPos(START);
    setPhase("playing");
    // A moment for the chime before the first words.
    window.setTimeout(() => { if (phaseRef.current === "playing") resume(); }, 1200);
  };

  const begin = async () => {
    // Made inside the tap, which is what lets the page make sound (iOS too).
    stage.current = SoundStage.open();
    const token = ++loadToken.current;
    const s = stage.current;
    if (s && clips.length > 0) {
      setPhase("loading");
      setReadyCount(0);
      sounds.current = new Map();
      const into = sounds.current;
      let limit: number | undefined;
      await Promise.race([
        prepareClips(s, loader.current, clips, into, (n) => { if (token === loadToken.current) setReadyCount(n); }),
        new Promise<void>((go) => { limit = window.setTimeout(go, READY_LIMIT_MS); }),
      ]);
      window.clearTimeout(limit);
      if (token !== loadToken.current) return; // Gone back meanwhile.
      const missing = clips.filter((c) => !c.steps.some((step) => into.has(step))).length;
      setLoadNote(missing === clips.length
        ? voiceRef.current ? "The recordings couldn't load just now, so this device's own voice reads instead." : "The recordings couldn't load just now, so the words show here to read along."
        : null);
    } else if (choice !== TEXT_ONLY && clips.length === 0 && !voiceRef.current) {
      setLoadNote("This one has no recording yet, so the words show here to read along.");
    }
    start();
  };

  /** Back from "Getting ready…": nothing has begun. */
  const cancelLoading = () => {
    loadToken.current++;
    stage.current?.close();
    stage.current = null;
    setPhase("ready");
  };

  const pause = () => {
    runningRef.current = false;
    setRunning(false);
    // The device's voice reads the sentence it stopped in again from its start; a recording just waits.
    if (heardNow.current === "speech") {
      stopSpeech.current?.();
      stopSpeech.current = null;
      window.clearTimeout(gap.current);
      hush();
      voicedFor.current = -1;
    }
    stage.current?.pause();
  };
  const resume = () => {
    if (runningRef.current) return;
    if (speechSupported()) hush();
    stage.current?.resume();
    runningRef.current = true;
    setRunning(true);
  };
  const stop = () => {
    pause();
    stopClip.current?.();
    stopClip.current = null;
    stage.current?.resume();
    stage.current?.endBackground(1.5);
    if (worthLogging(spent.current, false)) {
      setPhase("ended");
      void log(false);
    } else onLeave();
  };

  /** Text only for now, or the voice again (from where the words are). */
  const toggleMuted = (text: boolean) => {
    setMuted(text);
    mutedRef.current = text;
    silence();
    // Worked out again on the next tick: the recording carries on from where the words are.
    voicedFor.current = -1;
    wordsDone.current = false;
    overrun.current = 0;
  };

  const chooseListen = (id: string) => { setChoice(id); rememberListen(id); };
  const chooseBackground = (id: Background) => { setBackground(id); rememberBackground(id); };
  const chooseLevel = (id: BackgroundLevel) => { setLevel(id); rememberLevel(id); };

  // Leaving partway (the browser's back, a link): keep a session of a minute or more, and let the sound fade.
  useEffect(() => () => {
    loadToken.current++;
    silence();
    if (phaseRef.current === "playing" && !logged.current && worthLogging(spent.current, false)) {
      logged.current = true;
      void api.saveMeditationSession(session(false)).then(loggedSomething, () => undefined);
    }
    const s = stage.current;
    s?.endBackground(1.5);
    s?.close(4500);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Space pauses and carries on.
  useEffect(() => {
    if (phase !== "playing") return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== " " || (e.target as HTMLElement)?.closest("button, input, select, textarea")) return;
      e.preventDefault();
      if (runningRef.current) pause(); else resume();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [phase]);

  useWakeLock(phase === "playing" && running);

  const seg = timeline[Math.min(pos.index, timeline.length - 1)];
  const say = seg ? meditation.steps[seg.step].say : "";
  const total = totalSeconds(timeline);
  const left = phase === "ready" ? total : timeLeft(timeline, pos);

  if (phase === "ready") {
    return (
      <>
        <div className="med-top"><BackButton onClick={onLeave} /></div>
        <div className="med-center med-ready">
          <p className="med-kicker">{Math.max(1, Math.round(total / 60))} min</p>
          <h1 className="med-title">{meditation.title}</h1>
          <p className="med-about">{meditation.about}</p>
          <div className="med-options">
            <Chooser label="Voice" value={choice} onChange={chooseListen} options={listenChoices(voices)} />
            <Chooser label="Background sound" value={background} onChange={chooseBackground} options={BACKGROUNDS} />
            {background !== "off" && <Chooser label="Level" value={level} onChange={chooseLevel} options={BACKGROUND_LEVELS} small />}
          </div>
          <button type="button" className="med-begin" onClick={() => void begin()}><Play size={22} aria-hidden="true" /> Begin</button>
          <p className="med-voice-note">
            {choice === TEXT_ONLY ? "Text only: the words show here to read along."
              : "Recorded ahead of time and played from your own server. Find a comfortable spot, and turn the sound down low."}
          </p>
        </div>
      </>
    );
  }

  if (phase === "loading") {
    const share = clips.length ? readyCount / clips.length : 0;
    return (
      <>
        <div className="med-top"><BackButton onClick={cancelLoading} /></div>
        <div className="med-center med-ready" aria-live="polite">
          <h1 className="med-title is-small">Getting ready…</h1>
          <div className="med-progress" role="progressbar" aria-label="Getting the voice ready" aria-valuemin={0} aria-valuemax={clips.length} aria-valuenow={readyCount}>
            <span style={{ transform: `scaleX(${share})` }} />
          </div>
          <p className="med-voice-note">The first time, the voice comes from your server. After that it's kept on this device.</p>
        </div>
      </>
    );
  }

  if (phase === "ended") {
    return (
      <Ended finished={finished} saved={saved} saveFailed={saveFailed} ask={has(F.MEDITATION_FELT_AFTER)} onRetry={() => void log(finished)} onDone={onLeave} />
    );
  }

  const pacer = seg?.kind === "breath" && seg.breath ? pacerAt(seg.breath, pos.elapsed) : null;
  const canHear = choice !== TEXT_ONLY && (sounds.current.size > 0 || !!voice);
  return (
    <>
      <div className="med-top">
        <BackButton onClick={stop} label="Stop and go back" />
        <span className="med-top-title">{meditation.title}</span>
        {canHear ? <VoiceSwitch textOnly={muted} onChange={toggleMuted} /> : <span className="med-top-spacer" />}
      </div>
      <div className="med-center">
        <p key={seg?.step} className={`med-say ${pacer ? "is-small" : ""}`} aria-live="polite">{say}</p>
        {pacer && (
          <div className={`med-pacer ${reduced ? "is-still" : ""}`} aria-live="polite">
            {!reduced && <span className="med-circle" style={{ transform: `scale(${pacer.scale})` }} aria-hidden="true" />}
            <span className="med-pacer-words">
              <strong>{PACER_WORDS[pacer.phase]}</strong>
              <small>{reduced ? `${pacer.secondsLeft} · breath ${pacer.round} of ${pacer.rounds}` : `breath ${pacer.round} of ${pacer.rounds}`}</small>
            </span>
          </div>
        )}
        {loadNote && <p className="med-voice-note">{loadNote}</p>}
      </div>
      <div className="med-bottom">
        <span className="med-left" aria-label={`${clockText(left)} left`}>{clockText(left)} left</span>
        <div className="med-controls">
          {running
            ? <button type="button" className="med-ctl" onClick={pause}><Pause size={20} aria-hidden="true" /> Pause</button>
            : <button type="button" className="med-ctl" onClick={resume}><Play size={20} aria-hidden="true" /> Carry on</button>}
          <button type="button" className="med-ctl is-quiet" onClick={stop}><Square size={18} aria-hidden="true" /> Stop</button>
        </div>
      </div>
    </>
  );
}

/** One choice before it begins, as a row of soft pills (remembered in this browser). */
function Chooser<T extends string>({ label, value, onChange, options, small = false }: {
  label: string; value: T; onChange: (value: T) => void; options: readonly { id: T; label: string }[]; small?: boolean;
}) {
  return (
    <div className={`med-choose ${small ? "is-small" : ""}`}>
      <span className="med-choose-label" id={`med-choose-${label}`}>{label}</span>
      <div className="med-pills" role="radiogroup" aria-labelledby={`med-choose-${label}`}>
        {options.map((o) => (
          <button key={o.id} type="button" role="radio" aria-checked={o.id === value} className={o.id === value ? "is-on" : ""} onClick={() => onChange(o.id)}>{o.label}</button>
        ))}
      </div>
    </div>
  );
}

/** The voice, or text only for now. */
function VoiceSwitch({ textOnly, onChange }: { textOnly: boolean; onChange: (textOnly: boolean) => void }) {
  return (
    <div className="med-switch" role="radiogroup" aria-label="Voice">
      <button type="button" role="radio" aria-checked={!textOnly} className={!textOnly ? "is-on" : ""} onClick={() => onChange(false)}>Voice</button>
      <button type="button" role="radio" aria-checked={textOnly} className={textOnly ? "is-on" : ""} onClick={() => onChange(true)}>Text only</button>
    </div>
  );
}

/** The end: logged, then (while the field shows) how it feels now, which can be skipped. */
function Ended({ finished, saved, saveFailed, ask, onRetry, onDone }: {
  finished: boolean; saved: MeditationSession | null; saveFailed: boolean; ask: boolean; onRetry: () => void; onDone: () => void;
}) {
  const [felt, setFelt] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const answer = async (n: number) => {
    if (!saved?.id) return;
    setBusy(true);
    try {
      await api.updateMeditationSession(saved.id, { ...saved, feltAfter: n });
      setFelt(n);
      loggedSomething();
    } catch (e) { errorToast(e); }
    setBusy(false);
  };
  const asking = ask && saved?.id && felt == null;
  return (
    <>
      <div className="med-top"><BackButton onClick={onDone} label="Done" /></div>
      <div className="med-center med-ended">
        <h1 className="med-title">{finished ? "That's the end. Rest well." : "Stopped. Every quiet minute counts."}</h1>
        {saveFailed && (
          <p className="med-voice-note">Couldn't save this one just now. <button type="button" className="med-link" onClick={onRetry}>Try again</button></p>
        )}
        {asking && (
          <section className="med-felt" aria-labelledby="med-felt-q">
            <h2 id="med-felt-q">How do you feel?</h2>
            <div className="med-felt-options">
              {FELT_WORDS.map((w, i) => (
                <button key={w} type="button" disabled={busy} onClick={() => void answer(i + 1)} aria-label={`${i + 1} of 5: ${w}`}>
                  <span className="med-felt-n" aria-hidden="true">{i + 1}</span>
                  <span>{w}</span>
                </button>
              ))}
            </div>
            <div className="med-felt-foot">
              <button type="button" className="med-link" onClick={onDone}>Skip</button>
              <button type="button" className="med-link" onClick={() => { void setField(F.MEDITATION_FELT_AFTER, false).catch(errorToast); onDone(); }}>Don't ask again</button>
            </div>
          </section>
        )}
        {felt != null && <p className="med-about">Thank you. Noted as “{FELT_WORDS[felt - 1].toLowerCase()}”.</p>}
        {!asking && <button type="button" className="med-begin" onClick={onDone}>Done</button>}
      </div>
    </>
  );
}
