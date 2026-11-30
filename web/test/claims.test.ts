// Insurance claims (src/lib/claims.ts): money in dollars, a claim's day, the filters, which claims
// are news, the amounts to show, Care's card and "What you can do" (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  CLAIMS_SECTIONS, amountRows, careCard, claimDay, claimTitle, claimsShown, denialLine, filterClaims, filterOf, isNewDenial, lineMoney, money, newDenialsText,
  oweText, pharmacyLine, shortDay, statusChip, whatYouCanDo,
} from "../src/lib/claims.ts";
import type { Claim, ClaimsSummary } from "../src/lib/types.ts";

const claim = (id: string, change: Partial<Claim> = {}): Claim => ({
  id, connectionId: "c9", type: "MEDICAL", status: "PAID", statusText: "Paid", insurer: "Anthem", serviceDate: "2026-11-03", ...change,
});

test("money is dollars and cents, with thousands marked", () => {
  assert.equal(money(123456), "$1,234.56");
  assert.equal(money(0), "$0.00");
  assert.equal(money(5), "$0.05");
  assert.equal(money(100000000), "$1,000,000.00");
  assert.equal(money(-1200), "−$12.00");
  assert.equal(money(null), null);
  assert.equal(money(undefined), null);
});

test("a claim's day: the year only when it isn't this one, and a span for a stay", () => {
  assert.equal(shortDay("2026-11-03", 2026), "Nov 3");
  assert.equal(shortDay("2025-02-14", 2026), "Feb 14, 2025");
  assert.equal(shortDay(undefined, 2026), null);
  assert.equal(claimDay({ serviceDate: "2026-11-03" }, 2026), "Nov 3");
  assert.equal(claimDay({ serviceDate: "2026-11-03", serviceEnd: "2026-11-03" }, 2026), "Nov 3");
  assert.equal(claimDay({ serviceDate: "2026-11-03", serviceEnd: "2026-11-06" }, 2026), "Nov 3 – 6");
  assert.equal(claimDay({ serviceDate: "2025-12-30", serviceEnd: "2026-01-02" }, 2026), "Dec 30, 2025 – Jan 2");
  assert.equal(claimDay({}, 2026), null);
});

test("a claim's title: who it's from, else what it was", () => {
  assert.equal(claimTitle(claim("a", { provider: "Concord Hospital", what: "Office visit" })), "Concord Hospital");
  assert.equal(claimTitle(claim("b", { type: "PHARMACY", drug: "Sertraline 50 mg" })), "Sertraline 50 mg");
  assert.equal(claimTitle(claim("c", { what: "X-ray" })), "X-ray");
  assert.equal(claimTitle(claim("d", { type: "HOSPITAL_STAY" })), "A hospital stay");
});

test("the status chip always says it in words", () => {
  assert.deepEqual(statusChip({ status: "PAID", statusText: "Went toward your deductible" }), { text: "Went toward your deductible", tone: "good" });
  assert.deepEqual(statusChip({ status: "DENIED", statusText: "" }), { text: "Denied", tone: "danger" });
  assert.equal(statusChip({ status: "PARTLY_PAID", statusText: "Partly paid" }).tone, "warn");
  assert.equal(statusChip({ status: "PENDING", statusText: "Pending" }).tone, "info");
});

test("the filters: All, Denied (anything not paid in full), Pending", () => {
  const list = [claim("1"), claim("2", { status: "DENIED" }), claim("3", { status: "PENDING" }), claim("4", { status: "PARTLY_PAID" })];
  assert.deepEqual(filterClaims(list, "ALL").map((c) => c.id), ["1", "2", "3", "4"]);
  assert.deepEqual(filterClaims(list, "DENIED").map((c) => c.id), ["2", "4"]);
  assert.deepEqual(filterClaims(list, "PENDING").map((c) => c.id), ["3"]);
  assert.equal(filterOf("denied"), "DENIED");
  assert.equal(filterOf("PENDING"), "PENDING");
  assert.equal(filterOf("anything"), "ALL");
  assert.equal(filterOf(null), "ALL");
  assert.deepEqual([...CLAIMS_SECTIONS], ["year", "list", "coverage"]);
});

test("a new denial is news until it's opened or put away", () => {
  const denied = claim("d", { status: "DENIED", deniedSeenAt: 1 });
  assert.equal(isNewDenial(denied), true);
  assert.equal(isNewDenial({ ...denied, seenAt: 2 }), false);
  assert.equal(isNewDenial({ ...denied, dismissedAt: 2 }), false);
  assert.equal(isNewDenial({ ...denied, deniedSeenAt: undefined }), false);
  assert.equal(isNewDenial({ ...denied, status: "PAID" }), false);
});

