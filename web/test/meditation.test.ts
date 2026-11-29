// Guided meditation's pure parts (src/lib/meditation.ts): the timeline (from the recordings'
// seconds), the time left, the pacer, how each step is heard and its fallbacks, the voice and
// background sound chosen, the recordings to fetch and keep, the sentences the fallback voice reads
// one at a time, and which device voice may read them (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  BACKGROUNDS, DUCK_DB, LEVEL_DB, PACER_MAX, PACER_MIN, START, TEXT_ONLY, advance, afterWords, buildTimeline, chooseVoice, clipPath, clipsFor, clockText,
  daysThisWeek, dbToGain, defaultLength, feltWord, heardAs, isDone, listenChoices, loggedMinutes, meditationGroups, pacerAt, resolveBackground, resolveLevel,
  resolveListen, saySeconds, speechSeconds, splitSentences, staleClips, timeLeft, timingVoice, totalSeconds, voiceOverdue, weekLine, worthLogging,
  type VoiceLike,
} from "../src/lib/meditation.ts";
import type { Meditation } from "../src/lib/types.ts";

const breath = { inSeconds: 4, holdSeconds: 0, outSeconds: 6, rounds: 3 };
const steps = [
  { say: "One two three four five.", pauseSeconds: 10 }, // 5 words: 2 s
  { say: "Breathe with the circle now.", pauseSeconds: 5, breath }, // 5 words: 2 s, then 30 s of breaths
  { say: "Rest.", pauseSeconds: 0 }, // 1 word: at least a second
];

test("a meditation plays as words, then breaths, then a pause, for each step", () => {
  const t = buildTimeline({ steps });
  assert.deepEqual(t.map((s) => [s.kind, s.step, s.seconds, s.start]), [
    ["say", 0, 2, 0], ["pause", 0, 10, 2],
    ["say", 1, 2, 12], ["breath", 1, 30, 14], ["pause", 1, 5, 44],
    ["say", 2, 1, 49],
  ]);
  assert.equal(totalSeconds(t), 50);
  assert.equal(t[3].breath, breath);
  assert.equal(speechSeconds("Ten words at two and a half each second: four."), 4);
});

test("as text only, words take their time and carry on into what follows", () => {
  const t = buildTimeline({ steps });
  let pos = advance(t, START, 1, false);
  assert.deepEqual(pos, { index: 0, elapsed: 1 });
  pos = advance(t, pos, 4, false);
  assert.deepEqual(pos, { index: 1, elapsed: 3 });
  // A long gap (the tab was in the background) runs on through several segments.
  pos = advance(t, pos, 20, false);
  assert.deepEqual(pos, { index: 3, elapsed: 11 });
  pos = advance(t, pos, 1000, false);
  assert.ok(isDone(t, pos));
  assert.equal(timeLeft(t, pos), 0);
});

test("read aloud, words wait for the voice to finish, however long it takes", () => {
  const t = buildTimeline({ steps });
  let pos = advance(t, START, 30, true);
  assert.deepEqual(pos, { index: 0, elapsed: 2 }, "held at the end of the words");
  pos = afterWords(t, pos);
  assert.deepEqual(pos, { index: 1, elapsed: 0 });
  pos = advance(t, pos, 4, true);
  assert.deepEqual(pos, { index: 1, elapsed: 4 });
  // Not words: afterWords leaves it be.
  assert.deepEqual(afterWords(t, pos), pos);
});

test("the time left counts down to the end", () => {
  const t = buildTimeline({ steps });
  assert.equal(timeLeft(t, START), 50);
  assert.equal(timeLeft(t, { index: 3, elapsed: 10 }), 50 - 14 - 10);
  assert.equal(clockText(65), "1:05");
  assert.equal(clockText(0.2), "0:01");
  assert.equal(clockText(0), "0:00");
  assert.equal(clockText(600), "10:00");
});

