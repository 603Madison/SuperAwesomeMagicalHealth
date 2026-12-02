// Passkeys (src/lib/passkeys.ts): where they can be used, the options and answers in and out of
// WebAuthn's JSON, refusals in plain words, and each passkey's line (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  answerJson, cantAddHere, creationOptions, passkeyErrorText, passkeyKind, passkeyLine, passkeyNeededOf, passkeysUsable, requestOptions, stillConfirmed,
  suggestedName, toB64url, toBytes, whenText,
} from "../src/lib/passkeys.ts";

const zone = "America/New_York";
const now = Date.UTC(2026, 11, 2, 17, 0);
const place = { secureContext: true, webauthn: true, hostname: "health.example.com" };

test("base64url both ways, without padding", () => {
  const bytes = new Uint8Array([0, 1, 2, 250, 251, 252, 253, 254, 255]);
  const text = toB64url(bytes);
  assert.equal(text, "AAEC-vv8_f7_");
  assert.deepEqual([...toBytes(text)], [...bytes]);
  assert.deepEqual([...toBytes("AQ")], [1]);
  assert.equal(toB64url(new Uint8Array([1, 2, 3]).buffer), "AQID");
});

test("offered only where the browser can use them for this server", () => {
  assert.equal(passkeysUsable(place, "health.example.com"), true);
  assert.equal(passkeysUsable({ ...place, hostname: "HEALTH.example.com." }, "health.example.com"), true);
  // A host under the RP ID works; another host, an IP address or plain HTTP don't.
  assert.equal(passkeysUsable({ ...place, hostname: "a.health.example.com" }, "health.example.com"), true);
  assert.equal(passkeysUsable({ ...place, hostname: "192.168.1.20" }, "health.example.com"), false);
  assert.equal(passkeysUsable({ ...place, hostname: "evilhealth.example.com" }, "health.example.com"), false);
  assert.equal(passkeysUsable({ ...place, secureContext: false }, "health.example.com"), false);
  // No WebAuthn in this browser, or the server offers none.
  assert.equal(passkeysUsable({ ...place, webauthn: false }, "health.example.com"), false);
  assert.equal(passkeysUsable(place, null), false);
  assert.equal(passkeysUsable(place, undefined), false);
});

