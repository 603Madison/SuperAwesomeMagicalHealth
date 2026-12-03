// A video visit's link on an appointment (src/lib/videoLink.ts): https only, picked out of a pasted
// invitation, where it goes, and when Join shows (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { JOIN_FROM_MINUTES, MAX_LENGTH, cleanLink, findLink, joinable, linkHost, linkNote, pickLink } from "../src/lib/videoLink.ts";

const LINK = "https://zoom.us/j/81234567890?pwd=SecretPass123";

test("only https links to a real host are kept, trimmed", () => {
  assert.equal(cleanLink(`  ${LINK}\n`), LINK);
  assert.equal(cleanLink("HTTPS://meet.google.com/abc-defg-hij"), "https://meet.google.com/abc-defg-hij");
  for (const bad of [
    "http://zoom.us/j/1", "javascript:alert(1)", "data:text/html,hi", "zoom.us/j/1", "ftp://zoom.us/j/1", "https://", "https://localhost/x",
    "https://zoom.us@elsewhere.example/j/1", "https://zoom us/j/1", `${LINK} and more`, "https://zoom.us/<script>", "not a link", "",
    "https://[::1]/x", "https://zoom.us\\@evil.example", `https://${"a".repeat(MAX_LENGTH)}.com`, null, undefined,
  ]) assert.equal(cleanLink(bad), null, String(bad));
});

test("where it goes, as a person reads it", () => {
  assert.equal(linkHost(LINK), "zoom.us");
  assert.equal(linkHost("https://www.Meet.Google.com/abc"), "meet.google.com");
  assert.equal(linkHost("http://zoom.us/j/1"), null);
});

test("a pasted invitation gives up its link, and the form says so", () => {
  const invite = `Dr Patel is inviting you to a scheduled Zoom meeting.\nJoin Zoom Meeting\n${LINK}.\nMeeting ID: 812 3456 7890`;
  assert.equal(findLink(invite), LINK);
  assert.deepEqual(pickLink(invite), { text: LINK, picked: true });
  assert.equal(findLink("Your visit (https://doxy.me/drpatel), see you then"), "https://doxy.me/drpatel");
  // A link on its own, one still being typed, or no link at all: left as it is.
  assert.deepEqual(pickLink(LINK), { text: LINK, picked: false });
  assert.deepEqual(pickLink("https://zo"), { text: "https://zo", picked: false });
  assert.deepEqual(pickLink("Riverside"), { text: "Riverside", picked: false });
  // Only https.
  assert.equal(findLink("Join at http://zoom.us/j/1 please"), null);
});

test("the form says where it goes, or what's wrong", () => {
  assert.equal(linkNote(""), null);
  assert.deepEqual(linkNote(LINK), { ok: true, note: "Opens zoom.us" });
  assert.equal(linkNote("http://zoom.us/j/1")?.ok, false);
  assert.match(linkNote("http://zoom.us/j/1")!.note, /https:\/\//);
  assert.equal(linkNote("https://zoom")?.ok, false);
});

test("Join shows until it's over, and in Right now from 15 minutes before", () => {
  const at = Date.UTC(2026, 2, 20, 16);
  const a = { at, durationMinutes: 30, videoLink: LINK };
  const min = 60_000;
  assert.equal(joinable(a, at - 3 * 24 * 60 * min), true);
  assert.equal(joinable(a, at - 16 * min, JOIN_FROM_MINUTES), false);
  assert.equal(joinable(a, at - 15 * min, JOIN_FROM_MINUTES), true);
  assert.equal(joinable(a, at + 29 * min), true);
  assert.equal(joinable(a, at + 30 * min), false);
  assert.equal(joinable({ at, videoLink: LINK }, at + 59 * min), true);
  assert.equal(joinable({ at, durationMinutes: 30 }, at), false);
  assert.equal(joinable({ at, durationMinutes: 30, videoLink: "http://zoom.us/j/1" }, at), false);
});
