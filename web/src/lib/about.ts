import type { DataMap, RecentReadings } from "./types";

/*
 * You › About (pages/About.tsx), the parts that don't need React (npm test covers them): the app's
 * links, its credits, and the little heart that opens after tapping the version seven times (the
 * tap count, and how fast the heart beats). Type imports only, so node can run it as it is. The
 * phone app has the same in ui/you/AboutLogic.kt.
 */

export const APP_NAME = "SuperAwesomeMagicalHealth";
export const LICENCE_LINE = "Open source, GPL-3.0";
export const SOURCE_URL = "https://github.com/603Madison/SuperAwesomeMagicalHealth";
export const PRIVACY_URL = `${SOURCE_URL}/blob/HEAD/PRIVACY.md`;
export const TERMS_URL = `${SOURCE_URL}/blob/HEAD/TERMS.md`;
// New\u00a0Hampshire stays together when the line wraps.
export const BUILT_WITH = "Built with ♥ in New\u00a0Hampshire, USA";
/** New Hampshire's motto is "Live free or die". */
export const MOTTO = "Live free and be well.";

/** The page's sections in the default order. Their ids are saved (layoutKey("about")): never rename one. */
export const ABOUT_SECTIONS = ["links", "credits"] as const;
export type AboutSection = (typeof ABOUT_SECTIONS)[number];
export const ABOUT_NAMES: Record<AboutSection, string> = { links: "Privacy, terms and source", credits: "Credits" };

/** A link out: what it is, a line about it, and where it goes. */
export interface AboutLink {
  id: string;
  title: string;
  sub: string;
  url: string;
}

export const LINKS: AboutLink[] = [
  { id: "privacy", title: "Privacy", sub: "What the app does with your data", url: PRIVACY_URL },
  { id: "terms", title: "Terms of use", sub: "What it is, and what it isn't", url: TERMS_URL },
  { id: "source", title: "Source code", sub: "On GitHub, where the app is made", url: SOURCE_URL },
];

/**
 * Whose work the app is made with (NOTICE and licenses/, and the food and weather it reads). Open
 * Food Facts only where it's on for this person ([privacy], Settings › Where your data goes).
 */
export function credits(privacy?: DataMap | null): AboutLink[] {
  const offOn = privacy?.destinations.some((d) => d.path === "FOOD_DATABASE" && d.state === "ON") ?? false;
  const all: (AboutLink | false)[] = [
    { id: "lexend", title: "Lexend", sub: "The typeface · SIL Open Font License 1.1", url: "https://www.lexend.com" },
    { id: "kokoro", title: "Kokoro-82M", sub: "The meditation voices, by hexgrad · Apache-2.0", url: "https://huggingface.co/hexgrad/Kokoro-82M" },
    { id: "usda", title: "USDA FoodData Central", sub: "Foods and their nutrients · public domain", url: "https://fdc.nal.usda.gov" },
    { id: "nws", title: "National Weather Service", sub: "The weather beside your symptoms", url: "https://www.weather.gov" },
    offOn && { id: "off", title: "Open Food Facts", sub: "Foods USDA doesn't know · ODbL", url: "https://world.openfoodfacts.org" },
  ];
  return all.filter((c): c is AboutLink => c !== false);
}

// ---- Seven taps on the version ----

/** Taps on the version that open the heart, as Android's developer options count them. */
export const TAPS_TO_OPEN = 7;
/** From this tap on, a toast says how many are left. */
export const HINT_FROM = 4;
/** A pause longer than this starts the count again. */
export const TAP_GAP_MS = 3000;

export interface Taps {
  count: number;
  last: number;
}

export const NO_TAPS: Taps = { count: 0, last: 0 };

/** One tap at [now]: the count after it, a toast to show ("3 more…"), and whether the heart opens. */
export function tap(taps: Taps, now: number): { taps: Taps; hint: string | null; open: boolean } {
  const count = taps.count > 0 && now - taps.last <= TAP_GAP_MS ? taps.count + 1 : 1;
  if (count >= TAPS_TO_OPEN) return { taps: NO_TAPS, hint: null, open: true };
  const hint = count >= HINT_FROM ? `${TAPS_TO_OPEN - count} more…` : null;
  return { taps: { count, last: now }, hint, open: false };
}

// ---- The heart ----

/** A resting heart, for when there's no reading. */
export const RESTING_BPM = 70;
export const MIN_BPM = 30;
export const MAX_BPM = 220;
/** A reading this recent is "right now". */
export const FRESH_MS = 15 * 60_000;

/** How long one beat lasts at [bpm], in milliseconds; a resting heart's without a usable reading. */
export function beatInterval(bpm?: number | null): number {
  const usable = bpm != null && Number.isFinite(bpm) && bpm > 0;
  const beats = usable ? Math.min(MAX_BPM, Math.max(MIN_BPM, Math.round(bpm))) : RESTING_BPM;
  return Math.round(60_000 / beats);
}

/** The latest heart rate in [recent] (GET /api/recent), rounded; null without one. */
export function latestHeart(recent?: RecentReadings | null): { bpm: number; at: number } | null {
  const series = recent?.series.find((s) => s.metric === "HEART_RATE");
  const latest = series?.latest ?? series?.points[series.points.length - 1];
  if (!latest || !Number.isFinite(latest.value) || latest.value <= 0) return null;
  return { bpm: Math.round(latest.value), at: latest.at };
}

/** The heart's line: "Your heart's at 64 bpm right now", when it was if not lately, or a resting heart's. */
export function heartLine(latest: { bpm: number; at: number } | null, now: number): string {
  if (!latest) return `A resting heart, about ${RESTING_BPM} bpm`;
  const age = Math.max(0, now - latest.at);
  if (age <= FRESH_MS) return `Your heart's at ${latest.bpm} bpm right now`;
  const minutes = Math.round(age / 60_000);
  const ago = minutes < 60 ? `${minutes} min ago` : `${Math.round(minutes / 60)} h ago`;
  return `Your heart was at ${latest.bpm} bpm, ${ago}`;
}
