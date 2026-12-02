import { DUCK_DB, FADE_IN_S, FADE_OUT_S, LEVEL_DB, dbToGain, staleClips, type Background, type BackgroundLevel, type ClipToLoad } from "./meditation";
import { TERM_HEADER, hearTerm, termHeaders } from "./ha";
import { chime } from "./speech";
import type { Meditation } from "./types";

/*
 * The sound of a guided meditation (pages/MeditationPlayer.tsx), all through one Web Audio
 * context made on the Begin tap (which is what lets iOS Safari play it): each step's recording,
 * fetched from this server and kept for good in Cache Storage, decoded before it starts so it plays
 * without a gap; the soft background sound, made right here from noise and tones (nothing is
 * fetched for it), fading in and out and dipping a little under the voice; and the chimes. Pausing
 * suspends the whole context, so a recording carries on from the word it stopped at.
 */

/** The recordings kept on this device (public/sw.js uses the same name). They never change: kept until no meditation uses them. */
export const CLIP_CACHE = "samh-meditation-audio-v1";

/** One recording gets this long to arrive before its step falls back. */
const CLIP_TIMEOUT_MS = 20_000;
/** How many recordings are fetched at once. */
const CONCURRENCY = 4;

async function clipCache(): Promise<Cache | null> {
  try {
    return typeof caches !== "undefined" ? await caches.open(CLIP_CACHE) : null;
  } catch {
    return null; // A private window, or not a secure page: fetched each time instead.
  }
}

/**
 * A recording's bytes: the copy kept on this device, else from the server (with the session
 * cookie, like every API call), then kept. The service worker keeps what it fetches itself; this
 * keeps it when no worker is in charge of the page yet.
 */
export async function clipBytes(path: string): Promise<ArrayBuffer> {
  const cache = await clipCache();
  const kept = await cache?.match(path).catch(() => undefined);
  if (kept) return kept.arrayBuffer();
  const abort = new AbortController();
  const timer = window.setTimeout(() => abort.abort(), CLIP_TIMEOUT_MS);
  try {
    const response = await fetch(path, { credentials: "same-origin", signal: abort.signal, headers: termHeaders() });
    hearTerm(response.headers.get(TERM_HEADER));
    if (!response.ok) throw new Error(`The server answered ${response.status}`);
    if (cache && !navigator.serviceWorker?.controller) await cache.put(path, response.clone()).catch(() => undefined);
    return await response.arrayBuffer();
  } finally {
    window.clearTimeout(timer);
  }
}

/** Fetches recordings a few at a time, each once: a step can ask for one that's already on its way. */
export class ClipLoader {
  private loads = new Map<string, Promise<ArrayBuffer>>();
  private active = 0;
  private waiting: (() => void)[] = [];

  get(path: string): Promise<ArrayBuffer> {
    let load = this.loads.get(path);
    if (!load) {
      load = this.limited(() => clipBytes(path));
      this.loads.set(path, load);
      // A failed one can be asked for again later.
      load.catch(() => { if (this.loads.get(path) === load) this.loads.delete(path); });
    }
    return load;
  }

  /** Starts fetching [paths] (nothing is decoded yet: that needs the sound context, made on the tap). */
  prefetch(paths: readonly string[]) {
    for (const p of paths) this.get(p).catch(() => undefined);
  }

  private async limited<T>(run: () => Promise<T>): Promise<T> {
    while (this.active >= CONCURRENCY) await new Promise<void>((go) => this.waiting.push(go));
    this.active++;
    try {
      return await run();
    } finally {
      this.active--;
      this.waiting.shift()?.();
    }
  }
}

/**
 * Fetches and decodes [clips] into [into] (step to sound), each as it's ready, telling [progress]
 * how many are done. One that fails is left out: its step falls back. Resolves when all have been
 * tried; [into] keeps filling if the caller goes on sooner.
 */
export async function prepareClips(stage: SoundStage, loader: ClipLoader, clips: readonly ClipToLoad[], into: Map<number, AudioBuffer>, progress: (done: number) => void): Promise<void> {
  let done = 0;
  await Promise.all(clips.map(async (c) => {
    try {
      // decodeAudioData takes the bytes over, so it gets its own copy.
      const sound = await stage.decode((await loader.get(c.path)).slice(0));
      for (const s of c.steps) into.set(s, sound);
    } catch {
      // Left out: that step is read by the device's voice, or shown.
    } finally {
      progress(++done);
    }
  }));
}