test("the pacer breathes in, holds and breathes out, round by round", () => {
  const b = { inSeconds: 4, holdSeconds: 2, outSeconds: 6, rounds: 2 };
  const start = pacerAt(b, 0);
  assert.equal(start.phase, "in");
  assert.equal(start.round, 1);
  assert.equal(start.secondsLeft, 4);
  assert.equal(start.scale, PACER_MIN);
  assert.equal(pacerAt(b, 2).phase, "in");
  assert.ok(Math.abs(pacerAt(b, 2).scale - (PACER_MIN + PACER_MAX) / 2) < 1e-9, "halfway in, halfway grown");
  assert.equal(pacerAt(b, 4.5).phase, "hold");
  assert.equal(pacerAt(b, 4.5).scale, PACER_MAX);
  assert.equal(pacerAt(b, 7).phase, "out");
  assert.equal(pacerAt(b, 7).secondsLeft, 5);
  assert.ok(pacerAt(b, 11.9).scale < PACER_MIN + 0.01);
  const second = pacerAt(b, 12);
  assert.equal(second.phase, "in");
  assert.equal(second.round, 2);
  // Done: resting small.
  const after = pacerAt(b, 24);
  assert.equal(after.phase, "out");
  assert.equal(after.scale, PACER_MIN);
  // No hold at all: straight from in to out.
  assert.equal(pacerAt({ ...b, holdSeconds: 0 }, 4).phase, "out");
});

test("words are read a sentence at a time, and a long sentence in parts", () => {
  assert.deepEqual(splitSentences("Welcome. Lie down or sit!  Is that comfortable? Good…   rest now"), [
    "Welcome.", "Lie down or sit!", "Is that comfortable?", "Good…", "rest now",
  ]);
  assert.deepEqual(splitSentences("“Yes, that happened.” Then set it down."), ["“Yes, that happened.”", "Then set it down."]);
  assert.deepEqual(splitSentences(""), []);
  const long = "Start at the top of your head, notice whatever is there, warmth or coolness or tingling, and then let your attention move slowly down to your forehead and your eyes, and your cheeks.";
  const parts = splitSentences(long, 80);
  assert.ok(parts.length > 1);
  assert.ok(parts.every((p) => p.length <= 80), parts.join(" | "));
  assert.equal(parts.join(" "), long);
});

const voice = (name: string, lang: string, localService: boolean, extra: Partial<VoiceLike> = {}): VoiceLike => ({ name, lang, localService, ...extra });

test("only a voice on this device reads: never a cloud one", () => {
  const cloud = [voice("Google US English", "en-US", false), voice("Google UK English Female", "en-GB", false), voice("Microsoft Aria Online (Natural)", "en-US", false)];
  assert.equal(chooseVoice(cloud, "en-US"), null, "nothing local: text only");
  const local = voice("Samantha", "en-US", true);
  assert.equal(chooseVoice([...cloud, local], "en-GB"), local);
  // A voice whose localService isn't plainly true doesn't count.
  assert.equal(chooseVoice([{ name: "Odd", lang: "en-US" } as unknown as VoiceLike], "en-US"), null);
});

test("the person's own English comes first, then better voices, then the default; never another language or a novelty voice", () => {
  const us = voice("Alex", "en-US", true, { default: true });
  const gb = voice("Daniel", "en-GB", true);
  const gbBetter = voice("Serena (Enhanced)", "en_GB", true);
  const fr = voice("Thomas", "fr-FR", true);
  const bells = voice("Bells", "en-US", true);
  assert.equal(chooseVoice([us, gb], "en-GB"), gb);
  assert.equal(chooseVoice([us, gb, gbBetter], "en-GB"), gbBetter);
  assert.equal(chooseVoice([gb, us], "en-US"), us);
  assert.equal(chooseVoice([gb, us], "en"), us, "no region: the default");
  // The meditations are English: a French page still gets an English voice, never a French one reading English.
  assert.equal(chooseVoice([fr, gb], "fr-FR"), gb);
  assert.equal(chooseVoice([fr], "fr-FR"), null);
  assert.equal(chooseVoice([bells], "en-US"), null);
  assert.equal(chooseVoice([voice("Bad News", "en-US", true), gb], "en-US"), gb);
});

// ---- Recorded voices ----

const VOICES = [{ id: "warm", label: "Warm" }, { id: "soft", label: "Soft, almost a whisper" }];
const clip = (file: string, seconds: number) => ({ file, seconds });
const recorded = {
  voices: VOICES,
  steps: [
    { say: "Welcome. Find a way to rest.", pauseSeconds: 5, audio: { warm: clip("a1.mp3", 6.5), soft: clip("b1.mp3", 7.25) } },
    { say: "Breathe with the circle.", pauseSeconds: 1, breath: { inSeconds: 4, holdSeconds: 0, outSeconds: 6, rounds: 2 }, audio: { warm: clip("a2.mp3", 3), soft: clip("b2.mp3", 3.5) } },
    // Not recorded in the soft voice (yet): the warm one's length stands in.
    { say: "Rest here for a while.", pauseSeconds: 12, audio: { warm: clip("a3.mp3", 4) } },
    // Not recorded at all: the calm reading pace (5 words, 2 s).
    { say: "One two three four five.", pauseSeconds: 4, audio: {} },
    // The same words as the first: the same recording.
    { say: "Welcome. Find a way to rest.", pauseSeconds: 5, audio: { warm: clip("a1.mp3", 6.5), soft: clip("b1.mp3", 7.25) } },
  ],
};

