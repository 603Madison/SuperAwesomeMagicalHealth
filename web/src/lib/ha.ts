import type { ErrorBody, HA_TEXT, HaConflict, HaCopyProgress, HaInfo, HaReconcileReport, HaRole, HaState, HaStatus } from "./types";

/*
 * High availability (docs/API.md, "High availability"), the parts that don't need React (npm test
 * covers them): the term every request sends back, a standby's 409, the standby banner's link, and
 * the words for Admin › Server › High availability. Nothing here is anyone's data. Type imports
 * only, so node can run it as it is.
 */

// The server's words (HA_TEXT in types.ts): typed as its values, so they can't drift apart.
const STANDBY_TEXT: (typeof HA_TEXT)["STANDBY"] = "This is the standby server: it shows everything, but changes are made on the main.";
const HANDING_OVER_TEXT: (typeof HA_TEXT)["HANDING_OVER"] = "This server is handing over to the other one: try again in a moment.";

/** Paired servers say their role and term on every /api answer; the apps send back the highest term they've seen. */
export const TERM_HEADER = "X-SAMH-Term";
export const ROLE_HEADER = "X-SAMH-Role";

// ---------------------------------------------------------------- The term, on every request

/** The higher of [known] and the term in a header ([header] null, empty or not a whole number: [known]). */
export function higherTerm(known: number, header: string | null | undefined): number {
  if (header == null) return known;
  const t = header.trim();
  if (!/^\d{1,15}$/.test(t)) return known;
  return Math.max(known, Number(t));
}

const TERM_KEY = "samh.ha.term";
let term = 0;
let termLoaded = false;

function storage(): Storage | null {
  try {
    return typeof localStorage === "undefined" ? null : localStorage;
  } catch {
    return null;
  }
}

/** The highest term this browser has heard of (kept across reloads where the browser lets it), 0 for none. */
export function knownTerm(): number {
  if (!termLoaded) {
    termLoaded = true;
    try { term = higherTerm(term, storage()?.getItem(TERM_KEY)); } catch { /* private window: this page only */ }
  }
  return term;
}

/** Keeps a higher term from an answer's X-SAMH-Term. */
export function hearTerm(header: string | null | undefined): void {
  const before = knownTerm();
  const next = higherTerm(before, header);
  if (next === before) return;
  term = next;
  try { storage()?.setItem(TERM_KEY, String(next)); } catch { /* kept for this page only */ }
}

/** The header every request carries once a term is known (an old main that hears a higher one checks and steps down). */
export function termHeaders(): Record<string, string> {
  const t = knownTerm();
  return t > 0 ? { [TERM_HEADER]: String(t) } : {};
}

/** Only for tests: forgets the term. */
export function forgetTerm(): void {
  term = 0;
  termLoaded = true;
}

// ---------------------------------------------------------------- A standby's 409

/** A server's address from the server, if it's a plain http(s) one, without a trailing slash; else null. */
export function serverUrl(url: string | null | undefined): string | null {
  if (!url) return null;
  try {
    const u = new URL(url.trim());
    if (u.protocol !== "https:" && u.protocol !== "http:") return null;
    if (u.username || u.password) return null;
    return `${u.origin}${u.pathname.replace(/\/+$/, "")}`;
  } catch {
    return null;
  }
}

/** A 409 with code "standby": changes go to the main (or, while a main hands over, wait a moment). */
export interface Standby {
  message: string;
  /** The main's address, when it's a usable one. */
  main: string | null;
  /** A main handing over: try again in a moment (no other server to go to yet). */
  handingOver: boolean;
}

/** Whether an answer is a standby's refusal, and what it said. */
export function standbyOf(status: number, body: unknown): Standby | null {
  if (status !== 409 || !body || typeof body !== "object") return null;
  const b = body as Partial<ErrorBody>;
  if (b.code !== "standby") return null;
  const handingOver = b.error === HANDING_OVER_TEXT;
  return {
    message: typeof b.error === "string" && b.error ? b.error : STANDBY_TEXT,
    main: handingOver ? null : serverUrl(b.main),
    handingOver,
  };
}

