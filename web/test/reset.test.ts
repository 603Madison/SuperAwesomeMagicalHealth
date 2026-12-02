// Password resets (src/lib/reset.ts): the token from the page's address, and what the person and
// Admin › People are told (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { RESET_SHOWN_MS, newPasswordProblem, notSetUp, pendingText, resetStateLine, resetText, resetToken, resettable } from "../src/lib/reset.ts";

const zone = "America/New_York";
const at = Date.UTC(2026, 11, 2, 17, 0);

test("the token comes from after the #, and only a plausible one", () => {
  const token = "a".repeat(43);
  assert.equal(resetToken(`#${token}`), token);
  assert.equal(resetToken(token), token);
  assert.equal(resetToken(""), null);
  assert.equal(resetToken("#short"), null);
  assert.equal(resetToken("#<script>alert(1)</script>aaaaaaaaaaaaaaaaaaaa"), null);
});

test("the person is told their password was reset, for 90 days", () => {
  assert.equal(resetText({ passwordResetAt: at }, at + 1000, zone), "Your password was reset on December 2, 2026.");
  assert.notEqual(resetText({ passwordResetAt: at }, at + RESET_SHOWN_MS, zone), null);
  assert.equal(resetText({ passwordResetAt: at }, at + RESET_SHOWN_MS + 1, zone), null);
  assert.equal(resetText({}, at, zone), null);
});

test("a reset still to use says until when, and that nothing's changed yet", () => {
  const text = pendingText({ startedAt: at, expiresAt: at + 86_400_000, emailed: true }, zone);
  assert.match(text, /^An admin started a password reset for you on December 2, 2026, and the link was emailed to you\./);
  assert.match(text, /until Dec 3, 12:00 PM/);
  assert.match(text, /stays as it is/);
});

test("admins see where a reset stands, never the link", () => {
  const started = { state: "STARTED" as const, startedAt: at, expiresAt: at + 86_400_000 };
  assert.equal(resetStateLine(started, at, zone), "Reset started · works until Dec 3, 12:00 PM");
  assert.equal(resetStateLine(started, at + 86_400_000, zone), "Reset link ran out");
  assert.equal(resetStateLine({ ...started, state: "COMPLETED", completedAt: at + 60_000 }, at, zone), "Reset done December 2, 2026");
  assert.equal(resetStateLine({ ...started, state: "EXPIRED" }, at + 2 * 86_400_000, zone), "Reset link ran out, unused");
  assert.equal(resetStateLine({ ...started, state: "EXPIRED" }, at + 30 * 86_400_000, zone), null);
  assert.equal(resetStateLine(undefined, at, zone), null);
});

test("a new account's set-up link says so, and one that ran out stays said", () => {
  const setUp = { state: "STARTED" as const, startedAt: at, expiresAt: at + 3 * 86_400_000, purpose: "SET_UP" as const };
  assert.equal(resetStateLine(setUp, at, zone), "Set-up link made · works until Dec 5, 12:00 PM");
  assert.equal(resetStateLine({ ...setUp, state: "COMPLETED", completedAt: at }, at, zone), "Set up December 2, 2026");
  assert.equal(resetStateLine({ ...setUp, state: "EXPIRED" }, at + 60 * 86_400_000, zone), "Set-up link ran out, unused");
});

test("single sign-on accounts reset their password there", () => {
  assert.equal(resettable({ oidc: true, hasPassword: false }), false);
  assert.equal(resettable({ oidc: false, hasPassword: true }), true);
  assert.equal(resettable({ oidc: true, hasPassword: true }), true);
  assert.equal(resettable({ oidc: false, hasPassword: false }), true);
  assert.equal(notSetUp({ oidc: false, hasPassword: false }), true);
  assert.equal(notSetUp({ oidc: true, hasPassword: false }), false);
  assert.equal(notSetUp({ oidc: false, hasPassword: true }), false);
});

test("the new password, twice", () => {
  assert.equal(newPasswordProblem("short", "short"), "At least 8 characters.");
  assert.equal(newPasswordProblem("long-enough", ""), "Type it again to be sure.");
  assert.equal(newPasswordProblem("long-enough", "long-enougH"), "The two passwords aren't the same.");
  assert.equal(newPasswordProblem("long-enough", "long-enough"), null);
});