/** Lets go of kept recordings no meditation uses any more (after a script changed). */
export async function pruneClipCache(meditations: readonly Meditation[]) {
  try {
    const cache = await clipCache();
    if (!cache || meditations.length === 0) return;
    const keys = await cache.keys();
    const stale = new Set(staleClips(keys.map((k) => k.url), meditations));
    await Promise.all(keys.filter((k) => stale.has(k.url)).map((k) => cache.delete(k)));
  } catch {
    // Kept a little longer: they're small.
  }
}

// ---- The sound context ----

type Ctx = typeof AudioContext;

/**
 * A sound context, made on a tap. At 24 kHz where the browser allows (the recordings' own rate),
 * so the decoded recordings take half the memory.
 */
function newContext(): AudioContext | null {
  const C: Ctx | undefined = window.AudioContext ?? (window as unknown as { webkitAudioContext?: Ctx }).webkitAudioContext;
  if (!C) return null;
  try {
    return new C({ sampleRate: 24_000, latencyHint: "playback" });
  } catch {
    try { return new C(); } catch { return null; }
  }
}

/** Something playing that can be let go of at a time. */
interface Voice {
  stop(at: number): void;
}

/**
 * Everything heard in one meditation: master ← voice, background (level ← dip under the voice), and
 * the chimes.
 */
export class SoundStage {
  readonly ctx: AudioContext;
  private readonly master: GainNode;
  private readonly voices: GainNode;
  private readonly bgLevel: GainNode;
  private readonly bgDuck: GainNode;
  private bg: Voice | null = null;
  private suspendTimer: number | undefined;

  /** Made on a tap (Begin): it unlocks sound for the page, iOS included. Null where there's no Web Audio. */
  static open(): SoundStage | null {
    const ctx = newContext();
    if (!ctx) return null;
    try {
      // Play through the ringer switch, like any audio app, where Safari lets a page say so.
      const session = (navigator as unknown as { audioSession?: { type: string } }).audioSession;
      if (session) session.type = "playback";
    } catch { /* not this browser */ }
    void ctx.resume().catch(() => undefined);
    try {
      // A moment of silence, played inside the tap, is what unlocks iOS.
      const blank = ctx.createBufferSource();
      blank.buffer = ctx.createBuffer(1, 1, ctx.sampleRate);
      blank.connect(ctx.destination);
      blank.start(0);
    } catch { /* fine */ }
    return new SoundStage(ctx);
  }

  private constructor(ctx: AudioContext) {
    this.ctx = ctx;
    this.master = ctx.createGain();
    this.master.connect(ctx.destination);
    this.voices = ctx.createGain();
    this.voices.connect(this.master);
    this.bgDuck = ctx.createGain();
    this.bgDuck.connect(this.master);
    this.bgLevel = ctx.createGain();
    this.bgLevel.gain.value = 0;
    this.bgLevel.connect(this.bgDuck);
  }

  decode(bytes: ArrayBuffer): Promise<AudioBuffer> {
    return new Promise((resolve, reject) => {
      // Older Safari only calls back; newer browsers also return a promise.
      const p = this.ctx.decodeAudioData(bytes, resolve, reject) as Promise<AudioBuffer> | undefined;
      p?.then(resolve, reject);
    });
  }

  /**
   * Plays [sound] from [offset] seconds, calling [onEnd] when it's finished (not when stopped).
   * Gives back what stops it, with a short fade. Throws if it can't be played.
   */
  play(sound: AudioBuffer, offset: number, onEnd: () => void): () => void {
    const src = this.ctx.createBufferSource();
    const gain = this.ctx.createGain();
    src.buffer = sound;
    src.connect(gain).connect(this.voices);
    let stopped = false;
    src.onended = () => { if (!stopped) { stopped = true; onEnd(); } };
    src.start(this.ctx.currentTime + 0.02, Math.max(0, Math.min(offset, sound.duration)));
    return () => {
      if (stopped) return;
      stopped = true;
      const now = this.ctx.currentTime;
      gain.gain.setTargetAtTime(0, now, 0.06);
      try { src.stop(now + 0.3); } catch { /* already done */ }
    };
  }

  /** Dips the background a little while the voice speaks ([on]), and lifts it again after, gently. */
  duck(on: boolean) {
    const now = this.ctx.currentTime;
    this.bgDuck.gain.cancelScheduledValues(now);
    this.bgDuck.gain.setTargetAtTime(on ? dbToGain(DUCK_DB) : 1, now, on ? 0.25 : 0.8);
  }

