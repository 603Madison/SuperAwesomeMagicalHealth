// Your own key (src/lib/ownKey.ts): a 423 read as locked, the recovery key typed any way the server
// takes, the groups typed back, the key as a file, the setting's lines, what waits for a device,
// each sign-in waiting for the key, what's sealed where, and a share's note (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  LOCKED_NOW_ID, LOCKED_SHARE_TEXT, LOCKED_TEXT, OWN_KEY_SECTION, SEALED_MODULES, awayNote, deviceLine, formatRecoveryKey, groupLabel, groupsMatch,
  groupsReady, kindName, lockHere, lockKindOf, lockKindOfMessage, lockedText, progressNote, progressPercent, recoveryGroups, recoveryKeyFile,
  recoveryKeyFileName, recoveryKeyReady, recoveryLine, requestIdOf, sealedArea, shareKeyNote, showSection, stateLine, tidyGroup, tidyRecoveryKey,
  waitingText,
} from "../src/lib/ownKey.ts";
import { SECURITY_SECTIONS } from "../src/lib/security.ts";
import { OWN_KEY_LOCKED, SENSITIVE } from "../src/lib/types.ts";

const ZONE = "America/New_York";
const KEY = "ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345-6789";

test("a 423 is locked: this sign-in's, or a viewer's without a key; anything else isn't", () => {
  assert.equal(lockKindOf(423, { error: "Locked", code: "locked" }), "locked");
  assert.equal(lockKindOf(423, { error: "…", code: "locked_share" }), "locked_share");
  assert.equal(lockKindOf(423, null), "locked");
  assert.equal(lockKindOf(403, { code: "locked" }), null);
  assert.equal(lockKindOf(500, null), null);
});

test("what a locked area says is the server's own text, and it's recognised again as a message", () => {
  assert.equal(LOCKED_TEXT, OWN_KEY_LOCKED);
  assert.equal(lockedText("locked"), LOCKED_TEXT);
  assert.equal(lockedText("locked_share"), LOCKED_SHARE_TEXT);
  assert.equal(lockKindOfMessage(LOCKED_TEXT), "locked");
  assert.equal(lockKindOfMessage(LOCKED_SHARE_TEXT), "locked_share");
  assert.equal(lockKindOfMessage("Can't reach the server"), null);
  assert.equal(lockKindOfMessage(null), null);
});

test("the recovery key is read as the server reads it: any case, spaces or dashes, O as 0, I and L as 1", () => {
  assert.equal(tidyRecoveryKey(" abcd efgh-jkmn "), "ABCDEFGHJKMN");
  assert.equal(tidyRecoveryKey("O0 Il1"), "00111");
  // U isn't in Crockford's alphabet, nor is anything else stray.
  assert.equal(tidyRecoveryKey("AU!B"), "AB");
  assert.equal(recoveryKeyReady(KEY), true);
  assert.equal(recoveryKeyReady(KEY.toLowerCase().replaceAll("-", " ")), true);
  assert.equal(recoveryKeyReady(KEY.slice(0, -1)), false);
});

test("its groups, and how it's shown", () => {
  assert.deepEqual(recoveryGroups(KEY), ["ABCD", "EFGH", "JKMN", "PQRS", "TVWX", "YZ01", "2345", "6789"]);
  assert.equal(formatRecoveryKey(KEY.replaceAll("-", "").toLowerCase()), KEY);
  assert.equal(formatRecoveryKey("abcdef"), "ABCD-EF");
  assert.equal(groupLabel(3), "Group 3");
});

test("typing back the groups asked for: ready once each has four, and checked against the key", () => {
  const setup = { recoveryKey: KEY, confirmGroups: [3, 7] };
  assert.equal(tidyGroup("jk-mn9"), "JKMN");
  assert.equal(groupsReady(["JKMN", "234"], setup), false);
  assert.equal(groupsReady(["jkmn", "2345"], setup), true);
  assert.equal(groupsMatch(setup, ["jkmn", "2345"]), true);
  assert.equal(groupsMatch(setup, ["JKMN", "6789"]), false);
  // In the order asked: swapped, they don't match.
  assert.equal(groupsMatch(setup, ["2345", "JKMN"]), false);
  assert.equal(groupsMatch({ recoveryKey: KEY, confirmGroups: [] }, []), false);
});

test("the recovery key as a file to keep", () => {
  const text = recoveryKeyFile(KEY.replaceAll("-", ""), "Health", "sam", new Date("2026-12-02T10:00:00Z"));
  assert.match(text, /^Health: recovery key for sam\n/);
  assert.match(text, /Made 2026-12-02\./);
  assert.ok(text.includes(`\n${KEY}\n`));
  assert.ok(!/HIPAA/.test(text));
  assert.equal(recoveryKeyFileName("My Health"), "My-Health-recovery-key.txt");
});