test("why one can't be added here, in plain words", () => {
  const list = { available: true, rpId: "health.example.com", why: null };
  assert.equal(cantAddHere(place, list), null);
  assert.match(cantAddHere({ ...place, webauthn: false }, list)!, /can't use passkeys/);
  assert.match(cantAddHere({ ...place, secureContext: false }, list)!, /HTTPS/);
  assert.equal(cantAddHere({ ...place, hostname: "10.0.0.2" }, list), "Passkeys work at health.example.com. Open this page there to add one.");
  assert.equal(cantAddHere(place, { available: false, rpId: null, why: "SSO says" }), "SSO says");
});

test("the server's options become what navigator.credentials takes", () => {
  const created = creationOptions({
    rp: { id: "health.example.com", name: "Health" },
    user: { id: "AQID", name: "maddie", displayName: "Maddie" },
    challenge: "BAUG",
    pubKeyCredParams: [{ type: "public-key", alg: -7 }],
    excludeCredentials: [{ type: "public-key", id: "Bwg", transports: ["internal"] }],
    authenticatorSelection: { residentKey: "required", userVerification: "required" },
  });
  assert.deepEqual([...(created.challenge as Uint8Array)], [4, 5, 6]);
  assert.deepEqual([...(created.user.id as Uint8Array)], [1, 2, 3]);
  assert.equal(created.user.name, "maddie");
  assert.deepEqual([...(created.excludeCredentials![0].id as Uint8Array)], [7, 8]);
  assert.deepEqual(created.excludeCredentials![0].transports, ["internal"]);
  assert.equal(created.rp.id, "health.example.com");

  const anyone = requestOptions({ challenge: "BAUG", rpId: "health.example.com", userVerification: "required" });
  assert.equal("allowCredentials" in anyone, false);
  assert.equal(anyone.userVerification, "required");
  const named = requestOptions({ challenge: "BAUG", allowCredentials: [{ type: "public-key", id: "Bwg" }] });
  assert.deepEqual([...(named.allowCredentials![0].id as Uint8Array)], [7, 8]);
});

test("the authenticator's answer goes back as JSON", () => {
  const buf = (...b: number[]) => new Uint8Array(b).buffer;
  const made = answerJson({
    id: "Bwg", rawId: buf(7, 8), type: "public-key", authenticatorAttachment: "platform",
    response: { clientDataJSON: buf(1), attestationObject: buf(2), getTransports: () => ["hybrid", "internal"] },
    getClientExtensionResults: () => ({}),
  });
  assert.deepEqual(made, {
    id: "Bwg", rawId: "Bwg", type: "public-key", authenticatorAttachment: "platform",
    response: { clientDataJSON: "AQ", attestationObject: "Ag", transports: ["hybrid", "internal"] }, clientExtensionResults: {},
  });
  const used = answerJson({
    id: "Bwg", rawId: buf(7, 8), type: "public-key",
    response: { clientDataJSON: buf(1), authenticatorData: buf(3), signature: buf(4), userHandle: buf(5) },
  });
  assert.deepEqual(used.response, { clientDataJSON: "AQ", authenticatorData: "Aw", signature: "BA", userHandle: "BQ" });
  // An empty user handle isn't sent.
  const noHandle = answerJson({ id: "x", rawId: buf(1), type: "public-key", response: { clientDataJSON: buf(1), userHandle: buf() } });
  assert.equal("userHandle" in (noHandle.response as object), false);
});

test("a cancelled prompt says nothing; other refusals say what happened", () => {
  assert.equal(passkeyErrorText({ name: "NotAllowedError" }, false), null);
  assert.equal(passkeyErrorText({ name: "AbortError" }, true), null);
  assert.equal(passkeyErrorText({ name: "InvalidStateError" }, true), "This device already has a passkey for your account here.");
  assert.match(passkeyErrorText({ name: "SecurityError" }, false)!, /address doesn't match/);
  assert.equal(passkeyErrorText(new Error("Boom"), false), "Boom");
  assert.match(passkeyErrorText({}, false)!, /didn't work/);
  assert.equal(passkeyNeededOf({ error: "x", code: "passkey_needed" }), true);
  assert.equal(passkeyNeededOf({ error: "x" }), false);
  assert.equal(passkeyNeededOf(null), false);
});

test("each passkey's line", () => {
  const passkey = { id: "1", name: "Pixel", createdAt: now - 10 * 86_400_000, transports: ["hybrid", "internal"], synced: true };
  assert.equal(passkeyLine(passkey, now, zone), "Synced passkey · added on 22 Nov · not used yet");
  assert.equal(passkeyLine({ ...passkey, lastUsedAt: now - 3_600_000 }, now, zone), "Synced passkey · added on 22 Nov · used today");
  assert.equal(passkeyKind({ synced: false, transports: ["usb", "nfc"] }), "Security key");
  assert.equal(passkeyKind({ synced: false, transports: ["internal"] }), "On one device");
  assert.equal(passkeyKind({ synced: false, transports: [] }), "On one device");
  assert.equal(whenText(now - 86_400_000, now, zone), "yesterday");
  assert.equal(whenText(now - 3 * 86_400_000, now, zone), "3 days ago");
  assert.equal(whenText(Date.UTC(2025, 5, 1, 12), now, zone), "on 1 Jun 2025");
});

test("confirming lasts a while; a name is suggested from the browser", () => {
  assert.equal(stillConfirmed({ confirmedUntil: now + 5 * 60_000 }, now), true);
  assert.equal(stillConfirmed({ confirmedUntil: now + 30_000 }, now), false);
  assert.equal(stillConfirmed({ confirmedUntil: null }, now), false);
  assert.equal(suggestedName("Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 Chrome/140.0 Mobile Safari/537.36"), "Chrome on Android");
  assert.equal(suggestedName("Mozilla/5.0 (Macintosh; Intel Mac OS X 15_0) AppleWebKit/605.1.15 Version/18.0 Safari/605.1.15"), "Safari on Mac");
  assert.equal(suggestedName("Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"), "Firefox on Windows");
  assert.equal(suggestedName("curl/8"), "Browser");
});
