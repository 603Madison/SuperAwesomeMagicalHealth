import type {
  AccessEvent, IdleSettings, IdleSignOut, PlainHttpStatus, SecondStep, SignInMethod, SignInSession, TwoFactorStatus,
} from "./types";

/*
 * Security (Settings › Security, the sign-in's code step, Admin › Server), the parts that don't
 * need React (npm test covers them): reading the server's "a code, please", tidying a typed code,
 * the access history a day at a time, each sign-in in a line, two-factor's line, the automatic
 * sign-out's note, the recovery codes as a file, and plain HTTP's line for admins. Type imports
 * only, so node can run it as it is.
 */

/** Settings › Security's sections (web.security): saved with the person's arrangement, so never rename one. */
export const SECURITY_SECTIONS = ["two-factor", "sessions", "history", "idle"] as const;
export type SecuritySection = (typeof SECURITY_SECTIONS)[number];

/** Each section's one name. */
export const SECURITY_NAMES: Record<SecuritySection, string> = {
  "two-factor": "Two-factor sign-in",
  sessions: "Signed in now",
  history: "Access history",
  idle: "Sign out automatically",
};

// ---- Signing in ----

/** The second step from a 401 to POST /api/auth/login ({error, secondStep}); null when it's a plain no. */
export function secondStepOf(body: unknown): SecondStep | null {
  if (!body || typeof body !== "object" || !("secondStep" in body)) return null;
  const s = (body as { secondStep: unknown }).secondStep;
  if (!s || typeof s !== "object") return null;
  const { token, expiresAt, methods } = s as Partial<SecondStep>;
  if (typeof token !== "string" || !token) return null;
  return { token, expiresAt: typeof expiresAt === "number" ? expiresAt : 0, methods: Array.isArray(methods) && methods.length > 0 ? methods : ["TOTP", "RECOVERY_CODE"] };
}

/** A code as typed, tidied: an app's code is its digits (spaces and dashes dropped, six at most); a recovery code, trimmed. */
export function tidyCode(text: string, recovery: boolean): string {
  if (recovery) return text.trim().replace(/\s+/g, "").slice(0, 24);
  return text.replace(/\D/g, "").slice(0, 6);
}

/** Whether a code looks whole enough to send: six digits, or a recovery code of ten letters or digits (a hyphen or not). */
export function codeReady(code: string, recovery: boolean): boolean {
  return recovery ? code.replace(/[^0-9a-z]/gi, "").length >= 10 : /^\d{6}$/.test(code);
}

/**
 * What a refused code means for the code step: 400 try again (the step stays), 401 the step ran out
 * (back to the password), 429 too many tries (wait). The server's words where it sent some.
 */
export function codeRefusal(status: number, message: string | undefined): { back: boolean; message: string } {
  const said = message && !/^The server answered/.test(message) ? message : null;
  if (status === 401) return { back: true, message: said ?? "That took a little too long. Enter your password again." };
  if (status === 429) return { back: false, message: said ?? "Too many tries. Wait a few minutes, then try again." };
  if (status === 400) return { back: false, message: said ?? "That code didn't work. Check it and try again." };
  return { back: false, message: said ?? "Couldn't check the code. Try again in a moment." };
}

/** The base32 secret in groups of four, easier to type: "JBSW Y3DP EHPK 3PXP". */
export function groupSecret(secret: string): string {
  return secret.replace(/\s+/g, "").toUpperCase().replace(/(.{4})(?=.)/g, "$1 ");
}

/** The recovery codes as a text file to keep. */
export function recoveryCodesFile(codes: string[], server: string, account: string, made: Date): string {
  const day = made.toISOString().slice(0, 10);
  return [
    `${server}: recovery codes for ${account}`,
    `Made ${day}. Each works once, in place of a code from your app. Making new ones stops these working.`,
    "",
    ...codes,
    "",
  ].join("\n");
}

// ---- Two-factor's line ----

const MONTHS_LONG = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];

/** [ms]'s day, month (1–12) and year in [zone] (an IANA zone, the profile's; the browser's without one). */
function partsIn(ms: number, zone?: string): { d: number; m: number; y: number } {
  const [y, m, d] = new Intl.DateTimeFormat("en-CA", { timeZone: zone, year: "numeric", month: "2-digit", day: "2-digit" }).format(ms).split("-").map(Number);
  return { d, m, y };
}

/** "4 November 2026", in [zone] (the person's time zone). */
export const longDay = (ms: number, zone?: string) => {
  const p = partsIn(ms, zone);
  return `${p.d} ${MONTHS_LONG[p.m - 1]} ${p.y}`;
};