test("the setting's line: off, on since a day, or how far turning it on or off has got", () => {
  assert.equal(stateLine({ state: "OFF" }, ZONE), "Off");
  assert.equal(stateLine({ state: "ON", since: Date.parse("2026-11-04T15:00:00Z") }, ZONE), "On since 4 November 2026");
  assert.equal(stateLine({ state: "ON" }, ZONE), "On");
  assert.equal(stateLine({ state: "TURNING_ON", progress: { done: 40, total: 100 } }, ZONE), "Turning on: 40% done");
  assert.equal(stateLine({ state: "TURNING_ON", progress: { done: 0, total: 0 } }, ZONE), "Turning on");
  assert.equal(stateLine({ state: "TURNING_OFF", progress: { done: 999, total: 1000 } }, ZONE), "Turning off: 99% done");
  assert.equal(progressPercent({ done: 5, total: 4 }), 100);
  assert.equal(progressPercent(undefined), null);
  assert.ok(progressNote("TURNING_ON")?.includes("keep using the app"));
  assert.equal(progressNote("ON"), null);
  assert.equal(recoveryLine({ recoveryKeyAt: Date.parse("2026-11-04T15:00:00Z") }, ZONE), "Recovery key made 4 November 2026");
  assert.equal(recoveryLine({}, ZONE), null);
});

test("what runs while away waits for a device, said plainly", () => {
  assert.equal(awayNote(24), "Things that run while you're away wait for one of your devices. After you last use the app, they can go on for 24 hours.");
  assert.match(awayNote(1), /for an hour\.$/);
  assert.equal(waitingText({ waiting: [] }), null);
  assert.equal(waitingText({ waiting: ["Medical records and claims", "Reminders and the weekly digest"] }),
    "Waiting for one of your devices: Medical records and claims, reminders and the weekly digest. It goes on as soon as you open the app.");
});

test("the section shows for an account that can turn it on, or one that has it on", () => {
  assert.equal(showSection({ available: true, state: "OFF" }), true);
  assert.equal(showSection({ available: false, state: "OFF" }), false);
  assert.equal(showSection({ available: false, state: "ON" }), true);
  assert.ok((SECURITY_SECTIONS as readonly string[]).includes(OWN_KEY_SECTION));
});

test("a sign-in waiting for the key, in a line", () => {
  assert.equal(kindName("WEB"), "A browser");
  assert.equal(kindName("APP"), "The Android app");
  assert.equal(deviceLine({ kind: "WEB", device: "Firefox on Windows", ip: "203.0.113.9", agent: "Firefox on Windows" }, "5 min ago"), "A browser · asked 5 min ago · from 203.0.113.9");
  assert.equal(deviceLine({ kind: "APP", device: "Pixel 9", agent: "The Android app" }, "just now"), "The Android app · asked just now");
  assert.equal(deviceLine({ kind: "MCP", device: "Claude", agent: "Claude Desktop on Mac" }, "1 h ago"), "An AI connector link · asked 1 h ago · Claude Desktop on Mac");
  assert.equal(requestIdOf("key-request:s42"), "s42");
  assert.equal(requestIdOf("key-request:"), null);
  assert.equal(requestIdOf(LOCKED_NOW_ID), null);
});

test("what's sealed: the sensitive features, meditation sessions and claims", () => {
  assert.deepEqual([...SEALED_MODULES], SENSITIVE);
  assert.equal(sealedArea({ id: "MEDICATIONS", module: "MEDICATIONS" }), true);
  assert.equal(sealedArea({ id: "MEDITATION" }), true);
  assert.equal(sealedArea({ id: "CLAIMS" }), true);
  assert.equal(sealedArea({ id: "FOOD", module: "NUTRITION" }), false);
  assert.equal(sealedArea({ id: "HABITS", module: "HABITS" }), false);
});

test("whether it's locked here: a viewer by the share, otherwise this sign-in", () => {
  assert.equal(lockHere(true, null), "locked");
  assert.equal(lockHere(false, null), null);
  assert.equal(lockHere(true, { sealedShared: true }), null);
  assert.equal(lockHere(false, { sealedShared: false }), "locked_share");
  assert.equal(lockHere(false, {}), null);
});

test("a share's note about the owner's key shows only while their locked parts don't reach the viewer", () => {
  assert.equal(shareKeyNote({ sealedShared: false, keyNote: "Sam locked their data…" }), "Sam locked their data…");
  assert.equal(shareKeyNote({ sealedShared: true, keyNote: "x" }), null);
  assert.equal(shareKeyNote({}), null);
});
