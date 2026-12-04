// A thermometer reading typed in (src/lib/temperature.ts): read in the person's units back to °C,
// the other scale pointed out, and when + offers it (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { offersTemperature, readTemperature, temperatureShown, temperatureUnit } from "../src/lib/temperature.ts";
import { QUICK_ACTIONS } from "../src/lib/types.ts";

test("typed in °F or °C, kept in °C", () => {
  assert.deepEqual(readTemperature("100.4", "IMPERIAL"), { kind: "ok", celsius: 38 });
  assert.deepEqual(readTemperature("98,6", "IMPERIAL"), { kind: "ok", celsius: 37 });
  assert.deepEqual(readTemperature(" 37.2 ", "METRIC"), { kind: "ok", celsius: 37.2 });
  assert.deepEqual(readTemperature("", "METRIC"), { kind: "empty" });
  assert.equal(temperatureUnit("IMPERIAL"), "°F");
  assert.equal(temperatureUnit("METRIC"), "°C");
  assert.equal(temperatureShown(38, "IMPERIAL"), "100.4 °F");
  assert.equal(temperatureShown(37.25, "METRIC"), "37.3 °C");
});

test("the other scale is pointed out, never guessed", () => {
  const f = readTemperature("98.6", "METRIC");
  assert.equal(f.kind, "problem");
  assert.match(f.kind === "problem" ? f.message : "", /looks like °F.*37\.0 °C/);
  const c = readTemperature("37", "IMPERIAL");
  assert.match(c.kind === "problem" ? c.message : "", /looks like °C.*98\.6 °F/);
  assert.match((readTemperature("20", "METRIC") as { message: string }).message, /between 30 and 45 °C/);
  assert.match((readTemperature("120", "IMPERIAL") as { message: string }).message, /between 86 and 113 °F/);
  assert.equal(readTemperature("warm", "METRIC").kind, "problem");
});

test("+ offers it with Vitals, or where the day feed says so; its id is new and stable", () => {
  assert.equal(offersTemperature(["VITALS"], undefined), true);
  assert.equal(offersTemperature(["SLEEP"], true), true);
  assert.equal(offersTemperature(["SLEEP"], false), false);
  const ids = QUICK_ACTIONS.map((q) => q.id);
  assert.equal(ids.at(-1), "TEMPERATURE");
  // The ones before it stay as they were (saved arrangements use them).
  assert.deepEqual(ids.slice(-3, -1), ["MEDITATE", "ILL"]);
  assert.equal(QUICK_ACTIONS.find((q) => q.id === "TEMPERATURE")?.module, null);
});