/** The same page on the main: [main] with this page's path, query and hash. Null without a usable address. */
export function mainLink(main: string | null | undefined, here: { pathname: string; search?: string; hash?: string }): string | null {
  const base = serverUrl(main);
  if (!base) return null;
  const path = here.pathname.startsWith("/") ? here.pathname : `/${here.pathname}`;
  return `${base}${path}${here.search ?? ""}${here.hash ?? ""}`;
}

/** Whether the standby banner shows: on a standby (changes refused here). */
export function showsStandbyBanner(info: HaInfo | null | undefined): boolean {
  return !!info && info.readOnly && info.role !== "ALONE";
}

/** Whether a role an answer said means /api/ha should be asked again ([known]: what it said last; null before it's loaded). */
export function roleChanged(known: HaRole | null | undefined, header: string | null | undefined): boolean {
  if (known == null) return false;
  const now = header ?? "ALONE";
  return now !== known;
}

// ---------------------------------------------------------------- Admin › Server › High availability

/** Each state in a few plain words, and how it looks. */
export const STATE_TEXT: Record<HaState, { label: string; tone: "ok" | "warn" | "error" | "info" }> = {
  ALONE: { label: "On its own", tone: "info" },
  MAIN: { label: "Main, standby keeping up", tone: "ok" },
  STANDBY_AWAY: { label: "Main, standby out of touch", tone: "warn" },
  COPYING: { label: "Standby, copying everything", tone: "info" },
  CATCHING_UP: { label: "Standby, catching up", tone: "info" },
  IN_SYNC: { label: "Standby, up to date", tone: "ok" },
  MAIN_AWAY: { label: "Standby, main not answering", tone: "error" },
  PAUSED: { label: "Paused", tone: "warn" },
  VERSION_MISMATCH: { label: "Different versions", tone: "error" },
  RECONCILING: { label: "Merging changes", tone: "info" },
  HANDING_OVER: { label: "Handing over", tone: "info" },
  PAIRING_LOST: { label: "Pairing lost", tone: "error" },
};

export const ROLE_TEXT: Record<HaRole, string> = {
  ALONE: "This server is on its own.",
  MAIN: "This server is the main: it takes every change.",
  STANDBY: "This server is the standby: it copies the main.",
};

/** "just now", "40 seconds ago", "12 minutes ago", "3 hours ago", "2 days ago". */
export function agoText(at: number, now: number): string {
  const s = Math.max(0, Math.round((now - at) / 1000));
  if (s < 10) return "just now";
  if (s < 60) return `${s} seconds ago`;
  const m = Math.round(s / 60);
  if (m < 60) return m === 1 ? "a minute ago" : `${m} minutes ago`;
  const h = Math.round(m / 60);
  if (h < 48) return h === 1 ? "an hour ago" : `${h} hours ago`;
  return `${Math.round(h / 24)} days ago`;
}

/** "8 seconds", "4 minutes", "2 hours 5 minutes". */
export function spanText(seconds: number): string {
  const s = Math.max(0, Math.round(seconds));
  if (s < 60) return `${s} ${s === 1 ? "second" : "seconds"}`;
  const m = Math.round(s / 60);
  if (m < 60) return `${m} ${m === 1 ? "minute" : "minutes"}`;
  const h = Math.floor(m / 60);
  const rest = m % 60;
  return `${h} ${h === 1 ? "hour" : "hours"}${rest ? ` ${rest} ${rest === 1 ? "minute" : "minutes"}` : ""}`;
}