  /** Starts [kind] at [level], fading in over a few seconds (nothing for Off). */
  startBackground(kind: Background, level: BackgroundLevel) {
    if (kind === "off" || this.bg) return;
    try {
      this.bg = kind === "rain" ? rain(this.ctx, this.bgLevel) : hum(this.ctx, this.bgLevel);
      const g = this.bgLevel.gain;
      const now = this.ctx.currentTime;
      g.cancelScheduledValues(now);
      g.setValueAtTime(0, now);
      g.linearRampToValueAtTime(dbToGain(LEVEL_DB[level]) * NORMAL[kind], now + FADE_IN_S);
    } catch {
      this.bg = null; // Quiet instead.
    }
  }

  /** Fades the background out over [seconds], then lets it go. */
  endBackground(seconds = FADE_OUT_S) {
    const bg = this.bg;
    if (!bg) return;
    this.bg = null;
    const g = this.bgLevel.gain;
    const now = this.ctx.currentTime;
    g.cancelScheduledValues(now);
    g.setValueAtTime(g.value, now);
    g.linearRampToValueAtTime(0, now + seconds);
    bg.stop(now + seconds + 0.1);
  }

  /** Pauses everything: a quick fade, then the context is suspended (a recording waits at the word it was on). */
  pause() {
    window.clearTimeout(this.suspendTimer);
    const now = this.ctx.currentTime;
    this.master.gain.cancelScheduledValues(now);
    this.master.gain.setValueAtTime(this.master.gain.value, now);
    this.master.gain.linearRampToValueAtTime(0, now + 0.3);
    this.suspendTimer = window.setTimeout(() => void this.ctx.suspend().catch(() => undefined), 330);
  }

  /** Carries on from where it paused, fading back in. */
  resume() {
    window.clearTimeout(this.suspendTimer);
    void this.ctx.resume().catch(() => undefined);
    const now = this.ctx.currentTime;
    this.master.gain.cancelScheduledValues(now);
    this.master.gain.setValueAtTime(this.master.gain.value, now);
    this.master.gain.linearRampToValueAtTime(1, now + 0.5);
  }

  chime(which: "start" | "end") {
    chime(this.ctx, which, this.master);
  }

  /** Lets the context go, after [afterMs] (time for a fade or the last chime). */
  close(afterMs = 0) {
    window.clearTimeout(this.suspendTimer);
    const ctx = this.ctx;
    window.setTimeout(() => void ctx.close().catch(() => undefined), afterMs);
  }
}

// ---- The background sounds ----

/**
 * Each sound brought to the voice's loudness, so LEVEL_DB is how far below the voice it sits.
 * Measured (rendered offline, then EBU R128): the recordings are about −22 LUFS; rain as made here
 * −15 LUFS, the hum −10.5 LUFS.
 */
const NORMAL: Record<Exclude<Background, "off">, number> = { rain: dbToGain(-22 + 15), hum: dbToGain(-22 + 10.5) };

/** Plays noise of [color] on a loop: a dozen seconds, its ends blended so the loop can't be heard; each ear its own. */
function loopNoise(ctx: BaseAudioContext, color: "pink" | "brown", seconds = 12): AudioBufferSourceNode {
  const rate = ctx.sampleRate;
  const length = Math.floor(seconds * rate);
  const blend = Math.floor(rate);
  const buffer = ctx.createBuffer(2, length, rate);
  for (let ch = 0; ch < 2; ch++) {
    const raw = new Float32Array(length + blend);
    let b0 = 0, b1 = 0, b2 = 0, b3 = 0, b4 = 0, b5 = 0, b6 = 0, brown = 0;
    for (let i = 0; i < raw.length; i++) {
      const w = Math.random() * 2 - 1;
      if (color === "pink") {
        // Paul Kellet's pink filter: equal energy per octave, like steady rain.
        b0 = 0.99886 * b0 + w * 0.0555179; b1 = 0.99332 * b1 + w * 0.0750759; b2 = 0.969 * b2 + w * 0.153852;
        b3 = 0.8665 * b3 + w * 0.3104856; b4 = 0.55 * b4 + w * 0.5329522; b5 = -0.7616 * b5 - w * 0.016898;
        raw[i] = b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362;
        b6 = w * 0.115926;
      } else {
        // Brown: deeper still, a low rumble.
        brown = (brown + 0.02 * w) / 1.02;
        raw[i] = brown;
      }
    }
    let sum = 0;
    for (let i = 0; i < raw.length; i++) sum += raw[i] * raw[i];
    const scale = 0.2 / Math.sqrt(sum / raw.length || 1);
    const data = buffer.getChannelData(ch);
    for (let i = 0; i < length; i++) data[i] = raw[i] * scale;
    // The first second becomes the blend of the extra second and itself: the loop's end runs straight on into it.
    for (let i = 0; i < blend; i++) {
      const t = i / blend;
      data[i] = (raw[i] * Math.sqrt(t) + raw[length + i] * Math.sqrt(1 - t)) * scale;
    }
  }
  const src = ctx.createBufferSource();
  src.buffer = buffer;
  src.loop = true;
  return src;
}

