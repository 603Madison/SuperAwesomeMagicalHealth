import type { Passkey, PasskeyList } from "./types";

/*
 * Passkeys (sign-in, Settings › Security › Passkeys), the parts that don't need React (npm test
 * covers them): whether this browser at this address can use them, the server's options (WebAuthn's
 * JSON, base64url) turned into what navigator.credentials takes, the authenticator's answer back
 * into JSON, what a refusal means in plain words, and each passkey's line. Type imports only, so
 * node can run it as it is.
 */

/** The sign-in page's button (PasskeyText.SIGN_IN). */
export const PASSKEY_SIGN_IN = "Sign in with a passkey";

/** Whether a refused password says to use the passkey instead (401, code "passkey_needed"). */
export function passkeyNeededOf(body: unknown): boolean {
  return !!body && typeof body === "object" && (body as { code?: unknown }).code === "passkey_needed";
}

/** base64url (no padding) → bytes. */
export function toBytes(text: string): Uint8Array<ArrayBuffer> {
  const b64 = text.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((text.length + 3) % 4);
  const raw = atob(b64);
  const bytes = new Uint8Array(new ArrayBuffer(raw.length));
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
  return bytes;
}

/** Bytes → base64url (no padding). */
export function toB64url(data: ArrayBuffer | ArrayBufferView): string {
  const bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
  let raw = "";
  for (let i = 0; i < bytes.length; i++) raw += String.fromCharCode(bytes[i]);
  return btoa(raw).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/** What the page knows about where it runs. */
export interface PasskeyPlace {
  /** HTTPS, or this machine itself. */
  secureContext: boolean;
  /** window.PublicKeyCredential exists. */
  webauthn: boolean;
  /** location.hostname. */
  hostname: string;
}

/** The page's place, read from the browser (never throws). */
export function passkeyPlace(): PasskeyPlace {
  const w = typeof window === "undefined" ? undefined : window;
  return {
    secureContext: !!w?.isSecureContext,
    webauthn: !!w && typeof w.PublicKeyCredential === "function" && !!w.navigator?.credentials,
    hostname: w?.location?.hostname ?? "",
  };
}

/**
 * Whether passkeys tied to [rpId] can be used here: a browser with WebAuthn, on HTTPS (or this
 * machine), at that host or one under it. Otherwise the browser would refuse, so nothing's offered.
 */
export function passkeysUsable(place: PasskeyPlace, rpId: string | null | undefined): boolean {
  if (!rpId || !place.secureContext || !place.webauthn) return false;
  const host = place.hostname.toLowerCase().replace(/\.$/, "");
  const rp = rpId.toLowerCase();
  return host === rp || host.endsWith(`.${rp}`);
}

/** Why passkeys can't be added from this browser, in plain words (null: they can). */
export function cantAddHere(place: PasskeyPlace, list: Pick<PasskeyList, "available" | "rpId" | "why">): string | null {
  if (!list.available) return list.why ?? "Passkeys aren't available for this account.";
  if (!place.webauthn) return "This browser can't use passkeys. Try an up-to-date Chrome, Edge, Firefox or Safari.";
  if (!place.secureContext) return "Passkeys need this page on HTTPS.";
  if (!passkeysUsable(place, list.rpId)) return `Passkeys work at ${list.rpId}. Open this page there to add one.`;
  return null;
}

type Json = Record<string, unknown>;

interface Descriptor {
  type: "public-key";
  id: string;
  transports?: string[];
}

const descriptors = (list: unknown): PublicKeyCredentialDescriptor[] | undefined =>
  Array.isArray(list)
    ? (list as Descriptor[]).map((d) => ({ type: "public-key" as const, id: toBytes(d.id), ...(d.transports ? { transports: d.transports as AuthenticatorTransport[] } : {}) }))
    : undefined;

/** The server's creation options (JSON) → navigator.credentials.create's publicKey. */
export function creationOptions(json: Json): PublicKeyCredentialCreationOptions {
  const user = json.user as { id: string; name: string; displayName: string };
  return {
    ...(json as object),
    challenge: toBytes(json.challenge as string),
    user: { ...user, id: toBytes(user.id) },
    excludeCredentials: descriptors(json.excludeCredentials) ?? [],
  } as unknown as PublicKeyCredentialCreationOptions;
}

/** The server's request options (JSON) → navigator.credentials.get's publicKey. */
export function requestOptions(json: Json): PublicKeyCredentialRequestOptions {
  const allow = descriptors(json.allowCredentials);
  const { allowCredentials: _drop, ...rest } = json;
  void _drop;
  return { ...(rest as object), challenge: toBytes(json.challenge as string), ...(allow ? { allowCredentials: allow } : {}) } as unknown as PublicKeyCredentialRequestOptions;
}

/** What a PublicKeyCredential's answer looks like here (the parts used). */
export interface AnswerLike {
  id: string;
  rawId: ArrayBuffer;
  type: string;
  authenticatorAttachment?: string | null;
  response: {
    clientDataJSON: ArrayBuffer;
    attestationObject?: ArrayBuffer;
    authenticatorData?: ArrayBuffer;
    signature?: ArrayBuffer;
    userHandle?: ArrayBuffer | null;
    getTransports?: () => string[];
  };
  getClientExtensionResults?: () => unknown;
}

/** The authenticator's answer as JSON for the server (what PublicKeyCredential.toJSON gives, where a browser has it). */
export function answerJson(credential: AnswerLike): Json {
  const r = credential.response;
  const response: Json = { clientDataJSON: toB64url(r.clientDataJSON) };
  if (r.attestationObject) {
    response.attestationObject = toB64url(r.attestationObject);
    const transports = r.getTransports?.();
    if (transports?.length) response.transports = transports;
  }
  if (r.authenticatorData) response.authenticatorData = toB64url(r.authenticatorData);
  if (r.signature) response.signature = toB64url(r.signature);
  if (r.userHandle && r.userHandle.byteLength > 0) response.userHandle = toB64url(r.userHandle);
  return {
    id: credential.id,
    rawId: toB64url(credential.rawId),
    type: credential.type,
    ...(credential.authenticatorAttachment ? { authenticatorAttachment: credential.authenticatorAttachment } : {}),
    response,
    clientExtensionResults: credential.getClientExtensionResults?.() ?? {},
  };
}

/**
 * What a refusal from the browser means: null when the person cancelled or it timed out (nothing
 * to say), else a short line. [adding]: making a passkey rather than using one.
 */
export function passkeyErrorText(e: unknown, adding: boolean): string | null {
  const name = e && typeof e === "object" && "name" in e ? String((e as { name: unknown }).name) : "";
  if (name === "AbortError" || name === "NotAllowedError") return null;
  if (name === "InvalidStateError") return adding ? "This device already has a passkey for your account here." : "That passkey can't be used here.";
  if (name === "SecurityError") return "This page's address doesn't match the server's, so the browser won't use a passkey here.";
  if (name === "NotSupportedError") return "This device can't make a passkey this server can use.";
  const message = e instanceof Error ? e.message : "";
  return message || (adding ? "The passkey couldn't be added. Try again." : "That passkey didn't work. Try again, or use your password.");
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

function dayParts(ms: number, zone?: string): { y: number; m: number; d: number } {
  const parts = new Intl.DateTimeFormat("en-US", { timeZone: zone, year: "numeric", month: "numeric", day: "numeric" }).formatToParts(new Date(ms));
  const n = (t: string) => Number(parts.find((p) => p.type === t)?.value);
  return { y: n("year"), m: n("month"), d: n("day") };
}

/** "today", "yesterday", "3 days ago", or "on 4 Nov" (its day in [zone]). */
export function whenText(ms: number, now: number, zone?: string): string {
  const a = dayParts(ms, zone);
  const b = dayParts(now, zone);
  const days = Math.round((Date.UTC(b.y, b.m - 1, b.d) - Date.UTC(a.y, a.m - 1, a.d)) / 86_400_000);
  if (days <= 0) return "today";
  if (days === 1) return "yesterday";
  if (days < 7) return `${days} days ago`;
  return `on ${a.d} ${MONTHS[a.m - 1]}${a.y === b.y ? "" : ` ${a.y}`}`;
}

/** What kind it is: synced by a password manager, kept on one device, or a security key. */
export function passkeyKind(p: Pick<Passkey, "synced" | "transports">): string {
  if (p.synced) return "Synced passkey";
  if (p.transports.length > 0 && !p.transports.some((t) => t === "internal" || t === "hybrid")) return "Security key";
  return "On one device";
}

/** One passkey's line: "Synced passkey · added on 4 Nov · used today" ("never used" until it is). */
export function passkeyLine(p: Passkey, now: number, zone?: string): string {
  return [passkeyKind(p), `added ${whenText(p.createdAt, now, zone)}`, p.lastUsedAt ? `used ${whenText(p.lastUsedAt, now, zone)}` : "not used yet"].join(" · ");
}

/** Whether "it's you" is still fresh for adding one (a minute's margin for the time it takes). */
export function stillConfirmed(list: Pick<PasskeyList, "confirmedUntil">, now: number): boolean {
  return (list.confirmedUntil ?? 0) > now + 60_000;
}

/** A name to suggest for a new passkey, from the browser: "Chrome on Android". */
export function suggestedName(userAgent: string): string {
  const browser = /Edg\//.test(userAgent) ? "Edge" : /Firefox\//.test(userAgent) ? "Firefox" : /Chrome\//.test(userAgent) ? "Chrome" : /Safari\//.test(userAgent) ? "Safari" : "Browser";
  const system = /Android/.test(userAgent) ? "Android" : /iPhone|iPad/.test(userAgent) ? "iPhone" : /Windows/.test(userAgent) ? "Windows"
    : /Mac OS/.test(userAgent) ? "Mac" : /CrOS/.test(userAgent) ? "ChromeOS" : /Linux/.test(userAgent) ? "Linux" : null;
  return system ? `${browser} on ${system}` : browser;
}
