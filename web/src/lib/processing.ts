// How processed foods are (NOVA) and the share of calories from ultra-processed ones: plain words, never a score.

import type { Processing, ProcessingFrom, ProcessedShare } from "./types";

export const PROCESSING: { value: Processing; label: string; hint: string }[] = [
  { value: "UNPROCESSED", label: "Unprocessed or minimally processed", hint: "Fruit, vegetables, eggs, plain milk, rice, fresh meat" },
  { value: "CULINARY", label: "Cooking ingredient", hint: "Oil, butter, sugar, salt, honey" },
  { value: "PROCESSED", label: "Processed", hint: "Made with those: bread from a bakery, cheese, tinned beans" },
  { value: "ULTRA_PROCESSED", label: "Ultra-processed", hint: "Made with additives or ingredients not used at home" },
];

export const processingLabel = (p: Processing | undefined) => PROCESSING.find((x) => x.value === p)?.label;

/** Where a food's processing came from, said briefly; null for the person's own say. */
export function fromText(from: ProcessingFrom | undefined): string | null {
  switch (from) {
    case "OPEN_FOOD_FACTS": return "from Open Food Facts";
    case "INGREDIENTS": return "from its ingredients";
    case "NAME": return "a best guess from its name";
    default: return null;
  }
}

/** Ultra-processed calories as a whole percentage of the calories that could be told; null when none could. */
export function ultraPercent(share: ProcessedShare | undefined): number | null {
  if (!share || share.knownCalories <= 0) return null;
  return Math.round((share.ultraCalories / share.knownCalories) * 100);
}

/** How much of the calories could be told, as a whole percentage; null with no calories. */
export function coveragePercent(share: ProcessedShare | undefined): number | null {
  if (!share || share.calories <= 0) return null;
  return Math.round((share.knownCalories / share.calories) * 100);
}

/** "40% of calories" or "40% of the 82% of calories that could be told"; null when nothing could be told. */
export function shareText(share: ProcessedShare | undefined): string | null {
  const ultra = ultraPercent(share);
  const coverage = coveragePercent(share);
  if (ultra == null || coverage == null) return null;
  return coverage >= 100 ? `${ultra}% of calories` : `${ultra}% of the ${coverage}% of calories that could be told`;
}

/** Adds shares up (a week's days). */
export function sumShares(shares: ProcessedShare[]): ProcessedShare {
  return shares.reduce(
    (a, b) => ({ calories: a.calories + b.calories, knownCalories: a.knownCalories + b.knownCalories, ultraCalories: a.ultraCalories + b.ultraCalories, guessedCalories: a.guessedCalories + b.guessedCalories }),
    { calories: 0, knownCalories: 0, ultraCalories: 0, guessedCalories: 0 },
  );
}