test("the words last as long as their recording in the chosen voice", () => {
  const warm = buildTimeline(recorded, "warm");
  assert.deepEqual(warm.filter((s) => s.kind === "say").map((s) => s.seconds), [6.5, 3, 4, 2, 6.5]);
  assert.equal(totalSeconds(warm), 6.5 + 5 + 3 + 20 + 1 + 4 + 12 + 2 + 4 + 6.5 + 5);
  const soft = buildTimeline(recorded, "soft");
  assert.deepEqual(soft.filter((s) => s.kind === "say").map((s) => s.seconds), [7.25, 3.5, 4, 2, 7.25], "a missing soft clip: the default voice's length");
  // Breaths and pauses don't change with the voice; where each starts does.
  assert.deepEqual(soft.map((s) => s.kind), warm.map((s) => s.kind));
  assert.equal(soft[2].start, 7.25 + 5);
  // Text only is timed in the default voice, so reading along keeps the same pace.
  assert.deepEqual(buildTimeline(recorded, timingVoice(TEXT_ONLY, VOICES)), warm);
  assert.equal(timingVoice("soft", VOICES), "soft");
  assert.equal(saySeconds({ say: "Two words." }, "warm"), speechSeconds("Two words."));
  assert.equal(saySeconds({ say: "x", audio: { warm: clip("z.mp3", 0) } }, "warm"), 1, "a zero-length clip doesn't count");
});

test("the time left counts the recordings' seconds, then the pacer and the quiet", () => {
  const t = buildTimeline(recorded, "soft");
  const total = totalSeconds(t);
  assert.equal(timeLeft(t, START), total);
  // Halfway through the first recording.
  assert.equal(timeLeft(t, { index: 0, elapsed: 3.625 }), total - 3.625);
  // A recording that runs a moment long holds its words at their end: the time left waits too.
  const held = advance(t, START, 9, true);
  assert.deepEqual(held, { index: 0, elapsed: 7.25 });
  assert.equal(timeLeft(t, held), total - 7.25);
  assert.equal(timeLeft(t, afterWords(t, held)), total - 7.25);
  assert.equal(clockText(timeLeft(t, START)), "1:11");
});

test("each step is heard by its recording, else the device's voice, else as text; text only is always just text", () => {
  assert.equal(heardAs("warm", true, true), "clip");
  assert.equal(heardAs("warm", true, false), "clip");
  assert.equal(heardAs("warm", false, true), "speech", "the recording failed: the device's own voice reads it");
  assert.equal(heardAs("soft", false, false), "text", "no device voice either: the words show");
  assert.equal(heardAs(TEXT_ONLY, true, true), "text");
  // A recording's end is known: it's given a moment. The device's voice is only estimated: it's given longer.
  assert.equal(voiceOverdue("clip", 6, 2), false);
  assert.equal(voiceOverdue("clip", 6, 3.5), true);
  assert.equal(voiceOverdue("speech", 6, 10), false);
  assert.equal(voiceOverdue("speech", 6, 19), true);
  assert.equal(voiceOverdue("text", 6, 1000), false);
});

test("the voice: Warm, Soft or text only, remembered; Warm to start; the device's voice is never a choice", () => {
  assert.deepEqual(listenChoices(VOICES).map((c) => c.label), ["Warm", "Soft, almost a whisper", "Text only"]);
  assert.equal(resolveListen(null, VOICES), "warm");
  assert.equal(resolveListen("soft", VOICES), "soft");
  assert.equal(resolveListen("text", VOICES), TEXT_ONLY);
  assert.equal(resolveListen("gone", VOICES), "warm", "a voice the server no longer has: the default");
  assert.equal(resolveListen("voice", VOICES), "warm");
  assert.equal(resolveListen(null, [{ id: "other", label: "Other" }]), "other");
  assert.equal(resolveListen("warm", []), TEXT_ONLY, "no recordings at all: text");
});

test("the recordings to fetch: the chosen voice's, each once, in order; none for text only", () => {
  const warm = clipsFor(recorded, "warm");
  assert.deepEqual(warm.map((c) => [c.path, c.steps]), [
    ["/api/meditations/audio/warm/a1.mp3", [0, 4]], ["/api/meditations/audio/warm/a2.mp3", [1]], ["/api/meditations/audio/warm/a3.mp3", [2]],
  ]);
  assert.deepEqual(clipsFor(recorded, "soft").map((c) => c.steps), [[0, 4], [1]]);
  assert.deepEqual(clipsFor(recorded, TEXT_ONLY), []);
  assert.equal(clipPath("soft", "a b.mp3"), "/api/meditations/audio/soft/a%20b.mp3");
});