/** Two-factor in a line: "On since 4 November 2026 · 8 recovery codes left", or "Off". */
export function twoFactorLine(s: Pick<TwoFactorStatus, "enabled" | "enabledAt" | "recoveryCodesLeft">, zone?: string): string {
  if (!s.enabled) return "Off";
  const since = s.enabledAt ? `On since ${longDay(s.enabledAt, zone)}` : "On";
  const left = s.recoveryCodesLeft === 0 ? "no recovery codes left" : `${s.recoveryCodesLeft} recovery ${s.recoveryCodesLeft === 1 ? "code" : "codes"} left`;
  return `${since} · ${left}`;
}

/** Whether to suggest new recovery codes: two or fewer left. */
export const fewCodesLeft = (s: Pick<TwoFactorStatus, "enabled" | "recoveryCodesLeft">) => s.enabled && s.recoveryCodesLeft <= 2;

/** An admin turned it off, and it hasn't been turned on since: say so, with the day. */
export function clearedByAdminText(s: Pick<TwoFactorStatus, "enabled" | "enabledAt" | "clearedByAdminAt">, zone?: string): string | null {
  const at = s.clearedByAdminAt;
  if (at == null) return null;
  if (s.enabled && (s.enabledAt ?? 0) > at) return null;
  return `An admin turned your two-factor sign-in off on ${longDay(at, zone)}, with a new password.`;
}

// ---- Signed in now ----

const METHOD_WORDS: Record<SignInMethod, string> = {
  PASSWORD: "with a password", TWO_FACTOR: "with a password and a code", RECOVERY_CODE: "with a recovery code", SSO: "through single sign-on",
  ORCHESTRATOR: "through the orchestrator", APP_APPROVAL: "approved in a browser",
};

/** How someone signed in, in words: "with a password and a code". */
export const methodWords = (m: SignInMethod | null | undefined) => (m ? METHOD_WORDS[m] ?? null : null);

/** "just now", "5 min ago", "3 h ago", "yesterday", "4 days ago", or "on 4 Nov" (its day in [zone]). */
export function ago(ms: number, now: number, zone?: string): string {
  const s = Math.max(0, (now - ms) / 1000);
  if (s < 60) return "just now";
  if (s < 3600) return `${Math.floor(s / 60)} min ago`;
  if (s < 86_400) return `${Math.floor(s / 3600)} h ago`;
  if (s < 2 * 86_400) return "yesterday";
  if (s < 7 * 86_400) return `${Math.floor(s / 86_400)} days ago`;
  const d = partsIn(ms, zone);
  const months = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
  return `on ${d.d} ${months[d.m - 1]}${d.y === partsIn(now, zone).y ? "" : ` ${d.y}`}`;
}

/** One sign-in's line: "Signed in 3 days ago with a password and a code · from 192.168.1.20 · used 5 min ago" (this browser's says so beside its name). */
export function sessionLine(s: Pick<SignInSession, "createdAt" | "lastSeenAt" | "method" | "signedInFrom" | "current">, now: number, zone?: string): string {
  const signedIn = ["Signed in", ago(s.createdAt, now, zone), methodWords(s.method)].filter(Boolean).join(" ");
  return [signedIn, s.signedInFrom && `from ${s.signedInFrom}`, !s.current && `used ${ago(s.lastSeenAt, now, zone)}`].filter(Boolean).join(" · ");
}

/** This browser first, then the most recently used. */
export function sortSessions<T extends Pick<SignInSession, "current" | "lastSeenAt">>(list: T[]): T[] {
  return [...list].sort((a, b) => Number(b.current) - Number(a.current) || b.lastSeenAt - a.lastSeenAt);
}

// ---- Access history ----

/** A day's events, newest first, for the history's headings. */
export interface HistoryDay {
  /** YYYY-MM-DD, in [zone]. */
  date: string;
  /** "Today", "Yesterday", "Monday 24 November", "Monday 24 November 2025". */
  label: string;
  events: AccessEvent[];
  /** How many want a look. */
  attention: number;
}

/** YYYY-MM-DD for [ms] in [zone] (the browser's without one). */
function dayIn(ms: number, zone?: string): string {
  return new Intl.DateTimeFormat("en-CA", { timeZone: zone, year: "numeric", month: "2-digit", day: "2-digit" }).format(ms);
}

const WEEKDAYS = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"];

function dayLabel(date: string, today: string, yesterday: string): string {
  if (date === today) return "Today";
  if (date === yesterday) return "Yesterday";
  const [y, m, d] = date.split("-").map(Number);
  const weekday = WEEKDAYS[new Date(Date.UTC(y, m - 1, d)).getUTCDay()];
  return `${weekday} ${d} ${MONTHS_LONG[m - 1]}${y === Number(today.slice(0, 4)) ? "" : ` ${y}`}`;
}

