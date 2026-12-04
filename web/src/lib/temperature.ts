import type { Module, Units } from "./types";

/*
 * A thermometer reading typed in (+ › Temperature, POST /api/measurements as BODY_TEMPERATURE, °C):
 * what the person types in their own units, read back to °C, with a plain word where it looks like
 * the other scale. Type imports only, so node can run it as it is (npm test).
 */

/** The unit a reading is typed in: °F for imperial, °C otherwise. */
export const temperatureUnit = (units: Units) => (units === "IMPERIAL" ? "°F" : "°C");

/** What the server keeps, °C (Ingest.BODY_TEMPERATURE_C). */
export const BODY_MIN_C = 30;
export const BODY_MAX_C = 45;

/** °C shown in the person's units, one decimal: "100.4 °F", "38.0 °C". */
export function temperatureShown(celsius: number, units: Units): string {
  const v = units === "IMPERIAL" ? celsius * 1.8 + 32 : celsius;
  return `${v.toFixed(1)} ${temperatureUnit(units)}`;
}

/** What was typed, read: nothing yet, a reading in °C, or why it can't be one. */
export type TypedTemperature = { kind: "empty" } | { kind: "ok"; celsius: number } | { kind: "problem"; message: string };

/**
 * [text] typed in the person's units, as °C (two decimals, so 100.4 °F is 38 °C). A number in the
 * other scale's range is pointed out (98.6 with °C, 37 with °F), never changed by guessing.
 */
export function readTemperature(text: string, units: Units): TypedTemperature {
  const trimmed = text.trim().replace(",", ".");
  if (!trimmed) return { kind: "empty" };
  const v = Number(trimmed);
  if (!Number.isFinite(v)) return { kind: "problem", message: "Type a number, like " + (units === "IMPERIAL" ? "98.6" : "37.0") + "." };
  const imperial = units === "IMPERIAL";
  const celsius = Math.round((imperial ? (v - 32) / 1.8 : v) * 100) / 100;
  if (celsius >= BODY_MIN_C && celsius <= BODY_MAX_C) return { kind: "ok", celsius };
  if (imperial && v >= BODY_MIN_C && v <= BODY_MAX_C) {
    return { kind: "problem", message: `That looks like °C. Your units are °F: ${(v * 1.8 + 32).toFixed(1)} °F is the same.` };
  }
  if (!imperial && v >= 86 && v <= 113) {
    return { kind: "problem", message: `That looks like °F. Your units are °C: ${((v - 32) / 1.8).toFixed(1)} °C is the same.` };
  }
  return { kind: "problem", message: imperial ? "A body temperature is between 86 and 113 °F." : "A body temperature is between 30 and 45 °C." };
}

/** Whether + offers a temperature: with Vitals on, or where the day feed says it helps (DayFeed.logTemperature). */
export const offersTemperature = (on: Module[], logTemperature: boolean | undefined) => on.includes("VITALS") || logTemperature === true;
