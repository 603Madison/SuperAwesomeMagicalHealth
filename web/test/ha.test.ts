// High availability (src/lib/ha.ts): the term sent back on every request, a standby's 409, the
// banner's link, and the words for Admin › Server › High availability (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  KEY_STEPS, STATE_TEXT, agoText, bytesText, codeLeft, conflictText, conflictsText, copyProgress, failoverCountdown, failoverLine, failoverWait,
  forgetTerm, haProblem, hearTerm, higherTerm, knownTerm, lagText, mainLink, problemText, recentReports, reportLine, roleChanged, serverUrl,
  showsStandbyBanner, spanText, standbyOf, termHeaders,
} from "../src/lib/ha.ts";
import { HA_TEXT, type HaReconcileReport, type HaState, type HaStatus } from "../src/lib/types.ts";

const M = 60_000;

test("the highest term heard is kept and sent back", () => {
  assert.equal(higherTerm(3, "5"), 5);
  assert.equal(higherTerm(5, "3"), 5);
  assert.equal(higherTerm(4, null), 4);
  assert.equal(higherTerm(4, ""), 4);
  assert.equal(higherTerm(4, "-9"), 4);
  assert.equal(higherTerm(4, "7.5"), 4);
  assert.equal(higherTerm(4, "abc"), 4);
  assert.equal(higherTerm(0, " 12 "), 12);

  forgetTerm();
  assert.deepEqual(termHeaders(), {}, "nothing to send before a paired server answers");
  hearTerm("4");
  hearTerm("2");
  hearTerm(null);
  assert.equal(knownTerm(), 4);
  assert.deepEqual(termHeaders(), { "X-SAMH-Term": "4" });
  hearTerm("6");
  assert.deepEqual(termHeaders(), { "X-SAMH-Term": "6" });
  forgetTerm();
});

test("a standby's 409 says where the main is", () => {
  const s = standbyOf(409, { error: HA_TEXT.STANDBY, code: "standby", main: "https://main.example.com/", term: 4 });
  assert.deepEqual(s, { message: HA_TEXT.STANDBY, main: "https://main.example.com", handingOver: false });
  // A main handing over: try again in a moment, nowhere else to go yet.
  assert.deepEqual(standbyOf(409, { error: HA_TEXT.HANDING_OVER, code: "standby", main: "https://b.example.com" }),
    { message: HA_TEXT.HANDING_OVER, main: null, handingOver: true });
  // Anything else isn't one.
  assert.equal(standbyOf(409, { error: "Paired already", code: "x" }), null);
  assert.equal(standbyOf(400, { error: "x", code: "standby" }), null);
  assert.equal(standbyOf(409, null), null);
  assert.equal(standbyOf(409, "standby"), null);
  // An address that isn't http(s) is never offered as a link.
  assert.equal(standbyOf(409, { error: "x", code: "standby", main: "javascript:alert(1)" })?.main, null);
});

test("server addresses: http(s) only, no trailing slash, no credentials", () => {
  assert.equal(serverUrl("https://health.example.com/"), "https://health.example.com");
  assert.equal(serverUrl("https://example.com/health//"), "https://example.com/health");
  assert.equal(serverUrl("http://192.168.1.4:8080"), "http://192.168.1.4:8080");
  assert.equal(serverUrl("ftp://example.com"), null);
  assert.equal(serverUrl("data:text/html,hi"), null);
  assert.equal(serverUrl("https://user:pw@example.com"), null);
  assert.equal(serverUrl("not a url"), null);
  assert.equal(serverUrl(""), null);
  assert.equal(serverUrl(undefined), null);
});

test("the banner's link is the same page on the main", () => {
  assert.equal(mainLink("https://main.example.com", { pathname: "/meds", search: "?day=2026-12-02", hash: "#today" }), "https://main.example.com/meds?day=2026-12-02#today");
  assert.equal(mainLink("https://main.example.com/", { pathname: "/" }), "https://main.example.com/");
  assert.equal(mainLink(null, { pathname: "/" }), null);
  assert.equal(mainLink("javascript:void(0)", { pathname: "/" }), null);
});

test("the banner shows on a standby only", () => {
  assert.equal(showsStandbyBanner({ role: "STANDBY", term: 2, servers: ["a", "b"], readOnly: true, main: "https://a" }), true);
  assert.equal(showsStandbyBanner({ role: "MAIN", term: 2, servers: ["a", "b"], readOnly: false }), false);
  assert.equal(showsStandbyBanner({ role: "ALONE", term: 0, servers: [], readOnly: false }), false);
  assert.equal(showsStandbyBanner(null), false);
});

test("a different role in an answer asks /api/ha again", () => {
  assert.equal(roleChanged("MAIN", "MAIN"), false);
  assert.equal(roleChanged("MAIN", "STANDBY"), true);
  assert.equal(roleChanged("ALONE", null), false);
  assert.equal(roleChanged("STANDBY", null), true, "unpaired: answers carry no role");
  assert.equal(roleChanged(null, "STANDBY"), false, "not loaded yet");
});