/** A slow wave added to [param]: [hz] times a second, [depth] either side. */
function sway(ctx: BaseAudioContext, param: AudioParam, hz: number, depth: number, phase = 0): OscillatorNode {
  const lfo = ctx.createOscillator();
  lfo.frequency.value = hz;
  const amount = ctx.createGain();
  amount.gain.value = depth;
  lfo.connect(amount).connect(param);
  lfo.start(ctx.currentTime + phase);
  return lfo;
}

function stopAll(nodes: (AudioScheduledSourceNode | null)[]): Voice {
  return { stop: (at) => nodes.forEach((n) => { try { n?.stop(at); } catch { /* done */ } }) };
}

/**
 * Soft rain: pink noise with the hiss and the boom taken off (a band from about 350 Hz to 2.6 kHz),
 * over a little low brown noise for body, swelling and easing very slowly, as rain does.
 */
export function rain(ctx: BaseAudioContext, out: AudioNode): Voice {
  const pink = loopNoise(ctx, "pink");
  const high = ctx.createBiquadFilter();
  high.type = "highpass"; high.frequency.value = 350; high.Q.value = 0.5;
  const low = ctx.createBiquadFilter();
  low.type = "lowpass"; low.frequency.value = 2600; low.Q.value = 0.4;
  const drops = ctx.createGain();
  drops.gain.value = 0.85;
  pink.connect(high).connect(low).connect(drops).connect(out);

  const brown = loopNoise(ctx, "brown", 9);
  const body = ctx.createBiquadFilter();
  body.type = "lowpass"; body.frequency.value = 450;
  const bodyGain = ctx.createGain();
  bodyGain.gain.value = 0.35;
  brown.connect(body).connect(bodyGain).connect(out);

  const now = ctx.currentTime;
  pink.start(now);
  brown.start(now, 3.3);
  const swells = [sway(ctx, drops.gain, 0.055, 0.12), sway(ctx, drops.gain, 0.17, 0.05, 1.7), sway(ctx, low.frequency, 0.04, 350, 0.9)];
  return stopAll([pink, brown, ...swells]);
}

/**
 * A low hum: a soft drone on A (110 Hz, with its fifth and octave, and a quiet twin an eighth of a
 * hertz apart for a slow shimmer), warmed by a gentle low-pass, breathing in and out once every ten
 * seconds: a little louder and brighter, then softer.
 */
export function hum(ctx: BaseAudioContext, out: AudioNode): Voice {
  const tone = ctx.createBiquadFilter();
  tone.type = "lowpass"; tone.frequency.value = 650; tone.Q.value = 0.7;
  const breath = ctx.createGain();
  breath.gain.value = 0.75;
  tone.connect(breath).connect(out);
  const now = ctx.currentTime;
  const partials: [number, number][] = [[110, 0.42], [110.12, 0.1], [165, 0.1], [220, 0.13], [330.4, 0.04]];
  const oscs = partials.map(([hz, level]) => {
    const osc = ctx.createOscillator();
    osc.type = "sine";
    osc.frequency.value = hz;
    const g = ctx.createGain();
    g.gain.value = level;
    osc.connect(g).connect(tone);
    osc.start(now);
    return osc;
  });
  // A breath of air under it, barely there.
  const air = loopNoise(ctx, "brown", 7);
  const airTone = ctx.createBiquadFilter();
  airTone.type = "lowpass"; airTone.frequency.value = 300;
  const airGain = ctx.createGain();
  airGain.gain.value = 0.12;
  air.connect(airTone).connect(airGain).connect(breath);
  air.start(now);
  const breaths = [sway(ctx, breath.gain, 0.1, 0.25), sway(ctx, tone.frequency, 0.1, 220)];
  return stopAll([...oscs, air, ...breaths]);
}