test("the amounts leave out what the insurer didn't say; You owe stands out", () => {
  assert.deepEqual(amountRows({ billedCents: 48000, allowedCents: 21000, planPaidCents: 18500, youOweCents: 2500 }), [
    { id: "billed", label: "Billed", value: "$480.00" },
    { id: "allowed", label: "Your plan allows", value: "$210.00" },
    { id: "paid", label: "Your plan paid", value: "$185.00" },
    { id: "owe", label: "You owe", value: "$25.00", main: true },
  ]);
  assert.deepEqual(amountRows({ billedCents: 1000 }).map((r) => r.id), ["billed"]);
  assert.deepEqual(amountRows({}), []);
  assert.equal(lineMoney({ billedCents: 48000, planPaidCents: 18500, youOweCents: 2500 }), "Billed $480.00 · plan paid $185.00 · you owe $25.00");
  assert.equal(lineMoney({ youOweCents: 0 }), "You owe $0.00");
  assert.equal(lineMoney({}), null);
  assert.equal(oweText({ status: "PAID", youOweCents: 2500 }), "You owe $25.00");
  assert.equal(oweText({ status: "PENDING" }), null);
  assert.equal(oweText({ status: "DENIED" }), null);
});

test("Care's card: shown once an insurer is connected, with this year and the new denials", () => {
  const summary: ClaimsSummary = {
    year: 2026, claims: 12, billedCents: 534000, planPaidCents: 412000, youOwedCents: 44012, denied: 2,
    newestDenials: [], newDenials: [claim("d1", { status: "DENIED", provider: "Concord Hospital" }), claim("d2", { status: "DENIED" })],
    coverage: [], connected: true,
  };
  assert.equal(claimsShown(summary), true);
  assert.equal(claimsShown({ connected: false, claims: 3 }), true);
  assert.equal(claimsShown({ connected: false, claims: 0 }), false);
  assert.equal(claimsShown(null), false);
  const card = careCard(summary);
  assert.equal(card.line, "12 claims in 2026 · you owed $440.12");
  assert.deepEqual(card.denials.map((c) => c.id), ["d1"]);
  assert.equal(careCard({ ...summary, claims: 0 }).line, "No claims in 2026 yet");
  assert.equal(careCard({ ...summary, claims: 1 }).line, "1 claim in 2026 · you owed $440.12");
  assert.equal(newDenialsText(1), "1 new denial");
  assert.equal(newDenialsText(3), "3 new denials");
  assert.equal(denialLine(summary.newDenials[0], 2026), "Concord Hospital, Nov 3");
});

test("what you can do: plain steps, the insurer and the provider to ask, never a promise", () => {
  const denied = whatYouCanDo(claim("d", { status: "DENIED", provider: "Concord Hospital", claimNumber: "2026A1" }));
  assert.equal(denied[0], "Call Anthem on the number on your member card and ask about this claim (claim 2026A1): why it wasn't paid, and what would change that.");
  assert.match(denied[1], /^Concord Hospital's billing office/);
  assert.match(denied[2], /appeal/);
  assert.equal(denied.some((s) => /lawyer|legal|guarantee|will be paid/i.test(s)), false);
  assert.match(whatYouCanDo(claim("p", { status: "PARTLY_PAID" }))[0], /why part of it wasn't paid/);
  assert.deepEqual(whatYouCanDo(claim("q", { status: "PENDING" })), ["Nothing to do yet: Anthem is still working on it. It updates here when they're done."]);
  assert.match(whatYouCanDo(claim("r", { youOweCents: 2500, provider: "Dr Lee" }))[0], /^If a bill from Dr Lee asks for more than \$25\.00/);
  assert.match(whatYouCanDo(claim("s", { insurer: "" }))[1], /^Call your insurer/);
});

test("a prescription's details in a line", () => {
  assert.equal(pharmacyLine({ drug: "Sertraline 50 mg", daysSupply: 30, fillDate: "2026-11-03" }, 2026), "Sertraline 50 mg · 30 days' supply · filled Nov 3");
  assert.equal(pharmacyLine({ daysSupply: 1 }, 2026), "1 day's supply");
  assert.equal(pharmacyLine({}, 2026), null);
});