/** How far behind the standby is, in words; null when there's nothing to say (on its own, or copying everything). */
export function lagText(s: Pick<HaStatus, "role" | "state" | "lagChanges" | "lagSeconds">): string | null {
  if (s.role === "ALONE" || s.state === "COPYING") return null;
  const who = s.role === "MAIN" ? "The standby" : "This server";
  if (s.lagChanges <= 0) return `${who} has every change.`;
  const changes = `${s.lagChanges.toLocaleString("en-US")} ${s.lagChanges === 1 ? "change" : "changes"}`;
  return s.lagSeconds > 0 ? `${who} is ${changes} behind (about ${spanText(s.lagSeconds)}).` : `${who} is ${changes} behind.`;
}

/** "1.2 GB", "18 MB", "640 KB". */
export function bytesText(bytes: number): string {
  if (bytes >= 1e9) return `${(bytes / 1e9).toFixed(1)} GB`;
  if (bytes >= 1e6) return `${Math.round(bytes / 1e6)} MB`;
  return `${Math.max(1, Math.round(bytes / 1e3))} KB`;
}

/** How far a whole copy has come: a 0–100 share (null when the size isn't known yet), and in words. */
export function copyProgress(copy: HaCopyProgress | null | undefined): { percent: number | null; text: string } | null {
  if (!copy) return null;
  if (copy.total <= 0) return { percent: null, text: `Copying the main's database: ${bytesText(copy.bytes)} so far` };
  const percent = Math.min(100, Math.floor((copy.bytes / copy.total) * 100));
  return { percent, text: `Copying the main's database: ${bytesText(copy.bytes)} of ${bytesText(copy.total)} (${percent}%)` };
}

/**
 * The failover countdown on a standby whose main is silent: how long until it takes over, and the
 * share of the wait gone by (for the bar). Null when it wouldn't take over.
 */
export function failoverCountdown(s: Pick<HaStatus, "role" | "failoverAt" | "failoverWaitMinutes" | "paused" | "autoFailover">, now: number):
  { text: string; left: number; percent: number } | null {
  if (s.role !== "STANDBY" || s.failoverAt == null || s.paused || !s.autoFailover) return null;
  const left = Math.max(0, s.failoverAt - now);
  const wait = Math.max(1, s.failoverWaitMinutes) * 60_000;
  const percent = Math.round(Math.min(1, Math.max(0, 1 - left / wait)) * 100);
  if (left <= 0) return { text: "Taking over now, unless the main answers first.", left: 0, percent: 100 };
  const secs = Math.ceil(left / 1000);
  const span = secs < 60 ? spanText(secs) : (() => {
    const m = Math.floor(secs / 60);
    const rest = secs % 60;
    return m >= 60 ? spanText(secs) : `${m}:${String(rest).padStart(2, "0")}`;
  })();
  return { text: `Takes over in ${span} unless the main answers.`, left, percent };
}

/** The server's own words, with any ISO time in them said in [time]'s way, and empty brackets gone. */
export function problemText(problem: string | null | undefined, time: (ms: number) => string): string | null {
  if (!problem) return null;
  return problem
    .replace(/\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?Z/g, (iso) => {
      const ms = Date.parse(iso);
      return Number.isNaN(ms) ? iso : time(ms);
    })
    .replace(/\s*\(\s*\)/g, "")
    .trim();
}

/** The failover wait an admin typed: a whole number of minutes, 2 to 1440; null otherwise. */
export function failoverWait(n: number | null | undefined): number | null {
  if (n == null || !Number.isInteger(n) || n < 2 || n > 1440) return null;
  return n;
}

/** "Takes over after 10 minutes without the main", or by hand only. */
export function failoverLine(s: Pick<HaStatus, "autoFailover" | "failoverWaitMinutes">): string {
  if (!s.autoFailover) return "The standby takes over only when an admin promotes it.";
  return `The standby takes over by itself after ${spanText(s.failoverWaitMinutes * 60)} without hearing from the main.`;
}

