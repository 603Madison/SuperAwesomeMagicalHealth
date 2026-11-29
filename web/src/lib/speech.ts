import { useEffect, useState } from "react";
import { VOICE_PITCH, VOICE_RATE, chooseVoice } from "./meditation";

/*
 * The browser's side of guided meditation (pages/MeditationPlayer.tsx), beside lib/meditationAudio.ts
 * (the recordings and the background sound): the fallback for a step whose recording can't be
 * played, read with a voice on this device only (never a cloud voice: lib/meditation.ts's
 * chooseVoice turns those away), a soft chime made right here, keeping the screen awake, and the
 * choices remembered in this browser.
 */

export const speechSupported = (): boolean => typeof window !== "undefined" && "speechSynthesis" in window && "SpeechSynthesisUtterance" in window;

/** The language to read in: the person's own where it's the page's, else the page's. */
function wantedLang(): string {
  const page = document.documentElement.lang || "en";
  const own = navigator.language || page;
  return own.toLowerCase().startsWith(page.toLowerCase().split("-")[0]) ? own : page;
}

/**
 * The voice this device can read with offline, once the browser has listed its voices (they
 * often come a moment after the page): null while it's still looking ([ready] false) and when
 * there's none.
 */
export function useLocalVoice(): { voice: SpeechSynthesisVoice | null; ready: boolean } {
  const [state, setState] = useState<{ voice: SpeechSynthesisVoice | null; ready: boolean }>(() => pick(false));
  useEffect(() => {
    if (!speechSupported()) { setState({ voice: null, ready: true }); return; }
    const update = () => setState(pick(true));
    window.speechSynthesis.addEventListener?.("voiceschanged", update);
    // Some browsers never say: look again after a moment, and take what there is.
    const timer = window.setTimeout(update, 1500);
    if (window.speechSynthesis.getVoices().length > 0) update();
    return () => {
      window.speechSynthesis.removeEventListener?.("voiceschanged", update);
      window.clearTimeout(timer);
    };
  }, []);
  return state;
}

function pick(settled: boolean): { voice: SpeechSynthesisVoice | null; ready: boolean } {
  if (!speechSupported()) return { voice: null, ready: true };
  const voices = window.speechSynthesis.getVoices();
  return { voice: chooseVoice(voices, wantedLang()), ready: settled || voices.length > 0 };
}

/**
 * Reads [text] (one sentence) with [voice], calm and a little low, and calls [onDone] when it's
 * finished (or the browser gave up on it). The function it gives back stops it without calling
 * [onDone].
 */
export function speak(text: string, voice: SpeechSynthesisVoice, onDone: () => void): () => void {
  let live = true;
  const u = new SpeechSynthesisUtterance(text);
  u.voice = voice;
  u.lang = voice.lang;
  u.rate = VOICE_RATE;
  u.pitch = VOICE_PITCH;
  u.volume = 1;
  const done = () => { if (live) { live = false; onDone(); } };
  u.onend = done;
  u.onerror = done;
  window.speechSynthesis.speak(u);
  return () => { live = false; };
}

/** Stops whatever's being read. */
export function hush() {
  if (speechSupported()) window.speechSynthesis.cancel();
}

// ---- The chime (played through lib/meditationAudio.ts's SoundStage) ----

/**
 * A soft bell, made here from two sine tones that fade out slowly: higher to begin, lower at the
 * end. Quiet, and over in about four seconds.
 */
export function chime(ctx: AudioContext | null, which: "start" | "end", destination?: AudioNode) {
  if (!ctx) return;
  try {
    if (ctx.state === "suspended") void ctx.resume();
    const now = ctx.currentTime + 0.05;
    const base = which === "start" ? 528 : 396;
    const master = ctx.createGain();
    master.gain.value = 0.18;
    master.connect(destination ?? ctx.destination);
    for (const [ratio, level] of [[1, 1], [2.01, 0.28], [3, 0.08]] as const) {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = "sine";
      osc.frequency.value = base * ratio;
      gain.gain.setValueAtTime(0, now);
      gain.gain.linearRampToValueAtTime(level, now + 0.06);
      gain.gain.exponentialRampToValueAtTime(0.0001, now + 4);
      osc.connect(gain).connect(master);
      osc.start(now);
      osc.stop(now + 4.1);
    }
  } catch {
    // No sound: the words still show.
  }
}

// ---- Keeping the screen on ----

/**
 * Keeps the screen awake while [on], where the browser can (the Wake Lock API), asking again when
 * the page comes back into view (browsers let go of it while it's hidden).
 */
export function useWakeLock(on: boolean) {
  useEffect(() => {
    if (!on || !("wakeLock" in navigator)) return;
    let lock: WakeLockSentinel | null = null;
    let live = true;
    const ask = async () => {
      try {
        if (document.visibilityState !== "visible") return;
        const next = await navigator.wakeLock.request("screen");
        if (live) lock = next; else void next.release();
      } catch {
        // Not allowed just now (low battery, a setting): the screen may dim as usual.
      }
    };
    const again = () => { if (document.visibilityState === "visible") void ask(); };
    void ask();
    document.addEventListener("visibilitychange", again);
    return () => {
      live = false;
      document.removeEventListener("visibilitychange", again);
      void lock?.release().catch(() => undefined);
    };
  }, [on]);
}

// ---- The voice and the background sound, remembered in this browser ----

/**
 * The recorded voice chosen, or "text" (lib/meditation.ts resolves it against the server's voices).
 * A new key: the old "samh.meditation.voice" was about the device's voice, which is no longer a choice.
 */
const LISTEN_KEY = "samh.meditation.listen";
const BACKGROUND_KEY = "samh.meditation.background";
const LEVEL_KEY = "samh.meditation.backgroundLevel";

function recall(key: string): string | null {
  try { return localStorage.getItem(key); } catch { return null; }
}

function remember(key: string, value: string) {
  try { localStorage.setItem(key, value); } catch { /* this browser just won't remember it */ }
}

export const rememberedListen = () => recall(LISTEN_KEY);
export const rememberListen = (choice: string) => remember(LISTEN_KEY, choice);
export const rememberedBackground = () => recall(BACKGROUND_KEY);
export const rememberBackground = (choice: string) => remember(BACKGROUND_KEY, choice);
export const rememberedLevel = () => recall(LEVEL_KEY);
export const rememberLevel = (level: string) => remember(LEVEL_KEY, level);

/** Whether the person asked for less motion (the pacer's words then show without the moving circle). */
export function useReducedMotion(): boolean {
  const query = "(prefers-reduced-motion: reduce)";
  const [reduced, setReduced] = useState(() => typeof window !== "undefined" && !!window.matchMedia?.(query).matches);
  useEffect(() => {
    const list = window.matchMedia?.(query);
    if (!list) return;
    const change = () => setReduced(list.matches);
    list.addEventListener?.("change", change);
    return () => list.removeEventListener?.("change", change);
  }, []);
  return reduced;
}
