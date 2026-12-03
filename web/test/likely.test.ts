// Likely body temperature (src/lib/likely.ts): when it shows, is offered or waits for readings,
// and what it says, in °C and °F, always as an estimate (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { likelyKeep, likelyLine, likelyNeeded, likelyState, likelyUsed, spreadText } from "../src/lib/likely.ts";
import type { LikelyTemperature } from "../src/lib/types.ts";

const base: LikelyTemperature = { show: false, ready: false, deviceId: "ring", device: "Colmi R02", used: 0, days: 0, needed: 5, offsets: [], points: [] };
const ready: LikelyTemperature = {
  ...base, show: true, ready: true, used: 6, days: 4, needed: 0, spread: 0.2,
  latest: { at: 1_794_470_400_000, value: 36.7 }, skin: { at: 1_794_470_400_000, value: 35.3 },
};

test("shown once ready and turned on; offered once ready; until then, how many more", () => {
  assert.equal(likelyState(ready), "shown");
  assert.equal(likelyState({ ...ready, show: false }), "offered");
  assert.equal(likelyState(base), "pending");
  // No ring, nothing to say; ready but no recent skin reading, nothing to show.
  assert.equal(likelyState({ ...base, deviceId: undefined }), "none");
  assert.equal(likelyState({ ...ready, latest: undefined }), "none");
  assert.equal(likelyState(null), "none");
  // Viewing a share: only what the person chose to show.
  assert.equal(likelyState(ready, true), "shown");
  assert.equal(likelyState({ ...ready, show: false }, true), "none");
  assert.equal(likelyState(base, true), "none");
});

test("in the person's units, labelled as an estimate", () => {
  // The number and its unit stay together (a no-break space).
  assert.equal(likelyLine(ready, "IMPERIAL"), "Likely body temperature: 98.1\u00a0°F");
  assert.equal(likelyLine(ready, "METRIC"), "Likely body temperature: 36.7\u00a0°C");
  assert.equal(likelyUsed(ready, "IMPERIAL"), "Estimated from your ring, using 6 of your thermometer readings (±0.4 °F).");
  assert.equal(likelyUsed(ready, "METRIC"), "Estimated from your ring, using 6 of your thermometer readings (±0.2 °C).");
  assert.equal(likelyUsed({ ...ready, keptFrom: "Colmi R02" }, "METRIC"), "Estimated from your ring, using 6 of your thermometer readings (±0.2 °C), with Colmi R02's adjustment.");
  assert.equal(spreadText(0.3, "IMPERIAL"), "±0.5 °F");
});

test("before it's ready: a quiet line, and a new ring's offer to keep the old one's", () => {
  assert.equal(likelyNeeded(base), "Take 5 more thermometer readings, on different days, to see your likely body temperature.");
  assert.equal(likelyNeeded({ ...base, needed: 1 }), "Take 1 more thermometer reading, on a different day, to see your likely body temperature.");
  assert.equal(likelyKeep({ ...base, previous: "Colmi R02" }), "A new ring starts over. You can keep Colmi R02's adjustment for it instead.");
  assert.equal(likelyKeep(base), null);
});