/** The history a day at a time, newest day first and newest first within it, in [zone]. */
export function historyByDay(events: AccessEvent[], now: number, zone?: string): HistoryDay[] {
  const today = dayIn(now, zone);
  const yesterday = dayIn(now - 86_400_000, zone);
  const days = new Map<string, AccessEvent[]>();
  for (const e of [...events].sort((a, b) => (b.until ?? b.at) - (a.until ?? a.at))) {
    const date = dayIn(e.at, zone);
    if (!days.has(date)) days.set(date, []);
    days.get(date)!.push(e);
  }
  return [...days.entries()]
    .sort(([a], [b]) => b.localeCompare(a))
    .map(([date, list]) => ({ date, label: dayLabel(date, today, yesterday), events: list, attention: list.filter((e) => e.attention).length }));
}

/** How many events want a look. */
export const attentionCount = (events: Pick<AccessEvent, "attention">[]) => events.filter((e) => e.attention).length;

/** An event's detail line: "9:02 am", "9:02 am – 6:40 pm · 4 times", then the device and the address. */
export function eventLine(e: AccessEvent, time: (ms: number) => string): string {
  const when = e.until != null && e.until !== e.at ? `${time(e.at)} – ${time(e.until)}` : time(e.at);
  const count = e.count != null && e.count > 1 ? `${e.count} times` : null;
  const device = e.device ? `${e.device}${e.newDevice ? " (new)" : ""}` : e.newDevice ? "A new device" : null;
  return [when, count, device, e.ip].filter(Boolean).join(" · ");
}

/** The history's span choices, within what's kept. */
export function historySpans(keptDays: number): { value: number; label: string }[] {
  const spans = [7, 30, 90].filter((d) => d < keptDays).map((d) => ({ value: d, label: `${d} days` }));
  return [...spans, { value: keptDays, label: keptDays >= 365 ? "A year" : `${keptDays} days` }];
}

// ---- Sign out automatically ----

/** The minutes each choice means (IdleSignOut.minutes); null for Off. */
export const IDLE_MINUTES: Record<IdleSignOut, number | null> = {
  OFF: null, MINUTES_15: 15, HOUR_1: 60, HOURS_8: 480, DAY_1: 1440, WEEK_1: 10_080,
};

/** "15 minutes", "1 hour", "8 hours", "1 day", "1 week", or "2 hours 30 minutes". */
export function minutesText(minutes: number): string {
  if (minutes % 10_080 === 0) return `${minutes / 10_080} ${minutes === 10_080 ? "week" : "weeks"}`;
  if (minutes % 1440 === 0) return `${minutes / 1440} ${minutes === 1440 ? "day" : "days"}`;
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  const hours = h > 0 ? `${h} ${h === 1 ? "hour" : "hours"}` : "";
  const mins = m > 0 ? `${m} ${m === 1 ? "minute" : "minutes"}` : "";
  return [hours, mins].filter(Boolean).join(" ");
}

/** What applies now, in a sentence, and the admin's limit when there is one. */
export function idleNote(s: Pick<IdleSettings, "choice" | "effectiveMinutes" | "adminMaximum">, labels: Record<IdleSignOut, string>): { now: string; limit: string | null } {
  const minutes = s.effectiveMinutes;
  const now = minutes == null
    ? "A browser you haven't used for 30 days is still signed out."
    : `A browser you haven't used for ${minutesText(minutes)} is signed out. The phone app locks itself after that long in the background instead.`;
  const limit = s.adminMaximum && s.adminMaximum !== "OFF"
    ? `Your server's admin allows at most ${labels[s.adminMaximum].toLowerCase()}, so longer choices aren't offered.`
    : null;
  return { now, limit };
}

// ---- Plain HTTP, for admins ----

/** Admin › Server's line about plain HTTP, and whether to say it's ready to turn on (days in [zone]). */
export function plainHttpLine(p: PlainHttpStatus | null | undefined, now: number, zone?: string): { line: string; ready: boolean } | null {
  if (!p) return null;
  if (p.lastAt == null) {
    return { line: `No requests have reached this server over plain HTTP since ${longDay(p.watchingSince, zone)}.`, ready: p.readyToTurnOn };
  }
  const from = p.fromHomeNetwork ? "from a home-network address" : "from an outside address";
  return { line: `Some requests reached this server over plain HTTP (last: ${ago(p.lastAt, now, zone)}, ${from}).`, ready: p.readyToTurnOn };
}

// ---- The first-run notice ----

/** Whether to show the first-run notice: the server says so, and it hasn't been put away in this tab already. */
export const showNotice = (me: { showDisclaimer?: boolean } | null | undefined, gotIt: boolean) => !!me?.showDisclaimer && !gotIt;