/** A pairing code's time left: "Ends in 9 minutes", or that it has run out. */
export function codeLeft(expiresAt: number, now: number): string {
  const left = expiresAt - now;
  if (left <= 0) return "This code has run out: make a new one.";
  const m = Math.ceil(left / 60_000);
  return `Works once, for ${m} more ${m === 1 ? "minute" : "minutes"}.`;
}

/** "Merged 42 changes from the old main (term 3): 30 new, 8 changed, 2 removed, 2 already here." */
export function reportLine(r: HaReconcileReport): string {
  const parts = [
    r.inserted > 0 && `${r.inserted} new`,
    r.updated > 0 && `${r.updated} changed`,
    r.deleted > 0 && `${r.deleted} removed`,
    r.unchanged > 0 && `${r.unchanged} already here`,
    r.skipped > 0 && `${r.skipped} skipped`,
  ].filter(Boolean);
  const head = `Merged ${r.changes.toLocaleString("en-US")} ${r.changes === 1 ? "change" : "changes"} from the old main (term ${r.fromTerm})`;
  return parts.length ? `${head}: ${parts.join(", ")}.` : `${head}.`;
}

/** "No conflicts", "1 conflict", "3 conflicts". */
export function conflictsText(n: number): string {
  if (n <= 0) return "No conflicts";
  return `${n} ${n === 1 ? "conflict" : "conflicts"}`;
}

/** A conflict's row in plain words: what the old main did, and whose change was kept. */
export function conflictText(c: HaConflict): { change: string; kept: string } {
  const change = c.change === "insert" ? "Added" : c.change === "delete" ? "Removed" : "Changed";
  const kept = c.kept === "theirs" ? "The old main's (later)" : "This server's (later)";
  return { change, kept };
}

/** The last 20 reports, newest first. */
export function recentReports(reports: HaReconcileReport[] | null | undefined): HaReconcileReport[] {
  return [...(reports ?? [])].sort((a, b) => b.at - a.at).slice(0, 20);
}

// ---------------------------------------------------------------- Errors, plainly

export interface HaProblem {
  title: string;
  text: string;
  /** What to do, in order (a key mismatch). */
  steps?: string[];
  /** Promote anyway (409 main_unreachable): ask a second time, then send force. */
  askForce?: boolean;
}

export const KEY_STEPS = [
  "On this server (the one to be the standby), stop it.",
  "Move its data folder aside, and make a new, empty one.",
  "Copy the main's secret.key into the new folder, readable only by the server's user. Using SAMH_KEY_FILE? Point it at the same key file and copy secret.key.sealed instead.",
  "Start it, make a new code on the main, and pair again.",
];

/** An error from a High availability control, said plainly; [status], [message] and [body] are the ApiError's. */
export function haProblem(status: number, message: string, body?: unknown): HaProblem {
  const code = body && typeof body === "object" && "code" in body && typeof (body as ErrorBody).code === "string" ? (body as ErrorBody).code : undefined;
  switch (code) {
    case "key_mismatch":
      return { title: "The two servers have different keys", text: "Both must use the same secret.key, so they can't be paired yet. The key itself is never sent between them.", steps: KEY_STEPS };
    case "version":
      return { title: "The servers run different versions", text: message };
    case "bad_code":
      return { title: "That code isn't right", text: "Check it on the main (letters and numbers, with the dash), or make a new one there." };
    case "expired":
      return { title: "That code has run out", text: "Codes last 10 minutes. Make a new one on the main." };
    case "no_code":
      return { title: "The main isn't waiting for a code", text: "Make a pairing code in Admin › Server › High availability on the main first. Five wrong tries end a code." };
    case "main_unreachable":
      return { title: "The main didn't answer", text: message, askForce: true };
    case "standby":
      return { title: "This server is the standby", text: message };
  }
  if (status === 502) return { title: "Couldn't reach the main", text: message };
  if (status === 0) return { title: "Can't reach this server", text: "Check your connection and try again." };
  return { title: "That didn't work", text: message };
}
