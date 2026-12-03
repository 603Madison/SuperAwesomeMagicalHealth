import type { AlertKind, IllnessCheckIn, IllnessSymptom, IllnessView } from "./types";

/*
 * Feeling ill (pages/Illness.tsx), the parts that don't need React (npm test covers them). Type
 * imports only, so node can run it as it is. The server works out the picture; this only says it.
 */

/** Where feeling ill lives, and its check-in. */
export const ILLNESS_PATH = "/symptoms/illness";
export const illnessCheckInPath = () => `${ILLNESS_PATH}?checkin=1`;
/** Starting from a health alert: when its signs began. */
export const illnessStartPath = (from?: number) => `${ILLNESS_PATH}?start=${from != null ? Math.round(from) : 1}`;

/** The alerts that can be the start of an illness: the body fighting something off, or a fever. */
export const ILLNESS_ALERTS: AlertKind[] = ["GETTING_SICK", "RESTING_HEART_RISE", "POSSIBLE_FEVER", "INFECTION_SIGNS"];

/** Whether an alert offers "Start tracking". */
export const startsIllness = (kind: AlertKind) => ILLNESS_ALERTS.includes(kind);

/**
 * Care's card for an open illness: "Feeling ill · day 3" over "most like a cold · easing", and
 * whether today's check-in is still to do.
 */
export function careIllness(v: IllnessView): { title: string; sub: string; checkIn: boolean } {
  const parts = v.line.split(" · ");
  const title = parts.slice(0, 2).join(" · ");
  const sub = parts.slice(2).join(" · ");
  return { title, sub: sub || v.course.stage, checkIn: !v.checkedInToday && v.episode.end == null };
}

/** How unwell a check-in says, as the server adds it up (IllnessRules.load): the levels, and how the person feels. */
export function load(c: Pick<IllnessCheckIn, "symptoms" | "feeling">): number {
  const levels = Object.values(c.symptoms).reduce<number>((sum, v) => sum + (v != null && v > 0 ? v : 0), 0);
  return levels + (c.feeling != null ? Math.min(4, Math.max(0, 5 - c.feeling)) : 0);
}

/** A check-in's symptoms, worst first: "Cough (quite bad), sore throat (a little)". */
export function symptomWords(c: Pick<IllnessCheckIn, "symptoms" | "other">, labels: Record<string, string>, levels: string[]): string {
  const known = Object.entries(c.symptoms)
    .filter((e): e is [string, number] => e[1] != null && e[1] > 0)
    .sort((a, b) => b[1] - a[1])
    .map(([k, v]) => `${(labels[k] ?? k).toLowerCase()} (${(levels[v - 1] ?? "").toLowerCase()})`);
  const all = [...known, ...(c.other ?? [])];
  if (all.length === 0) return "No symptoms";
  const text = all.join(", ");
  return text.charAt(0).toUpperCase() + text.slice(1);
}

/** The next level when a symptom's chip is tapped: none, a little, quite bad, very bad, then none again. */
export const nextLevel = (n: number | undefined) => ((n ?? 0) + 1) % 4;

/** Yesterday's symptoms, to start today's check-in from (people change what's different). */
export function startFrom(last: IllnessCheckIn | undefined, at: number): IllnessCheckIn {
  return { at, symptoms: { ...(last?.symptoms ?? {}) }, other: [...(last?.other ?? [])], helps: [] };
}

/** °C to the person's units, for a temperature typed in or shown. */
export function tempText(c: number, imperial: boolean): string {
  const v = imperial ? c * 1.8 + 32 : c;
  return `${(Math.round(v * 10) / 10).toFixed(1).replace(/\.0$/, "")} ${imperial ? "°F" : "°C"}`;
}

/** A temperature typed in the person's units, back to °C (null for nothing, or nothing like a temperature). */
export function tempToC(text: string, imperial: boolean): number | null {
  const v = Number(text.replace(",", "."));
  if (!text.trim() || !Number.isFinite(v)) return null;
  const c = imperial ? (v - 32) / 1.8 : v;
  return c >= 30 && c <= 45 ? Math.round(c * 100) / 100 : null;
}

/** The symptoms in a check-in that could need care now: said again, gently, next to Save. */
export const URGENT_SYMPTOMS: IllnessSymptom[] = ["SHORT_OF_BREATH"];
