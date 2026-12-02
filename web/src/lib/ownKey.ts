import type { KeyDeviceRequest, OwnKeyProgress, OwnKeySetup, OwnKeyState, OwnKeyStatus, SessionKind, Share } from "./types";

/*
 * Your own key (Settings › Security, docs/API.md "Your own key"), the parts that don't need
 * React (npm test covers them): reading a 423 as "locked", the recovery key typed in any way the
 * server takes, the groups to type back, the key as a file, the setting's lines, progress, the
 * background work that waits, and each sign-in waiting for the key. Type imports only, so node can
 * run it as it is.
 */

/** Security's section for it (web.security): saved with the person's arrangement, so never rename it. */
export const OWN_KEY_SECTION = "own-key";

/** Why a sealed area didn't load: this sign-in lacks the key ("locked"), or a viewer has no key of their own ("locked_share"). */
export type LockKind = "locked" | "locked_share";

/** OwnKeyText.LOCKED (types.ts' OWN_KEY_LOCKED): what a sealed area shows while this sign-in waits for the key. */
export const LOCKED_TEXT = "Locked: approve from your phone or enter your recovery key";
/** OwnKeyText.LOCKED_SHARE: what a viewer sees in place of an owner's locked parts. */
export const LOCKED_SHARE_TEXT = "This is locked with their own key. Once you turn on your own key (Security), it follows the next time they open the app.";
/** Saving (or exporting) something sealed while locked: said in a toast. */
export const LOCKED_SAVE_TEXT = "This needs your key, and this device is still waiting for it: approve it from your phone or enter your recovery key.";

/** The kind of lock a server answer means: 423 with ErrorBody.code; a 423 without a code is this sign-in's. Null for anything else. */
export function lockKindOf(status: number, body: unknown): LockKind | null {
  if (status !== 423) return null;
  const code = body && typeof body === "object" && "code" in body ? (body as { code?: unknown }).code : undefined;
  return code === "locked_share" ? "locked_share" : "locked";
}

/** What to show for [kind]. */
export const lockedText = (kind: LockKind): string => (kind === "locked_share" ? LOCKED_SHARE_TEXT : LOCKED_TEXT);

/** The lock a message stands for (an error's text passed along as a string), or null. */
export function lockKindOfMessage(message: string | null | undefined): LockKind | null {
  if (message === LOCKED_TEXT) return "locked";
  if (message === LOCKED_SHARE_TEXT) return "locked_share";
  return null;
}

// ---- The recovery key ----

/** Eight groups of four: 32 Crockford base32 characters, 160 bits. */
export const RECOVERY_GROUPS = 8;
export const GROUP_LENGTH = 4;
const ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

/** The recovery key as the server reads it: any case, no spaces or dashes, O as 0 and I or L as 1; anything else left out. */
export function tidyRecoveryKey(input: string): string {
  let out = "";
  for (const raw of input.toUpperCase()) {
    const c = raw === "O" ? "0" : raw === "I" || raw === "L" ? "1" : raw;
    if (ALPHABET.includes(c)) out += c;
  }
  return out;
}

/** Its groups ("ABCD", "EFGH", …), from however it was typed. */
export function recoveryGroups(key: string): string[] {
  const tidy = tidyRecoveryKey(key);
  const groups: string[] = [];
  for (let i = 0; i < tidy.length; i += GROUP_LENGTH) groups.push(tidy.slice(i, i + GROUP_LENGTH));
  return groups;
}

/** As it's shown and typed: "ABCD-EFGH-…" (a part-typed key as far as it goes). */
export const formatRecoveryKey = (key: string): string => recoveryGroups(key).join("-");

/** Whether a typed recovery key is whole (32 characters, once tidied). */
export const recoveryKeyReady = (input: string): boolean => tidyRecoveryKey(input).length === RECOVERY_GROUPS * GROUP_LENGTH;

/** One group typed back, tidied and cut to four. */
export const tidyGroup = (input: string): string => tidyRecoveryKey(input).slice(0, GROUP_LENGTH);

/** "Group 3": the group the person is asked to type back. */
export const groupLabel = (n: number): string => `Group ${n}`;

/** Whether every group asked for is typed in full. */
export const groupsReady = (typed: string[], setup: Pick<OwnKeySetup, "confirmGroups">): boolean =>
  setup.confirmGroups.length > 0 && setup.confirmGroups.every((_, i) => tidyGroup(typed[i] ?? "").length === GROUP_LENGTH);

/** Whether the groups typed back are the ones shown (the server checks too; this saves a round trip for a slip). */
export function groupsMatch(setup: Pick<OwnKeySetup, "recoveryKey" | "confirmGroups">, typed: string[]): boolean {
  const groups = recoveryGroups(setup.recoveryKey);
  return setup.confirmGroups.length > 0 && setup.confirmGroups.every((n, i) => groups[n - 1] === tidyGroup(typed[i] ?? ""));
}

/** The recovery key as a .txt file to keep. */
export function recoveryKeyFile(key: string, server: string, account: string, made: Date): string {
  return [
    `${server}: recovery key for ${account}`,
    `Made ${made.toISOString().slice(0, 10)}. It opens your data on a new device if none of yours is at hand.`,
    "Keep it somewhere safe and apart from your devices. Nobody else can recover your data without it, not even an admin.",
    "",
    formatRecoveryKey(key),
    "",
  ].join("\n");
}

/** The file's name: "Health-recovery-key.txt". */
export const recoveryKeyFileName = (server: string): string => `${server.replace(/[^\w.-]+/g, "-")}-recovery-key.txt`;

// ---- The setting ----

const MONTHS = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];

