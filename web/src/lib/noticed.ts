import type { AiInsight, AiInsightKind, AiInsights, AiModelGuide, AiModelSuggestion } from "./types";

/*
 * What your assistant noticed (Body › What your assistant noticed) and the app's own data checks:
 * the words around them, kept pure so they're tested (npm test). The person's own: never shown
 * while viewing a share.
 */

export const KIND_LABELS: Record<AiInsightKind, string> = {
  TREND: "A trend",
  PATTERN: "A pattern",
  NUDGE: "Worth trying",
  CELEBRATION: "Going well",
  DATA: "Your data",
};

export const kindLabel = (kind: AiInsightKind): string => KIND_LABELS[kind] ?? "Noticed";

/** Who it's from: the model that wrote it, or the app's own checks (no AI). */
export function byline(i: Pick<AiInsight, "kind" | "model">): string {
  if (i.kind === "DATA" || !i.model) return "From the app's checks on your data (no AI)";
  return `Written by ${i.model}`;
}

/** Shown, newest first: those not put away, then those put away (for a while). */
export function shown(insights: AiInsight[], showPutAway = false): AiInsight[] {
  const live = insights.filter((i) => !i.dismissedAt);
  const away = insights.filter((i) => !!i.dismissedAt);
  const order = (a: AiInsight, b: AiInsight) => (a.kind === "DATA" ? 0 : 1) - (b.kind === "DATA" ? 0 : 1) || b.updatedAt - a.updatedAt;
  return [...live.sort(order), ...(showPutAway ? away.sort(order) : [])];
}

/** Body's row under the link: what's there now, or why nothing is coming, in one line. */
export function noticedLine(data: AiInsights | null | undefined): string {
  if (!data) return "Your assistant's notes on your data, and checks for gaps and slips";
  const { settings } = data;
  if (!settings.enabled && !settings.dataChecks) return "Off. Turn on notes from your assistant, or the app's own checks on your data";
  const live = data.insights.filter((i) => !i.dismissedAt);
  const fixes = live.filter((i) => i.kind === "DATA").length;
  const notes = live.length - fixes;
  const parts: string[] = [];
  if (notes > 0) parts.push(`${notes} ${notes === 1 ? "note" : "notes"}`);
  if (fixes > 0) parts.push(`${fixes} thing${fixes === 1 ? "" : "s"} to check in your data`);
  if (parts.length > 0) return parts.join(" · ");
  if (settings.enabled && data.waiting) return data.waiting;
  return "Nothing new: it looks again every few hours";
}

/** Where it's written and whether that leaves the server, plainly. */
export function whereLine(data: Pick<AiInsights, "model" | "cloud">): string {
  if (!data.model) return "";
  return data.cloud
    ? `Written by ${data.model}, in a company's cloud: a summary of the features you allowed goes there every few hours.`
    : `Written by ${data.model}, on a machine your server's admin (or you) runs: nothing goes to a company's cloud.`;
}

/** The model suggestions for about this much memory (GB), smallest machine first. */
export function suggestionsFor(guide: AiModelGuide, memoryGb: number): AiModelSuggestion[] {
  const fits = guide.tiers.filter((t) => tierGb(t.memory) <= memoryGb);
  return (fits.length > 0 ? fits[fits.length - 1] : guide.tiers[0])?.models ?? [];
}

/** "12–16 GB" → 12; "About 8 GB" → 8; "32 GB or more" → 32. */
export function tierGb(memory: string): number {
  const m = memory.match(/\d+/);
  return m ? Number(m[0]) : 0;
}

/** "ollama pull qwen3.5:9b". */
export const pullCommand = (s: Pick<AiModelSuggestion, "pull">): string => `ollama pull ${s.pull}`;
