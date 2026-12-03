/*
 * An appointment's video visit link (Appointment.videoLink): https only, the web app's copy of
 * shared/…/VideoLinks.kt. The server keeps nothing else; this page opens nothing else. Opening a
 * link happens here, in the browser: the server never calls one. A link is the person's own (it
 * can carry a passcode), so it's never shown to someone viewing a share (the server leaves it out).
 */

export const MAX_LENGTH = 2000;
/** Right now offers Join from this many minutes before an appointment until it ends. */
export const JOIN_FROM_MINUTES = 15;

const PREFIX = "https://";
const REFUSED = /[\s<>"\\`{}|^\u0000-\u001f\u007f]/;
const FIRST = /https:\/\/[^\s<>"'()[\]{}|\\^`]+/gi;
const TRAILING = /[.,;:!?*'"]+$/;

/**
 * [text], trimmed, when it's a link that can be kept: https, a real host name, nothing around it,
 * no spaces and no sign-in part ("https://zoom.us@elsewhere.example" reads as one place and goes to
 * another). Null otherwise.
 */
export function cleanLink(text: string | null | undefined): string | null {
  const t = (text ?? "").trim();
  if (t.length <= PREFIX.length || t.length > MAX_LENGTH) return null;
  if (t.slice(0, PREFIX.length).toLowerCase() !== PREFIX) return null;
  if (REFUSED.test(t)) return null;
  let url: URL;
  try {
    url = new URL(t);
  } catch {
    return null;
  }
  if (url.protocol !== "https:" || url.username !== "" || url.password !== "") return null;
  const host = url.hostname;
  if (!host.includes(".") || host.startsWith(".") || host.endsWith(".") || host.startsWith("[")) return null;
  return PREFIX + t.slice(PREFIX.length);
}

/** The link in [text]: all of it when it's a link, else the first https link among other words (a pasted invitation). */
export function findLink(text: string | null | undefined): string | null {
  if (!text) return null;
  const whole = cleanLink(text);
  if (whole) return whole;
  for (const match of text.matchAll(FIRST)) {
    const found = cleanLink(match[0].replace(TRAILING, ""));
    if (found) return found;
  }
  return null;
}

/**
 * What the form keeps when [text] is typed or pasted: the link alone when [text] has one among
 * other words, else [text] as it is; [picked] says the link was picked out, so the form can say so.
 */
export function pickLink(text: string): { text: string; picked: boolean } {
  if (cleanLink(text)) return { text, picked: false };
  const found = findLink(text);
  return found ? { text: found, picked: true } : { text, picked: false };
}

/** Where a link goes, as a person reads it: "zoom.us", "meet.google.com" (without "www."). Null for one that isn't kept. */
export function linkHost(link: string | null | undefined): string | null {
  const clean = cleanLink(link);
  return clean ? new URL(clean).hostname.toLowerCase().replace(/^www\./, "") : null;
}

/** What the form says about what's in it: nothing when empty, else where it goes or what's wrong. */
export function linkNote(text: string): { ok: boolean; note: string } | null {
  const t = text.trim();
  if (!t) return null;
  const host = linkHost(t);
  if (host) return { ok: true, note: `Opens ${host}` };
  if (t.length > MAX_LENGTH) return { ok: false, note: "That link is too long." };
  if (!t.toLowerCase().startsWith(PREFIX)) return { ok: false, note: "A video visit link starts with https://" };
  return { ok: false, note: "That doesn't look like a link. Paste just the link, starting with https://" };
}

/** Whether Join shows for an appointment at [now]: it has a link and it isn't over ([before]: from this many minutes before, or any time ahead). */
export function joinable(a: { at: number; durationMinutes?: number; videoLink?: string }, now: number, before: number | null = null): boolean {
  if (!cleanLink(a.videoLink)) return false;
  const end = a.at + (a.durationMinutes ?? 60) * 60_000;
  return now < end && (before == null || now >= a.at - before * 60_000);
}

/** Opens a video visit in a new tab, only when it's a kept link; false otherwise (nothing opens). */
export function openLink(link: string | null | undefined): boolean {
  const clean = cleanLink(link);
  if (!clean) return false;
  window.open(clean, "_blank", "noopener,noreferrer");
  return true;
}
