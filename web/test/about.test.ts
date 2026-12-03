// You › About (src/lib/about.ts): seven taps on the version, the heart's beat, its line, and the credits (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  ABOUT_SECTIONS, MAX_BPM, MIN_BPM, NO_TAPS, RESTING_BPM, TAPS_TO_OPEN, TAP_GAP_MS, beatInterval, credits, heartLine, latestHeart, tap, type Taps,
} from "../src/lib/about.ts";
import type { DataMap, RecentReadings } from "../src/lib/types.ts";

function tapTimes(times: number[]) {
  let taps: Taps = NO_TAPS;
  return times.map((t) => {
    const r = tap(taps, t);
    taps = r.taps;
    return r;
  });
}

test("seven quick taps open the heart, counting down from the fourth", () => {
  const out = tapTimes([1000, 1300, 1600, 1900, 2200, 2500, 2800]);
  assert.deepEqual(out.map((r) => r.hint), [null, null, null, "3 more…", "2 more…", "1 more…", null]);
  assert.deepEqual(out.map((r) => r.open), [false, false, false, false, false, false, true]);
  assert.equal(TAPS_TO_OPEN, 7);
});

test("after it opens, the count starts again", () => {
  const out = tapTimes([0, 100, 200, 300, 400, 500, 600, 700]);
  assert.equal(out[6].open, true);
  assert.deepEqual(out[6].taps, NO_TAPS);
  assert.equal(out[7].open, false);
  assert.equal(out[7].taps.count, 1);
  assert.equal(out[7].hint, null);
});

test("a long pause starts the count again", () => {
  const out = tapTimes([0, 200, 400, 600, 600 + TAP_GAP_MS + 1, 5000, 5200]);
  assert.equal(out[3].hint, "3 more…");
  assert.equal(out[4].taps.count, 1);
  assert.equal(out[4].hint, null);
  assert.ok(out.every((r) => !r.open));
  // A pause of exactly the gap still counts.
  const exact = tapTimes([0, TAP_GAP_MS]);
  assert.equal(exact[1].taps.count, 2);
});

test("a beat lasts a minute over the heart rate", () => {
  assert.equal(beatInterval(60), 1000);
  assert.equal(beatInterval(120), 500);
  assert.equal(beatInterval(70), 857);
  assert.equal(beatInterval(64.4), Math.round(60_000 / 64));
});

test("without a usable reading, a resting heart's beat", () => {
  for (const bpm of [null, undefined, 0, -5, Number.NaN, Number.POSITIVE_INFINITY]) {
    assert.equal(beatInterval(bpm), Math.round(60_000 / RESTING_BPM), String(bpm));
  }
});

test("a heart rate out of reach is kept within reason", () => {
  assert.equal(beatInterval(5), Math.round(60_000 / MIN_BPM));
  assert.equal(beatInterval(400), Math.round(60_000 / MAX_BPM));
});

const now = Date.UTC(2026, 11, 3, 20, 0);

function readings(series: RecentReadings["series"]): RecentReadings {
  return { from: now - 86_400_000, to: now, hours: 24, devices: [], sleep: [], series };
}

test("the latest heart rate is the heart rate series' latest reading", () => {
  const r = readings([
    { metric: "SPO2", points: [{ at: now - 60_000, value: 97 }], latest: { at: now - 60_000, value: 97 } },
    { metric: "HEART_RATE", points: [{ at: now - 600_000, value: 70 }, { at: now - 120_000, value: 63.6 }], latest: { at: now - 120_000, value: 63.6 } },
  ]);
  assert.deepEqual(latestHeart(r), { bpm: 64, at: now - 120_000 });
  // Without a summary, the last point.
  assert.deepEqual(latestHeart(readings([{ metric: "HEART_RATE", points: [{ at: now - 60_000, value: 81 }] }])), { bpm: 81, at: now - 60_000 });
});

test("no heart rate, no latest", () => {
  assert.equal(latestHeart(null), null);
  assert.equal(latestHeart(readings([])), null);
  assert.equal(latestHeart(readings([{ metric: "HEART_RATE", points: [] }])), null);
  assert.equal(latestHeart(readings([{ points: [{ at: now, value: 70 }] }])), null);
  assert.equal(latestHeart(readings([{ metric: "HEART_RATE", points: [{ at: now, value: 0 }] }])), null);
});

test("the heart's line says what's true", () => {
  assert.equal(heartLine({ bpm: 64, at: now - 5 * 60_000 }, now), "Your heart's at 64 bpm right now");
  assert.equal(heartLine({ bpm: 64, at: now - 40 * 60_000 }, now), "Your heart was at 64 bpm, 40 min ago");
  assert.equal(heartLine({ bpm: 58, at: now - 5 * 3_600_000 }, now), "Your heart was at 58 bpm, 5 h ago");
  assert.equal(heartLine(null, now), "A resting heart, about 70 bpm");
});

test("credits: Open Food Facts only where it's on", () => {
  const map = (state: DataMap["destinations"][number]["state"]): DataMap => ({
    destinations: [{ path: "FOOD_DATABASE", name: "Open Food Facts", who: "", what: "", whenSent: "", state }],
    note: "",
  });
  const ids = (m?: DataMap | null) => credits(m).map((c) => c.id);
  assert.deepEqual(ids(null), ["lexend", "kokoro", "usda", "nws"]);
  assert.deepEqual(ids(map("ON")), ["lexend", "kokoro", "usda", "nws", "off"]);
  assert.deepEqual(ids(map("PAUSED")), ["lexend", "kokoro", "usda", "nws"]);
  assert.ok(credits(map("ON")).every((c) => c.url.startsWith("https://")));
});

test("the page's section ids stay as saved", () => {
  assert.deepEqual([...ABOUT_SECTIONS], ["links", "credits"]);
});
