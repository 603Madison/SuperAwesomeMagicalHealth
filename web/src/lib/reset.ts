import type { PasswordResetPending, PasswordResetStatus, User } from "./types";

/*
 * Password resets (Security.kt's PasswordResets): an admin starts one in Admin › People, which makes
 * a single-use link that lasts a day; the person finishes it at /reset#<token>. The parts that don't
 * need React (npm test covers them). Type imports only, so node can run it as it is.
 */

/** How long Settings and Security say the password was reset. */
export const RESET_SHOWN_MS = 90 * 24 * 60 * 60 * 1000;

/** The token from the reset page's address ("#abc…"): after the #, so it never reaches a server's log. Null for none. */
export function resetToken(hash: string): string | null {
  const token = hash.replace(/^#/, "").trim();
  return /^[A-Za-z0-9_-]{20,200}$/.test(token) ? token : null;
}

const dateOf = (ms: number, zone?: string) =>
  new Date(ms).toLocaleDateString("en-US", { day: "numeric", month: "long", year: "numeric", ...(zone ? { timeZone: zone } : {}) });

const timeOf = (ms: number, zone?: string) =>
  new Date(ms).toLocaleString("en-US", { month: "short", day: "numeric", hour: "numeric", minute: "2-digit", ...(zone ? { timeZone: zone } : {}) });

/** "Your password was reset on December 2, 2026.", for 90 days after; else null. */
export function resetText(user: Pick<User, "passwordResetAt">, now: number, zone?: string): string | null {
  const at = user.passwordResetAt;
  if (at == null || now - at > RESET_SHOWN_MS || now < at) return null;
  return `Your password was reset on ${dateOf(at, zone)}.`;
}

/** What Security says while a reset an admin started can still be used. */
export function pendingText(p: PasswordResetPending, zone?: string): string {
  return `An admin started a password reset for you on ${dateOf(p.startedAt, zone)}${p.emailed ? ", and the link was emailed to you" : ""}. ` +
    `It works until ${timeOf(p.expiresAt, zone)}. Your password stays as it is unless the link is used. If you didn't ask for one, tell them.`;
}

/** Admin › People: where someone's latest reset stands, never the link. Null when there's nothing to say. */
export function resetStateLine(status: PasswordResetStatus | undefined, now: number, zone?: string): string | null {
  if (!status) return null;
  const setUp = status.purpose === "SET_UP";
  switch (status.state) {
    case "STARTED":
      if (now >= status.expiresAt) return setUp ? "Set-up link ran out" : "Reset link ran out";
      return `${setUp ? "Set-up link made" : "Reset started"} · works until ${timeOf(status.expiresAt, zone)}`;
    case "COMPLETED": return setUp ? `Set up ${dateOf(status.completedAt ?? status.startedAt, zone)}` : `Reset done ${dateOf(status.completedAt ?? status.startedAt, zone)}`;
    case "EXPIRED":
      // A set-up link that ran out stays said: the account can't be used until there's a new one.
      if (setUp) return "Set-up link ran out, unused";
      return now - status.expiresAt < 7 * 24 * 60 * 60 * 1000 ? "Reset link ran out, unused" : null;
    default: return null;
  }
}

/** Whether an admin can start a reset (or a new set-up link) for [user] here: any local account (single sign-on resets it there). */
export function resettable(user: Pick<User, "oidc" | "hasPassword">): boolean {
  return !user.oidc || user.hasPassword;
}

/** A local account that hasn't chosen its password yet: "Start a password reset" makes a new set-up link. */
export function notSetUp(user: Pick<User, "oidc" | "hasPassword">): boolean {
  return !user.oidc && !user.hasPassword;
}

/** Whether the two new passwords can be sent: long enough, and the same twice. Null when they can; else what to say. */
export function newPasswordProblem(password: string, again: string): string | null {
  if (password.length < 8) return "At least 8 characters.";
  if (again.length > 0 && again !== password) return "The two passwords aren't the same.";
  if (again.length === 0) return "Type it again to be sure.";
  return null;
}
