import { Factory } from "lucide-react";
import { api } from "../lib/api";
import { shiftDate } from "../lib/format";
import type { FoodDay, FoodEntry, Processing } from "../lib/types";
import { Card, errorToast, useLoad, type MenuItem } from "../components/ui";
import { Meter } from "../components/charts";
import { F, useFields, useFoodNumbers } from "../lib/fields";
import { PROCESSING, fromText, processingLabel, shareText, ultraPercent } from "../lib/processing";

/** Whether the ultra-processed share shows: its field is on, and amounts of food show. */
export function useProcessing(): boolean {
  const { has } = useFields();
  const numbers = useFoodNumbers();
  return numbers && has(F.FOOD_PROCESSING);
}

/**
 * "How processed": the share of the day's calories, and the last seven days', that came from
 * ultra-processed foods (NOVA group 4). A description of what was eaten, never a score; calories
 * whose processing couldn't be told are said as such, never counted as not ultra-processed.
 */
export function ProcessingCard({ day }: { day: FoodDay }) {
  const week = useLoad(() => api.processed(shiftDate(day.date, -6), day.date).catch(() => undefined), [day.date, day.entries.length]);
  const today = day.processed;
  const pct = ultraPercent(today);
  const said = shareText(today);
  const weekSaid = shareText(week.data?.total);
  const guessed = (today?.guessedCalories ?? 0) > 0;
  return (
    <Card id="processed" title="How processed" icon={<Factory size={18} />}>
      {day.entries.length === 0 && <p className="muted small">Once you log food, this shows how much of it was ultra-processed.</p>}
      {day.entries.length > 0 && said == null && <p className="muted small">None of today's foods could be told yet. Set one from its menu: How processed.</p>}
      {said != null && pct != null && (
        <div className="form-stack" style={{ gap: 8 }}>
          <div className="big-number">{pct}%<small>ultra-processed</small></div>
          <Meter value={pct} max={100} color="var(--c2)" label="Share of calories from ultra-processed foods" />
          <p className="muted small">Today, {said} came from ultra-processed foods.{guessed ? " Some are a best guess from the food's name." : ""}</p>
        </div>
      )}
      {weekSaid != null && (week.data?.days.length ?? 0) > 1 && <p className="muted small">Over the last 7 days: {weekSaid}.</p>}
    </Card>
  );
}

/** A food's processing, briefly, for under its name: "Ultra-processed (from its ingredients)". */
export function processingNote(e: { processing?: Processing; processingFrom?: FoodEntry["processingFrom"] }): string | null {
  const label = processingLabel(e.processing);
  if (!label) return null;
  const from = fromText(e.processingFrom);
  return from ? `${label} (${from})` : label;
}

/** "How processed" in an entry's menu: the person's own say, remembered on the food for next time. */
export function processingMenu(entry: FoodEntry, onChanged: () => void): MenuItem {
  return {
    label: "How processed",
    icon: <Factory size={18} />,
    items: PROCESSING.map((p) => ({
      label: (entry.processing === p.value ? "✓ " : "") + p.label,
      onSelect: async () => {
        try { await api.changeEntry(entry.id!, { processing: p.value }); onChanged(); } catch (err) { errorToast(err); }
      },
    })),
  };
}
