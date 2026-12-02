// Security (src/lib/security.ts): the sign-in's code step, two-factor's line, each sign-in in a line,
// the access history a day at a time, the automatic sign-out's note, plain HTTP for admins, and the
// first-run notice (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  SECURITY_NAMES, SECURITY_SECTIONS, ago, attentionCount, clearedByAdminText, codeReady, codeRefusal, eventLine, fewCodesLeft, groupSecret, historyByDay,
  historySpans, idleNote, minutesText, plainHttpLine, recoveryCodesFile, secondStepOf, sessionLine, showNotice, sortSessions, tidyCode, twoFactorLine,
} from "../src/lib/security.ts";
import { IDLE_SIGN_OUT_LABELS, type AccessEvent, type SignInSession } from "../src/lib/types.ts";

const ZONE = "America/New_York";
// 3 pm in New York on Monday 30 November 2026.
const now = Date.parse("2026-11-30T15:00:00-05:00");
const at = (iso: string) => Date.parse(iso);

test("the sections' ids and names", () => {
  assert.deepEqual([...SECURITY_SECTIONS], ["two-factor", "passkeys", "own-key", "sessions", "history", "idle"]);
  assert.deepEqual(Object.values(SECURITY_NAMES), ["Two-factor sign-in", "Passkeys", "Your own key", "Signed in now", "Access history", "Sign out automatically"]);
});

test("a 401 with a second step is a code to ask for; anything else is a plain no", () => {
  const step = secondStepOf({ error: "Enter the code", secondStep: { token: "t1", expiresAt: 5, methods: ["TOTP", "RECOVERY_CODE"] } });
  assert.deepEqual(step, { token: "t1", expiresAt: 5, methods: ["TOTP", "RECOVERY_CODE"] });
  assert.deepEqual(secondStepOf({ secondStep: { token: "t2" } })?.methods, ["TOTP", "RECOVERY_CODE"]);
  assert.equal(secondStepOf({ error: "Wrong username or password" }), null);
  assert.equal(secondStepOf({ secondStep: { token: "" } }), null);
  assert.equal(secondStepOf(null), null);
});

test("a typed code, tidied, and whether it's whole", () => {
  assert.equal(tidyCode("123 456", false), "123456");
  assert.equal(tidyCode("12-34-5678", false), "123456");
  assert.equal(tidyCode(" abcde-fghjk ", true), "abcde-fghjk");
  assert.equal(codeReady("123456", false), true);
  assert.equal(codeReady("12345", false), false);
  assert.equal(codeReady("abcde-fghjk", true), true);
  assert.equal(codeReady("ABCDEFGHJK", true), true);
  assert.equal(codeReady("abcde", true), false);
});