function status(s: Partial<HaStatus>): HaStatus {
  return {
    role: "STANDBY", term: 3, state: "IN_SYNC", schema: 40, version: "0.18.0", keyId: "k-3f9a", lastSeq: 100, appliedSeq: 100, lagChanges: 0, lagSeconds: 0,
    logChanges: 0, failoverWaitMinutes: 10, autoFailover: true, paused: false, filesPending: 0, allowHttp: false, reports: [], events: [], ...s,
  };
}

test("every state has words", () => {
  const states: HaState[] = ["ALONE", "MAIN", "STANDBY_AWAY", "COPYING", "CATCHING_UP", "IN_SYNC", "MAIN_AWAY", "PAUSED", "VERSION_MISMATCH", "RECONCILING", "HANDING_OVER", "PAIRING_LOST"];
  for (const s of states) assert.ok(STATE_TEXT[s].label.length > 0, s);
});

test("how far behind, in words", () => {
  assert.equal(lagText(status({ lagChanges: 0 })), "This server has every change.");
  assert.equal(lagText(status({ lagChanges: 12, lagSeconds: 8 })), "This server is 12 changes behind (about 8 seconds).");
  assert.equal(lagText(status({ lagChanges: 1 })), "This server is 1 change behind.");
  assert.equal(lagText(status({ role: "MAIN", state: "MAIN", lagChanges: 1200 })), "The standby is 1,200 changes behind.");
  assert.equal(lagText(status({ state: "COPYING", lagChanges: 5000 })), null);
  assert.equal(lagText(status({ role: "ALONE", state: "ALONE" })), null);
});

test("times and sizes", () => {
  const now = Date.UTC(2026, 11, 2, 20);
  assert.equal(agoText(now - 3000, now), "just now");
  assert.equal(agoText(now - 40_000, now), "40 seconds ago");
  assert.equal(agoText(now - M, now), "a minute ago");
  assert.equal(agoText(now - 12 * M, now), "12 minutes ago");
  assert.equal(agoText(now - 3 * 60 * M, now), "3 hours ago");
  assert.equal(agoText(now - 3 * 24 * 60 * M, now), "3 days ago");
  assert.equal(spanText(1), "1 second");
  assert.equal(spanText(600), "10 minutes");
  assert.equal(spanText(3600), "1 hour");
  assert.equal(spanText(2 * 3600 + 5 * 60), "2 hours 5 minutes");
  assert.equal(bytesText(640_000), "640 KB");
  assert.equal(bytesText(18_400_000), "18 MB");
  assert.equal(bytesText(1_240_000_000), "1.2 GB");
});

test("a whole copy's progress", () => {
  assert.equal(copyProgress(undefined), null);
  assert.deepEqual(copyProgress({ bytes: 420_000_000, total: 1_200_000_000, files: 0 }), { percent: 35, text: "Copying the main's database: 420 MB of 1.2 GB (35%)" });
  assert.deepEqual(copyProgress({ bytes: 5_000_000, total: 0, files: 0 }), { percent: null, text: "Copying the main's database: 5 MB so far" });
  assert.equal(copyProgress({ bytes: 2, total: 1, files: 0 })?.percent, 100);
});

test("the failover countdown", () => {
  const now = Date.UTC(2026, 11, 2, 20);
  const away = status({ state: "MAIN_AWAY", failoverAt: now + 6 * M + 5000, failoverWaitMinutes: 10 });
  const c = failoverCountdown(away, now)!;
  assert.equal(c.text, "Takes over in 6:05 unless the main answers.");
  assert.equal(c.percent, 39);
  assert.equal(failoverCountdown(status({ failoverAt: now + 30_000 }), now)!.text, "Takes over in 30 seconds unless the main answers.");
  assert.equal(failoverCountdown(status({ failoverAt: now + 2 * 60 * M, failoverWaitMinutes: 180 }), now)!.text, "Takes over in 2 hours unless the main answers.");
  assert.deepEqual(failoverCountdown(status({ failoverAt: now - 1000 }), now), { text: "Taking over now, unless the main answers first.", left: 0, percent: 100 });
  // It wouldn't take over: paused, by hand only, the main, or no time set.
  assert.equal(failoverCountdown(status({ failoverAt: now + M, paused: true }), now), null);
  assert.equal(failoverCountdown(status({ failoverAt: now + M, autoFailover: false }), now), null);
  assert.equal(failoverCountdown(status({ role: "MAIN", failoverAt: now + M }), now), null);
  assert.equal(failoverCountdown(status({}), now), null);
});

