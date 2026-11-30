import type { Claim, ClaimLine, ClaimStatus, ClaimsSummary } from "./types";

/*
 * Insurance claims (Care › Claims, pages/Claims.tsx, /api/claims), the parts that don't need React
 * (npm test covers them): money in dollars, a claim's day, the filters, which claims are news, the
 * amounts to show, Care's card and "What you can do". Type imports only, so node can run it as it is.
 * Claims are only ever the person's own: never shared, never offered to the assistant.
 */

/** The Claims page's sections (web.claims): saved with the person's arrangement, so never rename one. */
export const CLAIMS_SECTIONS = ["year", "list", "coverage"] as const;
export type ClaimsSection = (typeof CLAIMS_SECTIONS)[number];

/** "$1,234.56" from whole cents; "−$12.00" below nothing; null when the insurer didn't say. */
export function money(cents: number | null | undefined): string | null {
  if (cents == null || !Number.isFinite(cents)) return null;
  const whole = Math.round(Math.abs(cents));
  const dollars = Math.floor(whole / 100).toString().replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  const rest = String(whole % 100).padStart(2, "0");
  return `${cents < 0 && whole > 0 ? "−" : ""}$${dollars}.${rest}`;
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

function parts(date: string | null | undefined): { y: number; m: number; d: number } | null {
  const m = date ? /^(\d{4})-(\d{2})-(\d{2})/.exec(date) : null;
  return m ? { y: Number(m[1]), m: Number(m[2]), d: Number(m[3]) } : null;
}

/** "Nov 3" this year, "Nov 3, 2025" another; null for no day. */
export function shortDay(date: string | null | undefined, thisYear: number): string | null {
  const p = parts(date);
  if (!p) return null;
  return `${MONTHS[p.m - 1]} ${p.d}${p.y === thisYear ? "" : `, ${p.y}`}`;
}

/** The day (or days) of the care: "Nov 3", "Nov 3 – 6", "Dec 30, 2025 – Jan 2"; null without one. */
export function claimDay(c: Pick<Claim, "serviceDate" | "serviceEnd">, thisYear: number): string | null {
  const start = shortDay(c.serviceDate, thisYear);
  if (!start) return null;
  const a = parts(c.serviceDate)!;
  const b = parts(c.serviceEnd);
  if (!b || (a.y === b.y && a.m === b.m && a.d === b.d)) return start;
  const end = a.y === b.y && a.m === b.m ? String(b.d) : shortDay(c.serviceEnd, thisYear);
  return `${start} – ${end}`;
}

/** Who a claim is from, for its title: the provider, else what it was for, else its kind. */
export function claimTitle(c: Pick<Claim, "provider" | "what" | "drug" | "type">): string {
  return c.provider?.trim() || c.drug?.trim() || c.what?.trim() || TYPE_WORDS[c.type] || "A claim";
}

const TYPE_WORDS: Record<string, string> = {
  MEDICAL: "Medical care", PHARMACY: "A prescription", DENTAL: "Dental care", VISION: "Eye care", HOSPITAL_STAY: "A hospital stay",
};

/** A claim's status chip: its words (the server's, else the status's), and its tone. Never colour alone: the words always show. */
export function statusChip(c: Pick<Claim, "status" | "statusText">): { text: string; tone: "good" | "warn" | "danger" | "info" } {
  const tone = c.status === "PAID" ? "good" : c.status === "DENIED" ? "danger" : c.status === "PARTLY_PAID" ? "warn" : "info";
  const fallback: Record<ClaimStatus, string> = { PAID: "Paid", PARTLY_PAID: "Partly paid", DENIED: "Denied", PENDING: "Pending" };
  return { text: c.statusText?.trim() || fallback[c.status] || "Pending", tone };
}

/** The list's filters. */
export type ClaimFilter = "ALL" | "DENIED" | "PENDING";
export const CLAIM_FILTERS: { value: ClaimFilter; label: string }[] = [
  { value: "ALL", label: "All" },
  { value: "DENIED", label: "Denied" },
  { value: "PENDING", label: "Pending" },
];

/** The claims a filter shows, in the order they came (newest care first). Denied counts partly paid ones too: something wasn't paid. */
export function filterClaims<T extends Pick<Claim, "status">>(claims: T[], filter: ClaimFilter): T[] {
  switch (filter) {
    case "DENIED": return claims.filter((c) => c.status === "DENIED" || c.status === "PARTLY_PAID");
    case "PENDING": return claims.filter((c) => c.status === "PENDING");
    default: return claims;
  }
}

/** A filter from the address (?show=denied); All otherwise. */
export function filterOf(value: string | null | undefined): ClaimFilter {
  const v = (value ?? "").toUpperCase();
  return v === "DENIED" || v === "PENDING" ? v : "ALL";
}

/** A denial that's news: first seen denied here, and not opened or put away yet. */
export function isNewDenial(c: Pick<Claim, "status" | "deniedSeenAt" | "seenAt" | "dismissedAt">): boolean {
  return c.status === "DENIED" && c.deniedSeenAt != null && c.seenAt == null && c.dismissedAt == null;
}

/** The amounts to show, in order, leaving out what the insurer didn't say. "You owe" is last, and the one to stand out. */
export function amountRows(c: Pick<Claim | ClaimLine, "billedCents" | "allowedCents" | "planPaidCents" | "youOweCents">): { id: string; label: string; value: string; main?: boolean }[] {
  const rows: { id: string; label: string; cents: number | null | undefined; main?: boolean }[] = [
    { id: "billed", label: "Billed", cents: c.billedCents },
    { id: "allowed", label: "Your plan allows", cents: c.allowedCents },
    { id: "paid", label: "Your plan paid", cents: c.planPaidCents },
    { id: "owe", label: "You owe", cents: c.youOweCents, main: true },
  ];
  return rows.flatMap((r) => {
    const value = money(r.cents);
    return value ? [{ id: r.id, label: r.label, value, ...(r.main ? { main: true } : {}) }] : [];
  });
}

/** A line's amounts in a line: "Billed $480.00 · plan paid $185.00 · you owe $25.00"; null when none were said. */
export function lineMoney(l: Pick<ClaimLine, "billedCents" | "planPaidCents" | "youOweCents">): string | null {
  const bits = ([["billed", l.billedCents], ["plan paid", l.planPaidCents], ["you owe", l.youOweCents]] as const)
    .flatMap(([word, cents]) => { const m = money(cents); return m ? [`${word} ${m}`] : []; });
  if (bits.length === 0) return null;
  const text = bits.join(" · ");
  return text.charAt(0).toUpperCase() + text.slice(1);
}

/** A row's end in the list: "You owe $25.00", or nothing when the insurer didn't say. */
export function oweText(c: Pick<Claim, "youOweCents" | "status">): string | null {
  if (c.status === "PENDING" && c.youOweCents == null) return null;
  const owe = money(c.youOweCents);
  return owe ? `You owe ${owe}` : null;
}

/** Whether Care shows a Claims card: an insurer is connected, or claims came from one. */
export function claimsShown(summary: Pick<ClaimsSummary, "connected" | "claims"> | null | undefined): boolean {
  return !!summary && (summary.connected || summary.claims > 0);
}

/** Care's card: its line about this year, and the new denials, if any (newest first, at most [max]). */
export function careCard(summary: ClaimsSummary, max = 1): { line: string; denials: Claim[] } {
  const year = summary.claims === 0
    ? `No claims in ${summary.year} yet`
    : [`${summary.claims} ${summary.claims === 1 ? "claim" : "claims"} in ${summary.year}`, `you owed ${money(summary.youOwedCents)}`].join(" · ");
  return { line: year, denials: summary.newDenials.slice(0, max) };
}

/** "1 new denial", "3 new denials". */
export const newDenialsText = (n: number) => `${n} new ${n === 1 ? "denial" : "denials"}`;

/** The day line under a denial in Care and Right now: "Concord Hospital, Nov 3". */
export function denialLine(c: Claim, thisYear: number): string {
  return [claimTitle(c), claimDay(c, thisYear)].filter(Boolean).join(", ");
}

/**
 * What the person can do about a claim, in plain steps. It's information, never legal advice: no
 * deadlines claimed, no promises about appeals, the insurer and the provider are the ones to ask.
 */
export function whatYouCanDo(c: Pick<Claim, "status" | "insurer" | "provider" | "claimNumber" | "youOweCents" | "type">): string[] {
  const insurer = c.insurer?.trim() || "your insurer";
  const number = c.claimNumber ? ` (claim ${c.claimNumber})` : "";
  const provider = c.provider?.trim();
  const call = `Call ${insurer} on the number on your member card and ask about this claim${number}.`;
  switch (c.status) {
    case "PENDING":
      return [`Nothing to do yet: ${insurer} is still working on it. It updates here when they're done.`];
    case "PAID": {
      const owe = money(c.youOweCents);
      return [
        owe && c.youOweCents! > 0
          ? `If a bill${provider ? ` from ${provider}` : ""} asks for more than ${owe}, it's worth asking about before you pay.`
          : `Nothing to do. If a bill${provider ? ` from ${provider}` : ""} asks you to pay for it, it's worth asking about first.`,
        call,
      ];
    }
    case "DENIED":
    case "PARTLY_PAID": {
      const what = c.status === "DENIED" ? "why it wasn't paid" : "why part of it wasn't paid";
      return [
        `${call.slice(0, -1)}: ${what}, and what would change that.`,
        `${provider ? `${provider}'s` : "The provider's"} billing office can check it was sent with the right details. Sometimes a corrected claim is all it needs.`,
        `You can ask ${insurer} to look at it again (an appeal). Your plan's documents, or ${insurer}, say how and by when.`,
        "Keep the claim number and any letters about it together, and note who you spoke to and when.",
      ];
    }
  }
}

/** The pharmacy details, in plain words: "Sertraline 50 mg · 30 days' supply · filled Nov 3". */
export function pharmacyLine(c: Pick<Claim, "drug" | "daysSupply" | "fillDate">, thisYear: number): string | null {
  const filled = shortDay(c.fillDate, thisYear);
  const bits = [c.drug?.trim(), c.daysSupply ? `${c.daysSupply} ${c.daysSupply === 1 ? "day's" : "days'"} supply` : null, filled && `filled ${filled}`].filter(Boolean);
  return bits.length > 0 ? bits.join(" · ") : null;
}