test("a refused code: try again, back to the password, or wait", () => {
  assert.deepEqual(codeRefusal(400, "That code didn't work"), { back: false, message: "That code didn't work" });
  assert.deepEqual(codeRefusal(401, "The server answered 401"), { back: true, message: "That took a little too long. Enter your password again." });
  assert.equal(codeRefusal(429, undefined).back, false);
  assert.match(codeRefusal(429, undefined).message, /Wait a few minutes/);
  assert.match(codeRefusal(0, "Can't reach the server").message, /Can't reach/);
});

test("the secret in fours, and the recovery codes as a file", () => {
  assert.equal(groupSecret("jbswy3dpehpk3pxp"), "JBSW Y3DP EHPK 3PXP");
  assert.equal(groupSecret("JBSWY3DPE"), "JBSW Y3DP E");
  const file = recoveryCodesFile(["abcde-fghjk", "mnpqr-stvwx"], "Health", "sam", new Date(now));
  assert.equal(file.split("\n")[0], "Health: recovery codes for sam");
  assert.match(file, /Made 2026-11-30\./);
  assert.match(file, /\nabcde-fghjk\nmnpqr-stvwx\n$/);
});

test("two-factor in a line, and when to suggest new recovery codes", () => {
  assert.equal(twoFactorLine({ enabled: false, recoveryCodesLeft: 0 }, ZONE), "Off");
  assert.equal(twoFactorLine({ enabled: true, enabledAt: at("2026-11-04T12:00:00-05:00"), recoveryCodesLeft: 8 }, ZONE), "On since 4 November 2026 · 8 recovery codes left");
  assert.equal(twoFactorLine({ enabled: true, recoveryCodesLeft: 1 }, ZONE), "On · 1 recovery code left");
  assert.equal(twoFactorLine({ enabled: true, recoveryCodesLeft: 0 }, ZONE), "On · no recovery codes left");
  assert.equal(fewCodesLeft({ enabled: true, recoveryCodesLeft: 2 }), true);
  assert.equal(fewCodesLeft({ enabled: true, recoveryCodesLeft: 3 }), false);
  assert.equal(fewCodesLeft({ enabled: false, recoveryCodesLeft: 0 }), false);
});

test("an admin turning it off is said until it's on again", () => {
  const cleared = at("2026-11-20T12:00:00-05:00");
  assert.equal(clearedByAdminText({ enabled: false, clearedByAdminAt: cleared }, ZONE), "An admin turned your two-factor sign-in off on 20 November 2026, with a new password.");
  assert.equal(clearedByAdminText({ enabled: true, enabledAt: cleared + 1000, clearedByAdminAt: cleared }, ZONE), null);
  assert.equal(clearedByAdminText({ enabled: false }, ZONE), null);
});

test("each sign-in in a line, this browser first", () => {
  const s: SignInSession = {
    id: "s1", kind: "WEB", device: "Firefox on Windows", createdAt: now - 3 * 86_400_000, lastSeenAt: now - 5 * 60_000, expiresAt: now + 86_400_000,
    current: false, signedInFrom: "192.168.1.20", method: "TWO_FACTOR",
  };
  assert.equal(sessionLine(s, now, ZONE), "Signed in 3 days ago with a password and a code · from 192.168.1.20 · used 5 min ago");
  assert.equal(sessionLine({ ...s, current: true, method: undefined, signedInFrom: undefined }, now, ZONE), "Signed in 3 days ago");
  // Days are the person's: 11:30 pm in New York on the 18th is already the 19th in UTC, and later in Auckland.
  assert.equal(ago(at("2026-11-18T23:30:00-05:00"), now, ZONE), "on 18 Nov");
  assert.equal(ago(at("2025-11-18T12:00:00-05:00"), now, ZONE), "on 18 Nov 2025");
  const list = [{ ...s, id: "a", lastSeenAt: 1 }, { ...s, id: "b", lastSeenAt: 5 }, { ...s, id: "c", current: true, lastSeenAt: 0 }];
  assert.deepEqual(sortSessions(list).map((x) => x.id), ["c", "b", "a"]);
});

test("the access history a day at a time, in the person's time zone, newest first", () => {
  const ev = (id: string, iso: string, change: Partial<AccessEvent> = {}): AccessEvent => ({ id, at: at(iso), kind: "SIGN_IN", what: id, ...change });
  const events = [
    ev("a", "2026-11-30T09:02:00-05:00"),
    ev("b", "2026-11-30T14:00:00-05:00", { attention: true }),
    // 11 pm in New York on the 29th is the 30th in UTC: still yesterday here.
    ev("c", "2026-11-29T23:00:00-05:00"),
    ev("d", "2026-11-24T10:00:00-05:00", { kind: "SIGN_IN_FAILED", until: at("2026-11-24T18:40:00-05:00"), count: 4 }),
    ev("e", "2025-12-01T10:00:00-05:00"),
  ];
  const days = historyByDay(events, now, ZONE);
  assert.deepEqual(days.map((d) => d.label), ["Today", "Yesterday", "Tuesday 24 November", "Monday 1 December 2025"]);
  assert.deepEqual(days[0].events.map((e) => e.id), ["b", "a"]);
  assert.equal(days[0].attention, 1);
  assert.equal(days[1].date, "2026-11-29");
  assert.equal(attentionCount(events), 1);
  const time = (ms: number) => new Intl.DateTimeFormat("en-US", { timeZone: ZONE, hour: "numeric", minute: "2-digit" }).format(ms);
  assert.equal(eventLine({ ...events[3], device: "Safari on iPhone", ip: "203.0.113.9" }, time), "10:00 AM – 6:40 PM · 4 times · Safari on iPhone · 203.0.113.9");
  assert.equal(eventLine({ ...events[0], newDevice: true }, time), "9:02 AM · A new device");
  assert.equal(eventLine({ ...events[0], device: "Firefox on Windows", newDevice: true }, time), "9:02 AM · Firefox on Windows (new)");
});

test("how far back the history goes, within what's kept", () => {
  assert.deepEqual(historySpans(400).map((s) => s.value), [7, 30, 90, 400]);
  assert.equal(historySpans(400).at(-1)!.label, "A year");
  assert.deepEqual(historySpans(30).map((s) => [s.value, s.label]), [[7, "7 days"], [30, "30 days"]]);
});

test("the automatic sign-out, in a sentence, with the admin's limit", () => {
  assert.equal(minutesText(15), "15 minutes");
  assert.equal(minutesText(60), "1 hour");
  assert.equal(minutesText(150), "2 hours 30 minutes");
  assert.equal(minutesText(1440), "1 day");
  assert.equal(minutesText(10_080), "1 week");
  const note = idleNote({ choice: "DAY_1", effectiveMinutes: 480, adminMaximum: "HOURS_8" }, IDLE_SIGN_OUT_LABELS);
  assert.equal(note.now, "A browser you haven't used for 8 hours is signed out. The phone app locks itself after that long in the background instead.");
  assert.equal(note.limit, "Your server's admin allows at most 8 hours, so longer choices aren't offered.");
  const off = idleNote({ choice: "OFF", effectiveMinutes: null }, IDLE_SIGN_OUT_LABELS);
  assert.equal(off.now, "A browser you haven't used for 30 days is still signed out.");
  assert.equal(off.limit, null);
});

test("plain HTTP, for admins: when it last came, and whether HTTPS only is ready", () => {
  assert.deepEqual(plainHttpLine({ lastAt: now - 2 * 3_600_000, fromHomeNetwork: true, watchingSince: now - 5 * 86_400_000, readyToTurnOn: false }, now, ZONE), {
    line: "Some requests reached this server over plain HTTP (last: 2 h ago, from a home-network address).", ready: false,
  });
  assert.match(plainHttpLine({ lastAt: now - 3_600_000, fromHomeNetwork: false, watchingSince: 0, readyToTurnOn: false }, now, ZONE)!.line, /from an outside address/);
  const quiet = plainHttpLine({ fromHomeNetwork: false, watchingSince: at("2026-11-28T12:00:00-05:00"), readyToTurnOn: true }, now, ZONE)!;
  assert.equal(quiet.line, "No requests have reached this server over plain HTTP since 28 November 2026.");
  assert.equal(quiet.ready, true);
  assert.equal(plainHttpLine(undefined, now, ZONE), null);
});

test("the first-run notice shows while the server says so, once", () => {
  assert.equal(showNotice({ showDisclaimer: true }, false), true);
  assert.equal(showNotice({ showDisclaimer: true }, true), false);
  assert.equal(showNotice({ showDisclaimer: false }, false), false);
  assert.equal(showNotice(null, false), false);
});