test("the server's problem, with its times said locally", () => {
  const time = (ms: number) => new Date(ms).toISOString().slice(11, 16);
  assert.equal(problemText("The main hasn't answered since 2026-12-02T19:58:12.345Z (connection refused)", time), "The main hasn't answered since 19:58 (connection refused)");
  assert.equal(problemText("The main hasn't answered since 2026-12-02T19:58:12Z ()", time), "The main hasn't answered since 19:58");
  assert.equal(problemText("Update both to the same version.", time), "Update both to the same version.");
  assert.equal(problemText(undefined, time), null);
});

test("the failover wait: 2 to 1440 whole minutes", () => {
  assert.equal(failoverWait(10), 10);
  assert.equal(failoverWait(2), 2);
  assert.equal(failoverWait(1440), 1440);
  assert.equal(failoverWait(1), null);
  assert.equal(failoverWait(1441), null);
  assert.equal(failoverWait(2.5), null);
  assert.equal(failoverWait(null), null);
  assert.equal(failoverLine({ autoFailover: true, failoverWaitMinutes: 10 }), "The standby takes over by itself after 10 minutes without hearing from the main.");
  assert.equal(failoverLine({ autoFailover: false, failoverWaitMinutes: 10 }), "The standby takes over only when an admin promotes it.");
});

test("a pairing code's time left", () => {
  const now = 1_000_000;
  assert.equal(codeLeft(now + 10 * M, now), "Works once, for 10 more minutes.");
  assert.equal(codeLeft(now + 30_000, now), "Works once, for 1 more minute.");
  assert.equal(codeLeft(now - 1, now), "This code has run out: make a new one.");
});

const report = (r: Partial<HaReconcileReport>): HaReconcileReport => ({
  at: 0, fromTerm: 3, changes: 0, inserted: 0, updated: 0, deleted: 0, unchanged: 0, conflicts: 0, skipped: 0, items: [], ...r,
});

test("reconciliation reports, plainly", () => {
  assert.equal(reportLine(report({ changes: 42, inserted: 30, updated: 8, deleted: 2, unchanged: 2 })), "Merged 42 changes from the old main (term 3): 30 new, 8 changed, 2 removed, 2 already here.");
  assert.equal(reportLine(report({ changes: 1, skipped: 1 })), "Merged 1 change from the old main (term 3): 1 skipped.");
  assert.equal(reportLine(report({ changes: 0 })), "Merged 0 changes from the old main (term 3).");
  assert.equal(conflictsText(0), "No conflicts");
  assert.equal(conflictsText(1), "1 conflict");
  assert.equal(conflictsText(3), "3 conflicts");
  assert.deepEqual(conflictText({ table: "entries", theirsAt: 2, oursAt: 1, kept: "theirs", change: "update" }), { change: "Changed", kept: "The old main's (later)" });
  assert.deepEqual(conflictText({ table: "entries", theirsAt: 1, oursAt: 2, kept: "ours", change: "delete" }), { change: "Removed", kept: "This server's (later)" });
  assert.deepEqual(conflictText({ table: "entries", theirsAt: 1, oursAt: 2, kept: "ours", change: "insert" }).change, "Added");
  // The last 20, newest first.
  const many = Array.from({ length: 25 }, (_, i) => report({ at: i }));
  const shown = recentReports(many);
  assert.equal(shown.length, 20);
  assert.equal(shown[0].at, 24);
  assert.equal(shown[19].at, 5);
  assert.deepEqual(recentReports(undefined), []);
});

test("errors, plainly", () => {
  const key = haProblem(409, "The two servers have different keys…", { error: "x", code: "key_mismatch" });
  assert.equal(key.title, "The two servers have different keys");
  assert.deepEqual(key.steps, KEY_STEPS);
  assert.ok(KEY_STEPS.some((s) => s.includes("secret.key")) && KEY_STEPS.some((s) => s.includes("SAMH_KEY_FILE")));
  assert.equal(haProblem(409, "The other server runs version 0.17.0…", { code: "version" }).text, "The other server runs version 0.17.0…");
  assert.equal(haProblem(403, "x", { code: "bad_code" }).title, "That code isn't right");
  assert.equal(haProblem(403, "x", { code: "expired" }).title, "That code has run out");
  assert.equal(haProblem(403, "x", { code: "no_code" }).title, "The main isn't waiting for a code");
  const unreachable = haProblem(409, "The main didn't answer, so it couldn't hand over. Promote anyway?", { code: "main_unreachable" });
  assert.equal(unreachable.askForce, true);
  assert.equal(unreachable.text, "The main didn't answer, so it couldn't hand over. Promote anyway?");
  assert.deepEqual(haProblem(502, "Couldn't reach a server at https://x", { error: "Couldn't reach a server at https://x" }), { title: "Couldn't reach the main", text: "Couldn't reach a server at https://x" });
  assert.equal(haProblem(0, "Can't reach the server").title, "Can't reach this server");
  assert.deepEqual(haProblem(409, "This server is paired already: unpair it first", { error: "…" }), { title: "That didn't work", text: "This server is paired already: unpair it first" });
});
