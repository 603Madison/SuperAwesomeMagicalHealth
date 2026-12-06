# Backlog

Ideas and follow-ups, in no fixed order. An item leaves this file when it ships (its release notes
say so) or when we decide against it.

## Ultra-processed food: what share of your calories

Out of the foods someone has eaten, find the ones that count as ultra-processed, and say what
percentage of their calories those make up (for a day, a week and the period in a report).

What we know:

- The usual scale is **NOVA** (group 1 unprocessed or minimally processed, 2 culinary ingredients,
  3 processed, 4 ultra-processed). "Ultra-processed" is group 4.
- Open Food Facts publishes a NOVA group for many packaged foods (its `nova_group`). It is an
  opt-in lookup here and English-only, so it can't be the only source. USDA FoodData Central has no
  NOVA group, and custom foods and Mealie recipes have none either.
- So a food's group will often be unknown. Plan for three states, not two: ultra-processed, not, and
  **not sure**. The percentage should say how much of the calories it could place ("of the 82% of
  your calories we could tell…"), never treat unknown as not-ultra-processed.

Open questions to settle before building:

- Where a group comes from, in order: what the person set on a food themselves, the group saved
  with a food found through Open Food Facts, then a local best guess from the ingredient list or the
  food's name (a short, public rule list kept on the server, so nothing leaves it). Is the guess
  worth showing, or only the first two?
- Whether to let the person correct any food's group (and remember it for next time).
- Where it shows: a line on Food's day and week, a card in Trends, a section of the doctor report,
  and an insight. Each new place needs its layout id and a `Fields` key (optional input) per
  CLAUDE.md.
- Wording: plain and calm, never moralising or a "good/bad" score; it's a description of what was
  eaten, and says so. Nothing that reads as advice to eat less, and never gendered or assuming.

Privacy and rules to keep: no new way out unless a lookup is added (then a `DataPath`, a gate and a
`Privacy.kt` entry); the classification is computed from data already on the server; it is the
person's own and goes in reports and exports only as numbers, like the rest of Food.

## Smaller follow-ups

- A low-heart-rate emergency rule for the alarm (alongside the high-rate ones).
- More standard Bluetooth health devices: cycling speed and cadence (CSC), running speed and
  cadence (RSC) and fitness machines (FTMS).
- Per-person keys, phase 2: measurements, food, vitals, habits, check-ins and the day cache aren't
  covered by a person's own key yet.
- An Android Baseline Profile for faster start-up.
- Trying R8 minification on the release build, to shrink the APK.
- Reports: when only Medications is picked in the section picker while Hormone therapy is on, the
  hormone lab results appear nowhere (the section hooks don't see which sections were asked for).
