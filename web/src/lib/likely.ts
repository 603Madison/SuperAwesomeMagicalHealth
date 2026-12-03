import type { LikelyTemperature, Units } from "./types";

/*
 * Likely body temperature (GET /api/temperature/likely): the ring's skin, adjusted by the person's
 * own thermometer readings. An estimate, said as one everywhere: never a reading, never an alert's.
 * What Body's temperature tile and its details say about it, worked out here so it can be tested.
 */

export const LIKELY_NAME = "Likely body temperature";

// Temperatures come in °C; imperial units read °F (as lib/recent.ts has them; kept here so this file stands alone for npm test).
const unit = (units: Units) => (units === "IMPERIAL" ? "°F" : "°C");
const temperatureText = (c: number, units: Units) => `${(units === "IMPERIAL" ? c * 1.8 + 32 : c).toFixed(1)} ${unit(units)}`;

/** Where it stands for this person: shown (with a number), offered (ready, not turned on), pending (needs readings), or nothing to say. */
export type LikelyState = "shown" | "offered" | "pending" | "none";

/** [readOnly]: viewing someone's share, where only what they chose to show is shown. */
export function likelyState(l: LikelyTemperature | null | undefined, readOnly = false): LikelyState {
  if (!l || !l.deviceId) return "none";
  if (l.ready && l.show) return l.latest ? "shown" : "none";
  if (readOnly) return "none";
  return l.ready ? "offered" : "pending";
}

/** "98.1 °F" (or "36.7 °C"). */
export const likelyValue = (l: LikelyTemperature, units: Units): string | null => (l.latest ? temperatureText(l.latest.value, units) : null);

/** "Likely body temperature: 98.1 °F" (the number and its unit kept together on a narrow tile). */
export function likelyLine(l: LikelyTemperature, units: Units): string | null {
  const v = likelyValue(l, units);
  return v ? `${LIKELY_NAME}: ${v.replace(" ", "\u00a0")}` : null;
}

/** "±0.4 °F": about how far off it can be. */
export function spreadText(celsius: number, units: Units): string {
  return `±${(units === "IMPERIAL" ? celsius * 1.8 : celsius).toFixed(1)} ${unit(units)}`;
}

/** "Estimated from your ring, using 6 of your thermometer readings (±0.4 °F)." */
export function likelyUsed(l: LikelyTemperature, units: Units): string {
  const readings = l.used === 1 ? "1 of your thermometer readings" : `${l.used} of your thermometer readings`;
  const spread = l.spread != null ? ` (${spreadText(l.spread, units)})` : "";
  const kept = l.keptFrom ? `, with ${l.keptFrom}'s adjustment` : "";
  return `Estimated from your ring, using ${readings}${spread}${kept}.`;
}

/** "Take 3 more thermometer readings, on different days, to see your likely body temperature." */
export function likelyNeeded(l: LikelyTemperature): string {
  const n = Math.max(1, l.needed);
  return n === 1
    ? "Take 1 more thermometer reading, on a different day, to see your likely body temperature."
    : `Take ${n} more thermometer readings, on different days, to see your likely body temperature.`;
}

/** What the switch's help says before it's on. */
export const LIKELY_OFFER = "Your ring reads the skin of your finger, which runs cooler than the rest of you. Your thermometer readings show by how much, so it can show an estimate beside the ring's.";

/** A new ring, with an earlier one's adjustment ready: "Your adjustment from Colmi R02 is ready to keep for this ring." */
export function likelyKeep(l: LikelyTemperature): string | null {
  return l.previous && !l.ready ? `A new ring starts over. You can keep ${l.previous}'s adjustment for it instead.` : null;
}
