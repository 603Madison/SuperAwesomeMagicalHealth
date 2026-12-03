// Feeling ill (src/lib/illness.ts): Care's card, how unwell a check-in says, its words, the chips'
// levels, today's check-in starting from the last, temperatures and where it lives (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  ILLNESS_PATH, careIllness, illnessCheckInPath, illnessStartPath, load, nextLevel, startFrom, startsIllness, symptomWords, tempText, tempToC,
} from "../src/lib/illness.ts";
import { backFor, tabOf } from "../src/lib/nav.ts";
import type { IllnessView } from "../src/lib/types.ts";

const view = (change: Partial<IllnessView> = {}): IllnessView => ({
  episode: { onset: 0, exposure: [], tests: [], id: "i1" },
  checkIns: [],
  picture: { headline: "Most like a cold", alsoPossible: [], reasons: [], tested: false, onlyATest: "Only a test can tell COVID and flu apart." },
  course: { day: 3, stage: "Usually the worst days", trend: "EASING", trendText: "Easing", next: [], feverDays: 0, aroundOthers: "" },
  help: { emergencyTitle: "", emergency: [], doctorTitle: "", doctor: [], earlyReasons: [] },
  days: [], signs: [], medicines: [], checkedInToday: false,
  line: "Feeling ill · day 3 · most like a cold · easing",
  ...change,
});

test("Care's card: the day on top, the picture and trend under it, and whether today's check-in is to do", () => {
  assert.deepEqual(careIllness(view()), { title: "Feeling ill · day 3", sub: "most like a cold · easing", checkIn: true });
  assert.equal(careIllness(view({ checkedInToday: true })).checkIn, false);
  assert.equal(careIllness(view({ episode: { onset: 0, end: 5, exposure: [], tests: [] } })).checkIn, false);
  // A line with nothing past the day falls back to the stage.
  assert.equal(careIllness(view({ line: "Feeling ill · day 1" })).sub, "Usually the worst days");
});

test("how unwell a check-in says: the levels, and how far from well", () => {
  assert.equal(load({ symptoms: { COUGH: 2, FEVER: 3 }, feeling: 2 }), 8);
  assert.equal(load({ symptoms: {}, feeling: 5 }), 0);
  assert.equal(load({ symptoms: { COUGH: 0, SNEEZING: 1 } }), 1);
});

test("a check-in's words: worst first, with the person's own at the end", () => {
  const labels = { COUGH: "Cough", SORE_THROAT: "Sore throat" };
  const levels = ["A little", "Quite bad", "Very bad"];
  assert.equal(symptomWords({ symptoms: { SORE_THROAT: 1, COUGH: 2 }, other: ["earache"] }, labels, levels), "Cough (quite bad), sore throat (a little), earache");
  assert.equal(symptomWords({ symptoms: { COUGH: 0 } }, labels, levels), "No symptoms");
});

test("a symptom's chip goes none, a little, quite bad, very bad, then none", () => {
  assert.deepEqual([undefined, 1, 2, 3].map(nextLevel), [1, 2, 3, 0]);
});

test("today's check-in starts from the last one's symptoms, not what helped", () => {
  const last = { at: 1, symptoms: { COUGH: 2 }, other: ["earache"], helps: ["rest"], feeling: 2, temperatureC: 38.2 };
  const next = startFrom(last, 99);
  assert.deepEqual(next, { at: 99, symptoms: { COUGH: 2 }, other: ["earache"], helps: [] });
  next.symptoms.COUGH = 1;
  assert.equal(last.symptoms.COUGH, 2, "the last check-in stays as it was");
  assert.deepEqual(startFrom(undefined, 5), { at: 5, symptoms: {}, other: [], helps: [] });
});

test("temperatures in the person's units, and back to °C", () => {
  assert.equal(tempText(38, false), "38 °C");
  assert.equal(tempText(38.55, false), "38.6 °C");
  assert.equal(tempText(38, true), "100.4 °F");
  assert.equal(tempToC("38.5", false), 38.5);
  assert.equal(tempToC("38,5", false), 38.5);
  assert.equal(tempToC("100.4", true), 38);
  assert.equal(tempToC("", false), null);
  assert.equal(tempToC("hot", false), null);
  assert.equal(tempToC("12", false), null, "nothing like a body temperature");
});

test("where it lives: under Symptoms, in Care, its back arrow to Care (a past one's to the page)", () => {
  assert.equal(illnessCheckInPath(), `${ILLNESS_PATH}?checkin=1`);
  assert.equal(illnessStartPath(1700000000000.4), `${ILLNESS_PATH}?start=1700000000000`);
  assert.equal(tabOf(ILLNESS_PATH), "care");
  assert.equal(tabOf(`${ILLNESS_PATH}/i1`), "care");
  assert.equal(backFor(ILLNESS_PATH)?.to, "/care");
  assert.equal(backFor(`${ILLNESS_PATH}/i1`)?.to, ILLNESS_PATH);
});

test("the alerts that offer to start tracking: getting ill and fever, not heart rhythm", () => {
  assert.ok(startsIllness("GETTING_SICK"));
  assert.ok(startsIllness("POSSIBLE_FEVER"));
  assert.ok(!startsIllness("IRREGULAR_RHYTHM"));
  assert.ok(!startsIllness("HIGH_HEART_RATE"));
});
