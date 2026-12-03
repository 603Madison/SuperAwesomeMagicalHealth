// What your assistant noticed (src/lib/noticed.ts): its lines, order and the model suggestions (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { byline, kindLabel, noticedLine, pullCommand, shown, suggestionsFor, tierGb, whereLine } from "../src/lib/noticed.ts";
import type { AiInsight, AiInsights, AiModelGuide } from "../src/lib/types.ts";

const insight = (id: string, kind: AiInsight["kind"], updatedAt: number, extra: Partial<AiInsight> = {}): AiInsight => ({
  id, kind, title: id, body: "", createdAt: updatedAt, updatedAt, ...extra,
});

const data = (insights: AiInsight[], extra: Partial<AiInsights> = {}): AiInsights => ({
  insights, settings: { enabled: true, dataChecks: true, notify: false }, cloud: false, ...extra,
});

test("each says who it's from: a model, or the app's own checks", () => {
  assert.equal(byline({ kind: "TREND", model: "qwen3.5:9b on 192.168.1.20" }), "Written by qwen3.5:9b on 192.168.1.20");
  assert.equal(byline({ kind: "DATA" }), "From the app's checks on your data (no AI)");
  assert.equal(kindLabel("CELEBRATION"), "Going well");
});

test("things to check in the data come first, then the newest notes; put away only when asked", () => {
  const list = [insight("a", "TREND", 3), insight("b", "DATA", 1), insight("c", "PATTERN", 5), insight("d", "NUDGE", 9, { dismissedAt: 10 })];
  assert.deepEqual(shown(list).map((i) => i.id), ["b", "c", "a"]);
  assert.deepEqual(shown(list, true).map((i) => i.id), ["b", "c", "a", "d"]);
});

test("Body's line says what's there, or why nothing is coming", () => {
  assert.equal(noticedLine(data([insight("a", "TREND", 1), insight("b", "DATA", 1), insight("c", "DATA", 1)])), "1 note · 2 things to check in your data");
  assert.equal(noticedLine(data([], { waiting: "Paused in Settings › Where your data goes." })), "Paused in Settings › Where your data goes.");
  assert.equal(noticedLine(data([])), "Nothing new: it looks again every few hours");
  assert.match(noticedLine(data([], { settings: { enabled: false, dataChecks: false, notify: false } })), /^Off/);
  assert.match(noticedLine(null), /checks/);
});

test("where it's written is said plainly", () => {
  assert.match(whereLine({ model: "gemma4:12b on nas", cloud: false }), /nothing goes to a company's cloud/);
  assert.match(whereLine({ model: "gpt-5-mini", cloud: true }), /company's cloud/);
  assert.equal(whereLine({ cloud: false }), "");
});

test("model suggestions follow the machine's memory", () => {
  const guide: AiModelGuide = {
    checked: "2026-12-03", notes: [], sources: [],
    tiers: [
      { memory: "About 8 GB", note: "", models: [{ pull: "small", name: "Small", download: "3 GB", why: "", tools: true, vision: false }] },
      { memory: "12–16 GB", note: "", models: [{ pull: "mid", name: "Mid", download: "7 GB", why: "", tools: true, vision: true }] },
      { memory: "32 GB or more", note: "", models: [{ pull: "big", name: "Big", download: "19 GB", why: "", tools: true, vision: true }] },
    ],
  };
  assert.equal(tierGb("12–16 GB"), 12);
  assert.equal(suggestionsFor(guide, 16)[0].pull, "mid");
  assert.equal(suggestionsFor(guide, 4)[0].pull, "small");
  assert.equal(suggestionsFor(guide, 64)[0].pull, "big");
  assert.equal(pullCommand({ pull: "qwen3.5:9b" }), "ollama pull qwen3.5:9b");
});
