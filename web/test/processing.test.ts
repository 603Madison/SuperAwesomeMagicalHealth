// The ultra-processed share (src/lib/processing.ts): unknown calories never count as not ultra-processed (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { coveragePercent, fromText, processingLabel, shareText, sumShares, ultraPercent } from "../src/lib/processing.ts";

test("the share is of the calories that could be told, and says how many those were", () => {
  const share = { calories: 1000, knownCalories: 800, ultraCalories: 200, guessedCalories: 100 };
  assert.equal(ultraPercent(share), 25);
  assert.equal(coveragePercent(share), 80);
  assert.equal(shareText(share), "25% of the 80% of calories that could be told");
  assert.equal(shareText({ calories: 500, knownCalories: 500, ultraCalories: 250, guessedCalories: 0 }), "50% of calories");
});

test("nothing is said when nothing could be told", () => {
  assert.equal(shareText({ calories: 500, knownCalories: 0, ultraCalories: 0, guessedCalories: 0 }), null);
  assert.equal(shareText(undefined), null);
  assert.equal(ultraPercent(undefined), null);
});

test("days add up, and labels are plain", () => {
  const week = sumShares([
    { calories: 100, knownCalories: 100, ultraCalories: 50, guessedCalories: 0 },
    { calories: 300, knownCalories: 100, ultraCalories: 0, guessedCalories: 100 },
  ]);
  assert.deepEqual(week, { calories: 400, knownCalories: 200, ultraCalories: 50, guessedCalories: 100 });
  assert.equal(processingLabel("ULTRA_PROCESSED"), "Ultra-processed");
  assert.equal(fromText("NAME"), "a best guess from its name");
  assert.equal(fromText("YOU"), null);
});