test("kept recordings no meditation uses any more are let go; nothing else in the cache is touched", () => {
  const kept = [
    "https://health.example/api/meditations/audio/warm/a1.mp3", "https://health.example/api/meditations/audio/soft/b2.mp3",
    "https://health.example/api/meditations/audio/warm/old.mp3", "/api/meditations/audio/soft/a1.mp3", "https://health.example/api/meditations",
  ];
  assert.deepEqual(staleClips(kept, [recorded]), ["https://health.example/api/meditations/audio/warm/old.mp3", "/api/meditations/audio/soft/a1.mp3"]);
});

test("the background sound: Off to start, Quiet or Softer, well under the voice", () => {
  assert.deepEqual(BACKGROUNDS.map((b) => b.label), ["Off", "Soft rain", "Low hum"]);
  assert.equal(resolveBackground(null), "off");
  assert.equal(resolveBackground("rain"), "rain");
  assert.equal(resolveBackground("loud"), "off");
  assert.equal(resolveLevel(null), "quiet");
  assert.equal(resolveLevel("softer"), "softer");
  assert.ok(LEVEL_DB.softer < LEVEL_DB.quiet && LEVEL_DB.quiet <= -15, "softer is softer, and both sit well below the voice");
  assert.ok(Math.abs(dbToGain(-6) - 0.501) < 0.001);
  assert.ok(dbToGain(DUCK_DB) < 1 && dbToGain(DUCK_DB) > 0.5, "it dips a little under the voice, never out");
});

const med = (id: string, kind: Meditation["kind"], title: string, minutes: number): Meditation => ({ id, kind, title, minutes, about: `${title}.`, steps: [], voices: VOICES });
const LIST = [
  med("wind-down-5", "WIND_DOWN", "Wind down", 5), med("wind-down-10", "WIND_DOWN", "Wind down", 10), med("wind-down-15", "WIND_DOWN", "Wind down", 15),
  med("body-scan-10", "BODY_SCAN", "Body scan", 10), med("body-scan-5", "BODY_SCAN", "Body scan", 5),
  med("breathing-15", "BREATHING", "Slow breathing", 15),
];

test("the meditations by kind, the one used last first, at the length used last", () => {
  const plain = meditationGroups(LIST);
  assert.deepEqual(plain.map((g) => g.kind), ["WIND_DOWN", "BODY_SCAN", "BREATHING"]);
  assert.deepEqual(plain[1].lengths.map((l) => l.minutes), [5, 10]);
  const last = meditationGroups(LIST, "body-scan-5");
  assert.deepEqual(last.map((g) => g.kind), ["BODY_SCAN", "WIND_DOWN", "BREATHING"]);
  assert.equal(defaultLength(last[0], "body-scan-5"), "body-scan-5");
  assert.equal(defaultLength(last[1], "body-scan-5"), "wind-down-10");
  assert.equal(defaultLength(last[2], null), "breathing-15");
  assert.deepEqual(meditationGroups(LIST, "gone-10").map((g) => g.kind), ["WIND_DOWN", "BODY_SCAN", "BREATHING"]);
});

test("what's logged: a finished one, or one stopped after a minute; minutes within the server's limits", () => {
  assert.equal(worthLogging(20, true), true);
  assert.equal(worthLogging(59, false), false);
  assert.equal(worthLogging(60, false), true);
  assert.equal(loggedMinutes(90), 1.5);
  assert.equal(loggedMinutes(0), 0.01);
  assert.equal(loggedMinutes(700 * 60), 600);
  assert.equal(feltWord(5), "Very settled");
  assert.equal(feltWord(1), "Still unsettled");
  assert.equal(feltWord(undefined), null);
  assert.equal(feltWord(9), null);
});

test("this week: the days of the last seven with a session", () => {
  const sessions = [{ date: "2026-11-25" }, { date: "2026-11-25" }, { date: "2026-11-21" }, { date: "2026-11-19" }, { date: "2026-11-18" }, {}];
  assert.equal(daysThisWeek(sessions, "2026-11-25"), 3);
  assert.equal(daysThisWeek([], "2026-11-25"), 0);
  assert.equal(weekLine(34.6), "35 min this week");
  assert.equal(weekLine(0), "None yet this week");
});