/** "4 November 2026", in [zone]. */
export function longDay(ms: number, zone?: string): string {
  const [y, m, d] = new Intl.DateTimeFormat("en-CA", { timeZone: zone, year: "numeric", month: "2-digit", day: "2-digit" }).format(ms).split("-").map(Number);
  return `${d} ${MONTHS[m - 1]} ${y}`;
}

/** How far turning it on or off has got, 0–100 (null before anything's counted). */
export function progressPercent(p: OwnKeyProgress | null | undefined): number | null {
  if (!p || p.total <= 0) return null;
  return Math.max(0, Math.min(100, Math.floor((p.done / p.total) * 100)));
}

/** The setting's one line: "Off", "On since 4 November 2026", "Turning on: 40% done", "Turning off". */
export function stateLine(status: Pick<OwnKeyStatus, "state" | "since" | "progress">, zone?: string): string {
  const pct = progressPercent(status.progress);
  switch (status.state) {
    case "OFF": return "Off";
    case "ON": return status.since ? `On since ${longDay(status.since, zone)}` : "On";
    case "TURNING_ON": return pct == null ? "Turning on" : `Turning on: ${pct}% done`;
    case "TURNING_OFF": return pct == null ? "Turning off" : `Turning off: ${pct}% done`;
  }
}

/** Under the line: what's happening while it turns on or off. */
export function progressNote(state: OwnKeyState): string | null {
  if (state === "TURNING_ON") return "Your data is being locked with your key, a little at a time. You can keep using the app.";
  if (state === "TURNING_OFF") return "Your data is going back to the server's key, a little at a time. You can keep using the app.";
  return null;
}

/** When the recovery key was made: "Recovery key made 4 November 2026". */
export const recoveryLine = (status: Pick<OwnKeyStatus, "recoveryKeyAt">, zone?: string): string | null =>
  status.recoveryKeyAt ? `Recovery key made ${longDay(status.recoveryKeyAt, zone)}` : null;

/** What runs while the person is away, said once with the setting. */
export function awayNote(cacheHours: number): string {
  const hours = cacheHours === 1 ? "an hour" : `${cacheHours} hours`;
  return `Things that run while you're away wait for one of your devices. After you last use the app, they can go on for ${hours}.`;
}

/** The work waiting now: "Waiting for one of your devices: Medical records and claims, reminders and the weekly digest." Null when nothing waits. */
export function waitingText(status: Pick<OwnKeyStatus, "waiting">): string | null {
  const w = status.waiting.map((s) => s.trim()).filter((s) => s.length > 0).map((s, i) => (i === 0 ? s : s.charAt(0).toLowerCase() + s.slice(1)));
  if (w.length === 0) return null;
  return `Waiting for one of your devices: ${w.join(", ")}. It goes on as soon as you open the app.`;
}

/** Whether to show the section at all: on, on its way, or an account that can turn it on. */
export const showSection = (status: Pick<OwnKeyStatus, "available" | "state">): boolean => status.available || status.state !== "OFF";

// ---- Sign-ins waiting for the key ----

const KIND_NAMES: Record<SessionKind, string> = {
  WEB: "A browser", APP: "The Android app", UPLOAD: "An upload key", MCP: "An AI connector link", MCP_WRITE: "An AI connector link",
  MCP_ALL: "An AI connector link", INTEGRATION: "Home Assistant", WATCH: "A watch key",
};

/** What's asking, by kind: "A browser", "The Android app". */
export const kindName = (kind: SessionKind): string => KIND_NAMES[kind] ?? "A sign-in";

/**
 * The waiting sign-in's line under its name: "A browser · asked 5 min ago · from 203.0.113.9", with
 * the browser or app that asked when it says more than the name and kind do ([asked] is "5 min ago").
 */
export function deviceLine(d: Pick<KeyDeviceRequest, "kind" | "ip" | "agent" | "device">, asked: string): string {
  const kind = kindName(d.kind);
  const agent = d.agent && d.agent !== d.device && d.agent !== kind ? d.agent : null;
  return [kind, `asked ${asked}`, d.ip && `from ${d.ip}`, agent].filter(Boolean).join(" · ");
}

/** The Right now item's request id ("key-request:<id>"), if it's one. */
export const requestIdOf = (itemId: string): string | null => (itemId.startsWith("key-request:") ? itemId.slice("key-request:".length) || null : null);

/** Right now's own "This device is waiting for your key": the banner says it already. */
export const LOCKED_NOW_ID = "key-locked";

// ---- What's locked where ----

/** The features whose entries are sealed per person (types.ts' SENSITIVE): what an own key locks. */
export const SEALED_MODULES = ["MIND", "CYCLE", "CONTINENCE", "MEDICATIONS", "SYMPTOMS", "HORMONES", "APPOINTMENTS", "NEURO", "TRANSITION", "PHOTOS"] as const;

/** Whether a Care area is sealed: a sensitive feature's, meditation sessions, or claims. */
export const sealedArea = (a: { id: string; module?: string }): boolean =>
  a.id === "MEDITATION" || a.id === "CLAIMS" || (!!a.module && (SEALED_MODULES as readonly string[]).includes(a.module));

/**
 * Whether sealed things are locked on this screen: while viewing a share, when the owner's locked
 * parts don't reach this viewer; otherwise when this sign-in is waiting for the person's key.
 */
export function lockHere(locked: boolean, viewing: Pick<Share, "sealedShared"> | null | undefined): LockKind | null {
  if (viewing) return viewing.sealedShared === false ? "locked_share" : null;
  return locked ? "locked" : null;
}

// ---- Shares ----

/** What to say with a share about the owner's key: its note while the locked parts don't reach the viewer. */
export const shareKeyNote = (s: Pick<Share, "keyNote" | "sealedShared">): string | null => (s.sealedShared === false && s.keyNote ? s.keyNote : null);
