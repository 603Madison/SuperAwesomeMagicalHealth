# SuperAwesomeMagicalHealth

<a href="https://603madison.github.io/SuperAwesomeMagicalHealth/"><img src="docs/images/get-it-on-fdroid.png" alt="Get it on F-Droid" height="80"></a>

Your own health server. Wearables (Colmi rings, Pebble, Garmin, anything in Health
Connect or Gadgetbridge) send heart rate, HRV, sleep, steps and workouts in through the phone app;
you log food, water, weight and how you feel; and the server turns it into Oura-style
**readiness, sleep and activity scores** against your own baseline, with plain-English insights,
trends, stress and resilience, and calorie targets. Turn on what else you want to keep track
of: **mood and mental health**, **your cycle** (and pregnancy, after a birth, perimenopause and
menopause), a **bladder and bowel diary**, **medications** with reminders, **blood pressure and
glucose**, **symptoms and migraines**, **habits**, **hormone therapy** and **appointments**. Get
a **weekly digest**, make a **report for your doctor**, and let someone who cares for you **see
what you choose**. Everything stays on your server, encrypted there.

It's part of the SuperAwesomeMagical family (Music, Weather, Cockpit Manager) and looks like it:
Lexend, rounded cards over a soft glow, and the **Aurora** theme (purple and green) by default,
with Violet, Ocean and Ember, light and dark.

- **Server** (`server/`): Kotlin and Ktor with SQLite, in one container for Podman or Docker.
  Signs people in with **Authentik** (or any OpenID Connect provider), with a local
  **break-glass admin** that always works.
- **Web app** (`web/`): React, served by the server: every feature, Trends, Reports, Devices,
  Settings and Admin, with reminders by browser notification.
- **Android app** (`android/`): logs food (with barcode scanning), weight, workouts, mood,
  periods, toilet trips and doses (with reminders), shows your days and trends, and carries data
  from your wearables to the server.
- **Pebble watch app** (`pebble/`): today's scores, and one-tap mood, water, coffee, bathroom,
  doses, habits, hot flashes and symptoms.
- **AI connector** (MCP): bring your data to the AI of your choice, to ask about it, spot
  patterns, log meals by chat, and troubleshoot device syncs.

## Before you start: HIPAA, and what you put in

**This app isn't covered by HIPAA and isn't HIPAA compliant.** HIPAA applies to healthcare
providers, health plans and the companies working for them, not to an app you run for yourself,
and no software is "HIPAA approved". SuperAwesomeMagicalHealth follows HIPAA's security
safeguards where it can (the whole database encrypted on disk, admins can't read anyone's data, a list of
everywhere data goes), but it's open-source software you or someone you trust runs, with no
warranty. **Use your best judgement about what you're comfortable putting in it.** If you run it
for other people, you're responsible for keeping their data safe. See [TERMS.md](TERMS.md) and
[PRIVACY.md](PRIVACY.md).

## What it does

**Scores, the Oura way.** Each is 0–100, made of contributors that each score 0–100 and say what
they're based on, measured against *your* usual rather than a population average:

- **Readiness**: resting heart rate and HRV against your two-week baseline, body temperature,
  last night's sleep, your sleep balance over two weeks, yesterday's activity, your training
  load, and when in the night your heart rate bottomed out.
- **Sleep**: total sleep against your goal, efficiency, restfulness, deep and REM sleep, how
  long you took to fall asleep, and timing.
- **Activity**: daily goals, moving every hour, weekly goals, training frequency and volume, and
  recovery days.

**Stress and resilience**: through the day, quarter hours are stressed, engaged, relaxed or
restored, from your heart rate and HRV against your own baseline (or your watch's own stress
readings); resilience is how well recovery (sleep, and calm time awake) has balanced stress over
two weeks, from limited to exceptional.

**Today** is calm: your scores, **Up next** (doses due, today's appointment, a routine), and
**For you**, a few insights that pick out what matters (a resting heart rate up 5 bpm, a short
night against your usual, sleep debt, protein behind for the time of day), each opening the page
it's about. When protein's behind, it suggests **meals you've actually eaten before** that would
help, for the meal that's coming up, with one-tap Add. Features with nothing logged yet wait in
one "Also today" card, and **+ Log** has every way to add something.

**Last 24 hours**: everything your devices recorded over the last day on one timeline: each night's
sleep stages, heart rate, blood oxygen, HRV, stress, breathing, skin temperature and steps, from all
your devices together or one at a time, with the night shaded across every chart.

**Body temperature**: a ring reads the skin of your finger, which runs a few degrees cooler than
the rest of you. Take your temperature with a thermometer now and
then and add it with **+ › Temperature** (in °F or °C, as your units are; also "Add a reading" on
Body's Temperature page and the Vitals temperature card), or let a Bluetooth thermometer send it.
A temperature in a Feeling ill check-in counts as a reading too. Once there are 5 readings on 3
different days, Body's temperature card can show your **likely body temperature** beside the ring's:
"Likely body temperature: 98.1 °F", estimated from your ring using your own readings, with how far
off it can be (±). It learns the night and the day separately when your readings cover both,
leaves out fevers and workouts, and follows each new reading; a new ring starts over unless you
keep the old one's adjustment. It's off until you turn it on, it's always called an estimate, it's
never saved as a reading, and no alert ever uses it: only a thermometer's own reading counts as a
fever.

**Health alerts**: a heads-up when your readings look out of the ordinary for you, worth a doctor's
look, or urgent. It watches for a heart rate that stays high at rest (above 120 by default, for
10 minutes, not while walking or working out) or low while awake, an **irregular rhythm** from a
chest strap's beat-to-beat timing, blood oxygen that stays low awake or dips night after night, and
the **signs of coming down with something** (resting heart rate up, HRV down, temperature and
breathing up together, against your own usual, allowing for the cycle). Each says how soon to act
and what else it could be; anything that could need care now says when to call emergency services.
They come to the phone as notifications (and the browser, if you turn that on), sit at the top of
Today, and turn into questions for your next appointment. You set the lines. They're a heads-up
from consumer devices, never a diagnosis: if you feel unwell, trust that over any reading.

**Compare devices**: two devices' nights side by side (a ring against a chest strap, say), over
only the minutes both were measuring: sleep and its stages, bedtimes, heart rate overnight and its
lowest, HRV, blood oxygen, breathing, temperature and steps, with how far apart they read on
average and how steady that is. A good way to learn how far to trust a cheap ring.

**Where your data goes** (Settings): every way anything about you can leave your server (the food
database, the weather, Mealie, the assistant, AI connector links, webhooks, browser notifications,
the weekly email, shares, Home Assistant, signing in): who's at the other end, what goes and when,
with a switch to pause each one for yourself. Everything else stays put, and the apps load nothing
from anywhere else (no fonts, trackers or adverts). The guided meditations' voices were recorded
once, ahead of time, and are played from your own server: no voice service is ever contacted.

**Food**: search your own foods and [USDA FoodData Central](https://fdc.nal.usda.gov) (everyday
foods and US packaged foods: kept on your server, so searches and scans never leave it, or asked
online with a free key from [api.data.gov](https://api.data.gov/signup/); both set in Admin › Food
search; [Open Food Facts](https://openfoodfacts.org) can fill in where USDA has nothing, if the
admin turns it on), scan barcodes,
quick-add calories, make your own foods, copy yesterday's breakfast, bring in your
[Mealie](https://mealie.io) recipes and the day's meal plan (connect it in Settings › Connections & privacy
with an API token; each recipe's nutrition comes along, per serving), and track water and
**drinks**: caffeine (and how much is likely still in you at bedtime) and alcohol, with how both
went with your sleep and HRV. Calorie
targets come from your resting energy (Mifflin–St Jeor, with the female or male formula, or the
average of both, as fits your body), your devices' active calories, and the weight change you're
aiming for. **Vitamins and minerals** come along with foods that carry them (USDA, Open Food Facts, or
your own foods' "More nutrients"), and go to Health Connect with your food. Food shows fibre,
sodium, iron, calcium, vitamin D, potassium and 22 more against adult reference intakes (the US
Dietary Reference Intakes, with the same female, male or average values as your calorie formula,
and more folate, iron and iodine in pregnancy), says how many of the day's foods came with any, and
never counts a missing value as none. Set your own targets in Settings, chart any of them in
Trends, and hide them all in What to record. In eating-disorder recovery none of these numbers
show.

**Two devices, one set of numbers**: when a ring and a watch (say a Colmi ring and a Pebble
Time 2) both measure something, the server works out its own number from both: steps from
whichever counted more each quarter hour, so nothing is counted twice; heart rate merged in time;
HRV, blood oxygen and temperature weighted to the ring at night and each compared with its own
usual, so a finger and a wrist combine fairly; and sleep timed by what they agree on, with stages
from the device that knows them (and if the ring's battery runs out at 3 am, the watch carries
the rest of the night). Anything from two devices says so: tap **From 2 devices** to see each
one's value and how they were combined, or choose one device for that reading. Sending the same
data again is harmless.

## What you're tracking

Pick the **conditions and goals** you live with or want to work on (overactive bladder, IBS,
endometriosis, PCOS, ADHD, autism, depression, high blood pressure, diabetes, transition,
pregnancy, losing weight, sleeping better… or your own), and the apps turn on the features and
the fields within them that fit, so you see what helps you and nothing else. Every field can
still be shown or hidden by hand, with a note of which condition brought it.

## Make it yours

- **Arrange any screen**: the Arrange button at the top of each screen moves its sections up and
  down and hides the ones you don't use, and "Put back as it was" undoes it. Saved on your server,
  so Today, its quick actions and your list of features look the same on the phone and the web.
- **Quick actions**: Today shows a few for the features you use; the rest are under More, and
  you choose which.
- **Leave out what you don't track**: every detail field can be hidden, and so can water
  (Settings › What you're tracking › Features, under Food), which takes it off Today, Food, insights, the digest, the
  watch and the rest. What you've logged stays, and comes back if you turn it on again.

## Features you turn on

Settings › What you're tracking › **Features**: each person picks what they use. Activity, sleep, food and body are on
to start. These are opt-in, each entry sealed on its own (AES-GCM) inside the encrypted
database, and shown to an AI connector only if the person says so when making its link:

- **Mind**: log mood (with energy, anxiety, feelings and what it's about) as often as you like,
  and see a month of it with **what seems to help** (mood after good nights, on workout days,
  after calm practice). **Calm tools**: box, 4-7-8 and coherent breathing, 5-4-3-2-1 grounding
  and a quiet timer. **Check-ins**: the PHQ-9 (depression) and GAD-7 (anxiety) questionnaires,
  scored and charted over time. A private **journal** with prompts, gratitude lists and CBT
  thought records. **I need support** is always one tap away, with the support lines your admin
  sets (988, Trans Lifeline, Samaritans and others to start), and it opens by itself if a
  check-in's answers call for it.
- **Cycle**: periods, symptoms, pain, ovulation tests, mucus and basal temperature. Averages,
  the next period with a likely range and confidence, the estimated fertile window, and ovulation
  confirmed by a sustained temperature rise from your ring or basal temperature. Readiness
  understands that a warmer, faster heart after ovulation is normal. As much detail as you want:
  products used, clots, colour, where it hurts, mood, energy, libido, sex, cervix, LH and
  pregnancy tests, discharge, and **your own symptoms, moods and fields**. Your own cycle and
  period lengths, reminders before a period and when it's late, and **neutral wording** that
  leaves out fertility talk.
- **Bladder & bowel**: one-tap diary of toilet trips, leaks, bowel movements and pad changes,
  with urgency, leak size, triggers and the Bristol scale; night-time trips from your recorded
  sleep; patterns worth knowing; a guided **pelvic floor exercise**; and a printable **3-day
  bladder diary** for your doctor. Then **every detail you want** for an accident: what came
  out, what you were doing, whether you felt it coming and how long you had, whether you made
  it, where you were, **how full the pad or brief was** (dry to leaked through), its weight (and
  so how much was lost), changed clothes or bedding, sore skin, signs of an infection (with a
  nudge to see someone), wet nights, catheters, your own tags and fields. **Is it getting better
  or worse?** The last four weeks against the four before, week by week. **Bladder training**
  with reminders that space out over time, and weekly check-ins on how much it bothers you.
  **What you're wearing**: "Wearing now" says what's on, for how long and how full it is, with the
  accidents since it went on; an accident logged then goes in it. A **change** is one step (what
  came off and how it was, what went on), and the day reads product by product, each with the
  accidents while it was on. Each product's usual wear time, how full it tends to be and how often
  it leaks through; and an optional discreet "Time for a check".
- **Supplies**: the pads, briefs, diapers, bed pads, reusable underwear, catheters, wipes and
  period products you have on hand, counted down as you log changes, with how long they'll last
  and a reminder before you run out.
- **Medications**: medications and supplements on daily, weekly, every-few-days or as-needed
  schedules; Take and Skip, reminders (again if a dose isn't marked; refills), adherence, doses
  left, **injection and patch site rotation**, and **lab results** charted over time.
- **Symptoms & pain**: symptoms with severity, body areas, triggers and what helped, and
  **migraines** with aura, timing and medication. What went with them in your own data: short
  nights, stressful days, caffeine, alcohol, your cycle, and falling **air pressure** (from
  the US National Weather Service, for the ZIP code you set, if the admin allows it).
  **Feeling ill** tracks a cold, flu or COVID day by day: what you feel, home tests, what
  helps, and what your thermometer and wearables noticed. It says which of the three it looks
  most like and why (never a diagnosis: only a test can tell COVID and flu apart), the stage
  it's usually at by now, how it's going, when most people feel better and what often comes
  next, from CDC and NHS guidance. When to get help is always on the page, and it nudges you to
  call a doctor when it runs longer than usual or gets worse after getting better, or early if
  you may be at higher risk.
- **Hormone therapy**, of any kind: hormone medications with how long you've been on them and
  every **dose change**, your **levels against the target ranges your clinician set**, and when
  labs are next due.
- **Appointments**: who, when and where, reminders before, **questions to ask** (suggested from
  what you've logged since the last one, from every feature that's on), and notes afterwards. A
  **video visit link** (paste the link, or the whole invitation) puts **Join** on the card, in
  Right now from 15 minutes before, and on the reminder, saying where it goes ("Opens zoom.us").
  The link is yours alone: never shared, never in reports, exports, digests or anything the AI sees.
- **Autism & ADHD**, in Mind, in your words: **about me** (senses you avoid or seek, how you
  like to communicate, what helps, accommodations, warning signs, interests and stims) to show
  people who support you; times things got **too much** (overwhelm, meltdowns, shutdowns) with
  triggers and what helped; an **energy budget** and social battery; check-ins on
  masking and executive function; a **focus timer** and body doubling that learn how long things
  really take; **routines** as checklists; **communication cards** for when talking is hard; a
  calm mode; and patterns, with a gentle note if burnout looks to be building.
- **Transition**, whatever it means to you, at your pace: pronouns, **milestones** (social,
  legal, medical, voice) with checklists for documents, changes you notice, hair removal, and
  moments of **euphoria** and dysphoria. With hormone therapy, it shows how long you've been on it.
- **Voice training**, free, in Transition: choose lighter and brighter, deeper and fuller, or
  exploring; record a starting point; then a guided programme (8 units, 27 lessons) through
  vocal health, warm-ups, pitch, resonance, vocal weight, intonation and into everyday speech,
  with **live feedback while you practise**: your pitch against your target range, resonance
  (darker to brighter), vocal weight, intonation and loudness, plus tones to match. Everything
  is listened to on your own device; recordings are optional and never leave it. Streaks,
  weekly progress against your starting point, gentle reminders, rest days, and vocal-health
  guidance throughout (a speech therapist is always worth seeing for pain or hoarseness).
- **Progress photos**, for transition, weight or anything else: albums and poses, a ghost of the
  last photo to line up the next one (in the phone app), and side-by-side comparisons with the
  weight and time on hormones then. Encrypted, stripped of location and camera details, **never
  shown to AI**, and shared only if you share Photos.
- **Life stages**, with the cycle: **pregnancy** (week, due date, a kick counter, a contraction
  timer that knows the 5-1-1 pattern), **after a birth** (feeds, and the **EPDS** check-in in
  Mind), **perimenopause** and **after menopause** (hot flashes, months since the last period;
  predictions widen or pause to suit).

And two that aren't private, so they're encrypted with the rest of the database but not sealed on their own:

- **Blood pressure & glucose**: from Bluetooth monitors and meters through the phone app, Health
  Connect, or by hand; categories, your own targets, time in range and an A1c estimate.
- **Habits**: ticked by hand or by what's already recorded (steps, sleep, water, a mood logged,
  every dose taken, no alcohol…). Streaks count **weeks** that reach your aim, so a rest day never
  breaks one.

## Reminders, the weekly digest, and sharing

- **Reminders** come to the phone (they work offline), to browsers (web push, with Taken and
  Snooze), to the watch, and to webhooks: doses (again if not marked, and "missed" for webhooks),
  refills, habits and appointments, with quiet hours and **no medication names on a locked
  screen** unless you want them.
- **The weekly digest**: your week against the one before, on the day and hour you choose, in the
  apps and by email (the admin sets up mail; private features go in the email only if you say).
- **Sharing**: let another account on your server (a partner, a parent, a carer) **see** the
  features you pick, read-only. They switch to "Viewing Alex" and can't change anything; you can
  see when they last looked and stop sharing any time.

## Reports, export, webhooks and Home Assistant

- **A report for your doctor**: a PDF for the dates you choose. The first page gives the period,
  what's worth a first look and a contents list; then each feature in turn, with averages set against
  the days before, charts and what changed, the app's heads-ups, vitals with temperature, and lab
  results (from your own entries and from connected medical records) shown once with their ranges;
  private features only if you tick them.
- **Export everything**: CSV files, and a FHIR R4 bundle for health record systems.
- **To other apps**: the phone app can write weight, body fat, blood pressure, glucose, water,
  food and workouts to **Health Connect** (you pick which), where Samsung Health, MyFitnessPal,
  MyNetDiary and Google Fit read them. Workouts and weight also export as **FIT** files for
  Garmin Connect, Strava and others. Body measurements (waist, hips, chest…) chart with weight.
- **Webhooks**: the server calls a URL when something happens (morning scores ready, readiness
  low, a dose due or missed, blood pressure high, glucose low, a device's battery low…), signed
  with HMAC. Home Assistant's webhook trigger works as it is, and a **Home Assistant key** reads
  today's numbers for REST sensors: see [docs/home-assistant.md](docs/home-assistant.md).

## The Pebble watch app

`pebble/` has a native app for the Pebble Time 2 and other Pebbles. It shows today's scores and
logs mood, water, coffee, bladder and bowel, doses, habits, hot flashes and symptoms in one tap.
Install the `.pbw` from a [release](https://github.com/603Madison/SuperAwesomeMagicalHealth/releases),
open its settings in the Pebble app, type your server's address and sign in. Taps made while the
server is unreachable wait on your phone and send later. See [pebble/README.md](pebble/README.md).

## Offline, and on satellite

The phone app keeps working with no connection, and uses satellite data (T-Mobile's T-Satellite,
and other carriers' direct-to-phone satellite data) carefully.

- **Logging works offline.** Everything in **+** (food, drinks and water, mood and check-ins, doses,
  symptoms, weight, blood pressure and glucose by hand, bladder and bowel, habits, meditation and
  calm sessions, energy, cycle days and the rest) is kept on the phone first, sealed with the
  phone's keystore, in the order it was logged. Today shows it straight away, marked "waiting to
  send", and it goes to your server in that order once there's a connection (to the main, if you
  have two servers). Each carries its own key, so sending it again after a lost answer never makes
  it twice. While a sign-in is waiting for your own key, it waits too.
- **Today, Body (24 hours and the week), Care and your medications** show the last copy the phone
  saw, with "Offline · as of 2:14 PM", instead of an error. The copy is sealed with the phone's
  keystore, only ever your own (never a share you're viewing), never kept while your own key is
  locked on that phone, and deleted when you sign out.
- **The most urgent readings are checked on the phone** when your server can't be reached: a
  racing heart at rest (from a chest strap, or two devices agreeing), blood oxygen of 88% or under
  at rest, 180/120 or more from a cuff, glucose under 3.0 mmol/L (54 mg/dL) from a meter, and a
  thermometer's 40 °C or more (or 35 °C or under), using the server's own thresholds (the alerts you've turned on). The
  emergency alarm sounds as it would for your server's alert; when the server sees the same thing
  later, it doesn't sound again.
- **Satellite and other slow links: low-data mode.** The app says it's made for constrained
  satellite networks (Android 16 and later list it among the satellite-ready apps), and on a
  satellite, bandwidth-constrained or very slow link it sends only what matters: what you log,
  doses, device readings (gzipped), alerts and key approvals. Meditation recordings, progress
  photos, medical records and claims updates, Body's year and food database searches wait for a
  faster connection, each with a calm note and "Do it anyway" where it makes sense. You shows
  "Low-data mode (satellite)" while it's on.

## Getting the app

**With F-Droid** (and updates from then on): open
[the F-Droid page](https://603madison.github.io/SuperAwesomeMagicalHealth/) on your phone and tap
**Add to F-Droid**, or in F-Droid go to Settings › Repositories › **+** and add

```
https://603madison.github.io/SuperAwesomeMagicalHealth/fdroid/repo?fingerprint=0E7544D531E710F53AA540D01256556AD42A62D7ABDC64CF0424339FFBEBB580
```

Then install SuperAwesomeMagicalHealth from it. The repository's fingerprint is the app's own
signing key, so it's the same app as the APK on each
[release](https://github.com/603Madison/SuperAwesomeMagicalHealth/releases), which you can also
install directly. Every release updates the repository (`.github/workflows/fdroid.yml`).

## Running it

The image is `ghcr.io/603madison/superawesomemagicalhealth`. Everything it keeps is in `/data`
(readable only by the server's own user):

| | |
|---|---|
| `samh.db` (and `samh.db-wal`, `samh.db-shm` while it runs) | The database: everyone's accounts and health data, **encrypted whole** (see [Encryption at rest](#encryption-at-rest)) |
| `secret.key` | The server's key, made at the first start. Without it nothing can be read: **keep a copy somewhere safe, apart from your backups** (or `secret.key.sealed`, see below) |
| `photos/` | Progress photos, each sealed (encrypted) with that key |
| `backups/` | Automatic encrypted backups, if they're on and no other folder is set ([Backups](#backups)) |
| `usda-foods.db` | USDA's public food list, if it's kept on the server (below) |
| `samh.lock` | Empty: stops two servers using the folder at once |
| `samh.db.unencrypted` | For a week after a server with an unencrypted database (from before encryption) is updated (below), then shredded |

Keeping USDA's food list on the server (Admin › Food search) adds `usda-foods.db` there: about 4 MB
for everyday foods, or about 105 MB with packaged foods (about 214 MB is downloaded for that, to a
temporary file in `/data` that's removed after). It's public data, so it isn't encrypted; and it's
a copy anyone can download again, so backups leave it out.

### Podman (Quadlet, the systemd way, shows in Cockpit)

```bash
mkdir -p ~/.config/containers/systemd
cp deploy/superawesomemagicalhealth.container ~/.config/containers/systemd/
```

```bash
systemctl --user daemon-reload && systemctl --user start superawesomemagicalhealth
```

```bash
loginctl enable-linger $USER
```

The first start logs the break-glass admin's password once:

```bash
journalctl --user -u superawesomemagicalhealth | grep -A3 "break-glass"
```

Then open `http://<server>:8090`, or better, put it behind an HTTPS reverse proxy (Caddy, nginx,
Traefik) and turn on **HTTPS only** (see [Security](#security)). `AutoUpdate=registry` lets
`podman auto-update` keep it current.

### Compose

```bash
cd deploy && podman compose up -d
```

(`docker compose up -d` works the same.) Set `SAMH_ADMIN_PASSWORD` in `compose.yaml` to choose the
break-glass admin's first password instead of reading it from the log.

### Updating

The phone app and the server go together: keep the server as new as the app (the app says so on
Today and in Settings when the server is older). With the Quadlet above:

```bash
podman auto-update
```

Otherwise, pull the image and start the container again:

```bash
podman pull ghcr.io/603madison/superawesomemagicalhealth:latest
```

```bash
systemctl --user restart superawesomemagicalhealth
```

(With Compose: `podman compose pull && podman compose up -d` in `deploy/`.) Your data in `/data`
stays as it is; the server brings its database up to date when it starts.

### Encryption at rest

The whole database is encrypted on disk, in SQLCipher 4's format (AES-256 with HMAC-SHA512, each
page and the WAL), with a key derived from `secret.key`. On top of that, the private features'
entries, saved sign-ins and photos are each sealed with that key (AES-256-GCM), as before.
Sorting and other scratch work stays in memory, and pictures are processed in memory, so nothing
readable goes to temporary files. Admin › Security says **Database encrypted · key from …**, or
why not.

**A server from before encryption** (one whose database is unencrypted) encrypts it the first
time it starts after updating, on its own, and only once it's sure (that start takes a little
longer: about 12 seconds for a 150 MB database): it checks there's room (the database's size
again, plus a margin), copies the
database into a new encrypted file beside it, checks the copy (SQLite's integrity check, and every
table's rows and their contents against the original), and only then swaps it in. The original is
kept as `samh.db.unencrypted` for 7 days in case anything's wrong (Admin › Security can shred it
sooner), then shredded. If anything fails before the swap, nothing about the original changes: the
server carries on with it unencrypted, says why in its log and on Admin › Security, and tries again
at the next start. A start that stopped part way (a power cut) is put right at the next one. To
keep a database unencrypted, set `SAMH_ENCRYPT_DATABASE=false` (an encrypted one stays encrypted).

**Where the key is, honestly.** By default `secret.key` sits in the data folder beside the
database. That protects copies of the database file on its own (a stray copy, a backup, a file
someone grabbed), but not the whole data folder: anyone with the folder has the key too. For the
folder alone to be useless, give the server a secret from somewhere else:

- `SAMH_KEY_FILE`: a file outside the data folder, such as a container secret (best), holding at
  least 32 characters, for example from `openssl rand -base64 48`.
- `SAMH_KEY`: the secret itself, in the environment (simpler, but anyone who can inspect the
  container can read it).

With either, the server keeps its key locked in `secret.key.sealed` (AES-256-GCM, with a key
stretched from your secret by PBKDF2) and shreds `secret.key`. From then on the server won't start
without that secret, and **if the secret is lost, so is everything**: copy `secret.key` somewhere
safe before you set it, and keep the secret with your other important passwords. To go back,
stop the server and run `samh-server unseal-key` with the secret still set, then unset it.

What this doesn't cover: a running server holds the key in memory, so anyone who can get into the
running server or its container can read what it can. Shredding overwrites a file before deleting
it, but SSDs and copy-on-write filesystems or snapshots (btrfs, ZFS) may keep old copies of
blocks: full-disk encryption on the host is what covers those, and is worth having anyway.

### Backups

Admin › Security › **Download an encrypted backup** gives one zip of everything: a consistent copy
of the database (encrypted), the photos (sealed) and a small `backup.json`. It's taken while the
server runs. Only this server's key opens it, and the key isn't in it, so keep `secret.key` (or
`secret.key.sealed` and your `SAMH_KEY_FILE`) safe separately. `usda-foods.db` is left out.

**Back up automatically** (Admin › Security, off until you turn it on) makes the same file
**daily** or **weekly**, at about 3 in the morning (the server's time), and keeps the last 7 (or
however many you choose) in `/data/backups`, or in a folder you set: another disk or a mounted
volume is safer, since a backup on the same disk goes if the disk does. Give the container that
folder (for example `-v /mnt/backup/health:/backups:Z` and the folder `/backups`; the server's user
must be able to write there: `podman unshare chown 1000:1000 /mnt/backup/health`, or
`sudo chown 1000:1000` with Docker). Before each
one it checks there's room for it, and makes nothing if there isn't; it writes to a temporary file
and renames it once it's whole, and it only ever removes its own files (`samh-backup-*.zip`).
Admin › Security shows when the last one was made, and in plain words why one wasn't. **Back up
now** makes one straight away. A night the server is off is made up the next night.

Copying the data folder while the server is stopped is a backup too (with the key in it, so keep
that copy as safe as the server).

To restore: stop the server, move the data folder aside (keep it until you're happy), and make a
new, empty one holding only the key (`secret.key`, or `secret.key.sealed` with `SAMH_KEY_FILE` set
as before) and the backup. Then, with Compose (in `deploy/`):

```bash
podman compose run --rm superawesomemagicalhealth restore-backup /data/samh-backup-2026-12-01.zip
```

(Or `samh-server restore-backup <file>` wherever the server runs.) Start the server, and delete the
zip from the folder. The restore checks the backup was made with this key, and that its database
opens and passes SQLite's integrity check before it's put in place; it never writes over a
database that's already there.

Data locked with someone's own key (Security › Lock my data with my own key) is in the backup as
it is: restored, it opens again only with one of their signed-in devices (their sign-ins are in the
backup) or their recovery key, never with the server's key alone.

### Two servers: a main and a standby (high availability)

Run a second server, and it keeps a copy of everything within seconds and takes over if the first
one stops. Nothing goes anywhere but your two servers.

- **The main** takes every change. **The standby** copies each one within a few seconds, shows
  everything (the web app says it's the standby, with a link to the main), and refuses changes:
  the phone app makes them on the main, or keeps them until it can.
- **If the main stops,** the standby waits (10 minutes by default; Admin › Server › High
  availability) and then becomes the main by itself. Phones carry on with the same sign-in, and
  everyone's own key works there too.
- **When the old main comes back,** it hears there's a newer main (from the other server, or from a
  phone that has seen it) and becomes the standby. If it took changes while the two couldn't reach
  each other, those are merged into the new main first: anything missing is added, and where both
  changed the same thing, the later change is kept. Admin › High availability lists each such
  conflict (which table and when, nothing of anyone's).
- **By hand,** either way: **Promote to main** on the standby, or **Make this the standby** on the
  main (the main hands over cleanly, so nothing is left behind), **Pause**, and **Unpair**.
- **After losing one completely,** install a fresh server with the same key and pair it as the
  standby of the one that's left: it copies everything back (photos too). Then promote it, if you
  want it to be the main again.

**Setting it up.**

1. Both servers need **the same key**, so the database, sealed data, photos and backups open on
   either. Before the standby's first start, copy the main's `secret.key` into its empty data
   folder (readable only by the server's user: `chmod 600`, owned by uid 1000 in the image); or,
   if you lock the key with `SAMH_KEY_FILE`, copy `secret.key.sealed` and use the same key file.
   The key is never sent between the servers; pairing checks they match and says what to do if
   they don't.
2. Put **both behind HTTPS**, each at its own address (the root of it, not a path), like
   `https://health.example.com` and `https://health2.example.com`, and set each one's
   `SAMH_PUBLIC_URL`. The servers only talk to each other over HTTPS. Keep both clocks right (NTP):
   their requests to each other expire after two minutes, and merging goes by when things happened.
3. On the main, Admin › Server › High availability › **Make this the main** shows a pairing code
   (10 minutes, once). On the standby, **Pair as standby** with the main's address and the code.
   **Everything on the standby is replaced by the main's.** It copies the whole database and the
   photos (it can pick up where it left off), then keeps up.
4. If people sign in with single sign-on, register the standby's address with your identity
   provider too (its redirect URI is in its Admin › Server), so sign-in works after a failover.

`deploy/compose.ha.yaml` runs two on one machine to try it; for real use, put them on different
machines (and disks).

**What to expect.**

- Changes reach the standby within a few seconds, not instantly: if the main stops suddenly, the
  last few seconds of changes are on it alone until it's back (then they're merged).
- The standby only reads. Signing in works there, but changes, the AI connector and anything that
  sends reminders wait for the main. Scheduled jobs (reminders, the weekly digest, records syncs,
  automatic backups, USDA updates) run only on the main.
- If both servers are running but can't reach each other for longer than the wait, both take
  changes until they can again; then the old main's are merged as above. A change both made to the
  same thing keeps the later one, so the other is lost (and listed). Set the wait longer, or turn
  automatic failover off, if your network between them drops often.
- Both must run the same version. Update the standby first: copying waits (and says so) until
  the main is updated too, then goes on by itself.
- USDA's food list kept on the server (`usda-foods.db`) isn't copied: download it on the standby
  when it becomes the main (Admin › Food search). Each server keeps its own backups folder.
- Settings › Where your data goes lists "Your other server" for everyone: it holds everything,
  kept the same way (sealed parts stay sealed, and it's encrypted on its disk). It can't be paused
  for one person, because it's the server's own copy.

### Lost the admin password?

```bash
podman exec superawesomemagicalhealth /opt/samh/bin/samh-server reset-admin-password
```

This sets a new password for the break-glass admin straight away (and turns its two-factor off).
It's only for the break-glass admin, and only on the server itself: whoever can run commands there
owns the box anyway. Everyone else's password is reset from Admin › People, with a link they finish
themselves.

## Security

Built to HIPAA's Security Rule technical safeguards as good practice (it isn't covered by HIPAA,
and isn't HIPAA compliant: see [above](#before-you-start-hipaa-and-what-you-put-in)).

- **HTTPS only** (Admin › Server, or `SAMH_HTTPS_ONLY=off|warn|on`). Every server starts at
  **warn**, upgrades included: plain HTTP is still answered, but Admin › Server says when some
  requests last reached the server over it (and whether from a home-network or outside address),
  the log says so once a day, and sign-ins made over it are marked in the person's access history.
  Once Admin › Server says **Ready to turn on** (a day with no plain HTTP), turn it **on**: plain
  HTTP is then sent to the https address (pages) or refused (everything else). Admin only lets you
  turn it on from a page that reached the server over HTTPS, so it can't lock you out: behind a
  reverse proxy, set `SAMH_PUBLIC_URL=https://…` and `SAMH_TRUST_PROXY=true` first (otherwise
  every request through the proxy looks like plain HTTP). In every mode, browsers are told to keep
  to HTTPS for a year (HSTS) on HTTPS answers only, and cookies are `Secure` whenever the request
  is HTTPS (always `HttpOnly` and `SameSite=Strict`). Requests from the server's own machine
  (health checks, an SSH tunnel) always work. With HTTPS only on, **Take plain HTTP from
  home-network addresses** (`SAMH_HTTP_ON_HOME_NETWORK`) is for a device that can't do HTTPS:
  plain HTTP isn't encrypted, so anyone else on the network can read passwords and health data on
  the way (and in a container, every visitor can look like a home-network address).
  `SAMH_ALLOW_HTTP=true` takes plain HTTP from anywhere, for development and tests only.
- **Two-factor sign-in** (Settings › Security) for accounts with a password: any authenticator app
  (6-digit codes), with ten one-time recovery codes. Single sign-on relies on its provider's, and
  a sign-in through SuperAwesomeMagicalOrchestrator is trusted the same way (no code asked; it's in
  the access history as such).
  **Admin › Require two-factor for everyone with a password** (`SAMH_REQUIRE_TWO_FACTOR`, off by
  default) asks people without it to set it up at their next sign-in.
- **Passkeys** (Settings › Security › Passkeys, and You › Security on the phone) for accounts with a
  password: sign in with your fingerprint, face or screen lock instead of the password and code. A
  passkey counts as two-factor (the device checks it's you), so it also meets **Require
  two-factor**; the password and code (or a recovery code) still work as the way back in, and
  removing the last passkey is fine. Adding one asks you to confirm it's you first. Passkeys are tied
  to the host of `SAMH_PUBLIC_URL` (a name, not an IP address) and need HTTPS in the browser;
  single sign-on accounts use their provider's. The web page offers them wherever the browser can;
  the Android app on Android 14 and later (its own Credential Manager, no Play services), once the
  server names the app's signing certificate (below).

  **For the Android app**, the server publishes `/.well-known/assetlinks.json` with the app's
  package and the SHA-256 fingerprint of the certificate it's signed with, from
  `SAMH_ANDROID_CERT_SHA256`; without it, that file is a 404 and the phone won't let the app use
  the server's passkeys (it says so). The official image carries the release APK's fingerprint (the Release
  workflow reads it from the signed APK). To set it yourself, take the SHA256 line of
  `keytool -list -v -keystore release.jks -alias health` (the release key), or the F-Droid
  repository's fingerprint above, which is the same signing key, written as pairs: `0E:75:44:…`.
  For a fork with another package name, also set `SAMH_ANDROID_PACKAGE`. The file must be reachable
  at `https://<your public host>/.well-known/assetlinks.json` from the internet for Android to
  check it.
- **New accounts**: **Admin › People › Add a person** takes no password. It gives a link to pass on
  (and emails it, if mail is set up and you give an address), and the person chooses their own
  password with it. It works once, for three days.
- **Password resets**: admins never set or see anyone's password, and can't turn anyone's two-factor
  off. **Admin › People › Start a password reset** makes a link that works once, for a day (emailed
  to the person too if mail is set up and they've given an address), to pass on in person; the person
  chooses their own new password with it, and with two-factor on, they need a code from their app or a
  recovery code too, so the link alone gets nobody in. If they've lost their two-factor as well, the
  admin says so, and they set it up again before anything else. Finishing signs them out everywhere.
  Starting one is in their access history and on Today (and the phone app's notifications); so is
  finishing. Single sign-on accounts reset their password at their provider.
  `reset-admin-password` (below) is different: it's run on the server itself, sets the break-glass
  admin's password at once and turns its two-factor off. Whoever can run it owns the box, which is
  where the trust ends.
- **Access history** (Settings › Security): your sign-ins (and wrong passwords), sign-outs, new
  devices and keys, two-factor and password changes, who looked at what you share and when your AI
  connector links were used (a line a day each), medical records brought up to date, exports and
  reports, and the ways out you paused or resumed, each with when, the address it came from and a
  rough device. Kept 400 days, sealed, and only yours: admins can't read it, shares never show it,
  and it's never offered to AI. **Was this you?** lists your sign-ins, to sign out one or everywhere
  else.
- **Automatic sign-out**: browsers sign out after a time unused that you choose (15 minutes to a
  week, a week by default; an admin can set the longest). The phone app locks itself after the same
  time instead, since it syncs in the background.
- **Lock my data with my own key** (Settings › Security; accounts that sign in through single sign-on,
  off unless you turn it on): your sealed data (the health modules' diaries and medications,
  supplies, your settings, medical records and claims, health alerts, progress photos, meditation
  sessions, digests and the access history) is locked with a key of your own that only your
  signed-in devices hold, so an admin can't open it, even with the database and the server's key.
  You get a **recovery key** (eight groups of four) shown once; keep it somewhere safe. A new device
  is locked until you approve it from one that's signed in (Today shows it waiting, with where it
  signed in from) or enter the recovery key; meanwhile it works for everything that isn't locked.
  The trade-offs: background work (the daily medical records and claims sync, the weekly digest,
  reminders) waits until one of your devices has checked in (the key stays in the server's memory
  for 24 hours after your last request, `SAMH_KEY_CACHE_HOURS`, never on disk); and **if you lose
  every signed-in device and your recovery key, your data can't be recovered by anyone**. Not
  covered yet: what devices measure (heart rate, sleep, steps, workouts), food, water and drinks,
  weight, blood pressure and glucose, habits and the daily check-in. The server works out your days
  from them, so they stay protected by the database's own encryption for now. Sharing
  what's locked needs the person you share with to have their own key too (the share says so).
  Admins see only whether it's on. **The honest limit:** someone who controls the server machine
  could change its code to catch your key while you're signed in. This stops casual and admin
  access, not a determined owner of the server.
- Passkeys aren't supported yet.

## Single sign-on with Authentik

1. In Authentik, create an **OAuth2/OpenID Provider** (confidential client, signing key set) and
   an **Application** for it, with the slug `superawesomemagicalhealth`.
2. In SuperAwesomeMagicalHealth, sign in as the break-glass admin and open **Admin**. Copy the
   **redirect URI** shown there into the provider's redirect URIs
   (`https://health.example.com/api/auth/oidc/callback`).
3. Fill in the issuer (`https://auth.example.com/application/o/superawesomemagicalhealth/`),
   client ID and secret, press **Check the issuer**, turn single sign-on on and save.
4. Optionally name a **group allowed to sign in** and an **admin group**; Authentik sends groups
   in the `groups` claim. People get an account the first time they sign in (unless you turn that
   off and add them yourself).

Turning off **People can sign in with a password** leaves only the break-glass admin able to use
one, so there's always a way in if Authentik is down.

Behind a reverse proxy, set `SAMH_PUBLIC_URL` and `SAMH_TRUST_PROXY=true`, and publish the port on
the machine only (`127.0.0.1:8090:8080`): otherwise anyone on the network could reach the server
around the proxy and claim any address in its headers.

## Settings from the environment

| Variable | |
|---|---|
| `SAMH_DATA_DIR` | Where everything is kept (`/data` in the image) |
| `SAMH_KEY_FILE`, `SAMH_KEY` | A secret from outside the data folder that locks the server's key ([Encryption at rest](#encryption-at-rest)) |
| `SAMH_ENCRYPT_DATABASE` | `false`: keep an unencrypted database unencrypted (on otherwise) |
| `SAMH_PORT`, `SAMH_HOST` | Where it listens (8080, all addresses) |
| `SAMH_ADMIN_USERNAME`, `SAMH_ADMIN_PASSWORD` | The break-glass admin, made at first start |
| `SAMH_PUBLIC_URL` | The address people use (for sign-in redirects and links) |
| `SAMH_ORCHESTRATOR_URL` | SuperAwesomeMagicalOrchestrator's address: apps on devices signed in there sign in here by themselves |
| `SAMH_TRUST_PROXY`, `SAMH_PROXIES`, `SAMH_CLIENT_IP_HEADER` | Behind reverse proxies (and Cloudflare's `CF-Connecting-IP`) |
| `SAMH_OIDC_ISSUER`, `SAMH_OIDC_CLIENT_ID`, `SAMH_OIDC_CLIENT_SECRET` | Single sign-on (turns it on) |
| `SAMH_OIDC_BUTTON_LABEL`, `SAMH_OIDC_SCOPES`, `SAMH_OIDC_USER_GROUP`, `SAMH_OIDC_ADMIN_GROUP` | Its details |
| `SAMH_LOCAL_LOGIN` | `false`: only the break-glass admin uses a password |
| `SAMH_REQUIRE_TWO_FACTOR` | `true`: everyone with a password sets up two-factor at their next sign-in (an app or a passkey) |
| `SAMH_ANDROID_CERT_SHA256` | The SHA-256 fingerprint(s) of the Android app's signing certificate, comma-separated (`AB:CD:…`): served in `/.well-known/assetlinks.json` so the app can use passkeys ([Security](#security)). The release image sets it |
| `SAMH_ANDROID_PACKAGE` | The Android app's package, for a fork that renamed it (`app.superawesomemagical.health`) |
| `SAMH_HTTPS_ONLY` | `warn` (the default): answer plain HTTP and note it; `on`: send it to HTTPS or refuse it; `off` (see [Security](#security)) |
| `SAMH_HTTP_ON_HOME_NETWORK` | `true`: with HTTPS only on, still take plain HTTP from home-network addresses (unencrypted: see [Security](#security)) |
| `SAMH_ALLOW_HTTP` | `true`: take plain HTTP from anywhere. Development and tests only |
| `SAMH_KEY_CACHE_HOURS` | How long after someone's last request their own key (Security › Lock my data with my own key) stays in memory for background work: 24 by default (1 to 720) |
| `SAMH_USDA_API_KEY` | USDA FoodData Central's key (free, from api.data.gov/signup): food search and barcodes |
| `SAMH_USDA_FOODS` | `false`: don't ask USDA FoodData Central |
| `SAMH_FOOD_DATABASE` | `true`: also ask Open Food Facts when USDA doesn't know a food (off for new servers) |
| `SAMH_EPIC_CLIENT_ID`, `SAMH_EPIC_CLIENT_SECRET` | Medical records from Epic portals (a client ID turns it on; the secret is optional) |
| `SAMH_ATHENA_CLIENT_ID`, `SAMH_ATHENA_CLIENT_SECRET` | The same, for athenahealth |
| `SAMH_ANTHEM_CLIENT_ID`, `SAMH_ANTHEM_CLIENT_SECRET`, `SAMH_ANTHEM_FHIR_URL` | Anthem claims: its app, and the address of its Patient Access API (the sandbox's or production's, `https://`) |

Settings given here win at every start; the rest are on the Admin page.

## Bringing in data

- **The phone app** signs in to the server (through Authentik in a browser tab, or with a
  password) and syncs in the background:
  - **Colmi rings** (R02, R03, R06, R09, R10, R12, the Colmi Ring 2 and other rings that use the
    QRing app) directly over Bluetooth, no Colmi app needed: heart rate, steps, calories,
    distance, sleep stages, blood oxygen, HRV and stress, and skin temperature on the R09 and
    R10. The app turns on the ring's own measurements for them.
  - **Heart rate chest straps**: any standard Bluetooth strap (Polar H9 and H10, Garmin HRM,
    Wahoo TICKR, Coospo, Decathlon and the rest) directly, no vendor app or account: heart rate
    and beat-to-beat timing, from which the app works out HRV and checks the rhythm. Press Record
    before bed and it records all night alongside the ring. A strap reads the heart's own electrical
    beat, so where it measured, its heart rate is used, and it counts most for resting heart rate
    and HRV: wear it now and then to see how far your ring is off.
  - **Standard Bluetooth health devices**, paired in You › Devices › Add a device, no vendor app
    or account: anything that uses the Bluetooth SIG's standard health profiles. Readings come in
    by themselves when a paired device wakes after a reading nearby (Android watches for it with
    the app closed), and wait in the device's memory otherwise.
    - **Blood pressure monitors** (for example Omron's Bluetooth cuffs such as the M7 Intelli IT,
      and A&D's UA-651BLE): each
      reading with its pulse, and an irregular pulse where the cuff says so.
    - **Glucose meters** (for example Contour Next One, Accu-Chek Guide and Instant, and i-SENS
      CareSens): only the records after the last one sent, with meal and carbs;
      control-solution tests are left out.
    - **Scales** (Weight Scale and Body Composition profiles: for example Beurer's BF 600 and
      Sanitas' SBF 70 family, and A&D's UC-352BLE): weight, and body fat, muscle and water where the scale measures them.
      A scale shared by several people asks which one you are.
    - **Thermometers** (Health Thermometer profile: for example A&D's UT-201BLE): body temperature, kept apart from a ring's skin temperature.
    - **Pulse oximeters** that name Bluetooth's Pulse Oximeter profile (PLX) in their manual: blood
      oxygen and pulse. A fingertip reading is a moment: where a ring measured too,
      the ring's numbers stand for the day.

    The Add a device screen shows anything nearby that offers one of these profiles; if a device
    isn't there, it doesn't. Devices that only talk to their own app and cloud don't: **Withings'**
    newer devices, **Fitbit**, and some **Garmin** features (like its Index scale and BPM). Bring
    those in through Health Connect instead.
  - **Health Connect**: anything that writes to it, like Garmin Connect, Fitbit, Samsung Health,
    Oura or Gadgetbridge.
  - **Gadgetbridge's database export**, for the many devices Gadgetbridge supports.
- **Pebble Time 2**: pair it with Gadgetbridge (which supports Core Devices' new Pebbles) and
  turn on its Health Connect sync or its database export. A Pebble watch app that sends straight
  to the server is planned.
- **Garmin**: Health Connect, Gadgetbridge, or upload `.FIT` files on the Devices page (from the
  watch's `GARMIN/Activity` folder or exported from Garmin Connect).
- **Anything else**: make an **upload key** on the Devices page and `POST /api/ingest` (see
  [docs/API.md](docs/API.md)). A key can only send data in.
- **Medical records** (You › Medical records): each person can connect their own patient portals
  on **Epic** (MyChart) and **athenahealth**, and their **Anthem** insurance claims, read-only.
  Labs land in Labs; claims in Care › Claims, where a new denial is a Right now item. They're
  sealed on the server, never shared and never offered to AI. The admin registers an app with each
  system once (Admin › Medical records shows the redirect URI and JWK Set URL to give them, or use
  the `SAMH_EPIC_…`, `SAMH_ATHENA_…` and `SAMH_ANTHEM_…` settings below); [docs/API.md](docs/API.md)
  › Medical records has the details.

## The AI assistant (optional, off unless turned on)

An admin can plug in a model so people can ask questions about their data in the apps ("How have
my nights been since I started the new medication?", "Am I leaking less?") and, if they want,
have it look over their data every few hours and point out what it notices. **It's off until the
admin turns it on, and then each person decides for themselves.**

**Where the model runs** is the admin's choice in Admin › AI assistant, and the apps say it
plainly to everyone:

- **Self-hosted** (the first choice): a model you run yourself, on this machine or your home
  network: [Ollama](https://ollama.com), Open WebUI, LM Studio, llama.cpp's server or vLLM, or
  anything else that speaks OpenAI's chat API. What the assistant looks at goes from your server
  to that machine and **to no company's cloud**.
- **Anthropic** or **OpenAI**: a company's cloud. What the assistant looks at is **sent to that
  company**, a company outside your server, and handled under its commercial terms and privacy
  policy ([Anthropic's terms](https://www.anthropic.com/legal/commercial-terms) and
  [privacy policy](https://www.anthropic.com/legal/privacy); [OpenAI's
  terms](https://openai.com/policies/business-terms/) and [privacy
  policy](https://openai.com/policies/privacy-policy/)). The admin has to acknowledge that for
  each company before it's used, and each person reads it again before turning it on.
- Where the admin allows it, a person can **bring their own model** (You › Assistant › Your own
  model): their questions and notes then go only to that address.

Which open model? Admin › AI assistant and Your own model list suggestions by how much memory the
machine has, and a **model test** runs a made-up month (never anyone's data) through the model to
see whether it answers in the shape asked, quotes only real numbers and is quick enough. As of
December 2026: about 8 GB, `qwen3.5:4b` or `gemma4:e2b`; 12–16 GB, `qwen3.5:9b` (our first
choice) or `gemma4:12b`; 16–24 GB, `gpt-oss:20b` or `gemma4:26b`; 32 GB and up, `qwen3.6:27b` or
`gemma4:31b`.

- **You choose the features it may look at.** Private ones (mind, cycle, bladder and bowel,
  medications…) are never ticked for you and need a separate OK. It **never sees your progress
  photos**, medical records or insurance claims.
- **What your assistant noticed** (Body): turn it on, and every few hours, when something
  changed, the assistant reads a short summary of the features you allowed (numbers only, never
  what you wrote) and writes up to three notes: a trend, a pattern, something worth trying or
  something going well. Each note is checked before you see it: it may only quote numbers from
  your own data, and it never names a condition, suggests changing a medicine or talks about
  emergencies (health alerts do that, and always say when to get help). Each says which model
  wrote it, and you can say whether it helped or put it away.
- **Checks on your data** (also Body, and separate): the app itself, with no AI and nothing
  leaving your server, looks for a device that stopped sending, a clock that's off, something
  recorded twice or a reading that can't be right. A fix is always asked first, and nothing
  changes on its own.
- **Food photo estimates**: with Food allowed and a model that can see, **Snap a photo** when
  adding food sends that one photo (shrunk, without its location or camera details) to the
  model to estimate what's on the plate and roughly how much. You check and change everything
  before it's logged, it can use your own foods where the names match, and the photo isn't kept
  on your server. A photo goes only when you take one. It estimates fibre, sugar, saturated fat
  and sodium too, but not vitamins or minerals, which a photo can't tell. In eating-disorder
  recovery it shows foods and portions without numbers.
- Letting it log things for you is a separate choice, and only if the admin allows it.
- Each answer shows what it looked at, and a log keeps which features and tools it used (never
  your words). You can stop and withdraw your choice at any time, and pause it in Settings ›
  Where your data goes.
- It can be wrong, and it isn't medical advice.

If your data is very sensitive to you, leaving it off is a perfectly good choice: everything else
works the same without it.

## The AI connector (MCP)

Settings › Connections & privacy › **AI connector** makes a link that gives an AI your data over the
[Model Context Protocol](https://modelcontextprotocol.io). It's a sign-in of its own: listed with
your devices and removable there.

- **Claude**: Settings › Connectors › Add custom connector, and paste the link
- **Other MCP clients**: add it as a remote (Streamable HTTP) server. The token can be in the URL
  or sent as `Authorization: Bearer` to `/mcp`.
- **Clients that only run local servers**: `npx mcp-remote <link>`.

Its tools: `status`, `day`, `trends`, `sleep`, `workouts`, `food_log`, `profile`,
`search_foods`, and for troubleshooting `devices`, `sync_check` (gaps and duplicate nights per
device and day) and `readings` (raw data as devices sent it). Links made with **Let it log
entries** add `log_food`, `log_water`, `log_weight`, `log_workout` and `check_in`.

The private features are opt-in per link: **Also let it see** Mind (`mind`, `journal`), Cycle
(`cycle`), Bladder & bowel (`continence`, `supplies`, `continence_progress`), Medications
(`medications`), Symptoms (`symptoms`, and `illness` for a cold, flu or COVID being tracked), Autism & ADHD (`neuro`), Transition (`transition`) and the others, with
`log_mood`, `log_cycle_day`, `log_continence`, `log_dose`, `log_overload`, `log_energy` and
`log_moment` for links that may log. `conditions` lists only the conditions whose private
features the link may see. Photos are never offered. An admin's
**every-account** link reads any account's activity, sleep, food and devices, plus `server_log`
and `recent_warnings`, but never the private features.

## Building

Requires JDK 17+ (21 for the image), Node 22 and, for the Android app, the Android SDK
(platform 36).

```bash
cd web && npm ci && npm run build
```

```bash
./gradlew :server:test :server:installDist
```

```bash
./gradlew :android:testDebugUnitTest :android:lintDebug :android:assembleDebug
```

```bash
podman build -t superawesomemagicalhealth .
```

`npm run dev` in `web/` serves the web app on :5173 against a server on :8080.

## Licence

GPL-3.0-only. Lexend is under the SIL Open Font License (`licenses/Lexend-OFL.txt`). Food data
from USDA FoodData Central is in the public domain (CC0); from Open Food Facts, under the Open
Database License. The "Get it on F-Droid" badge is F-Droid's
artwork, under CC BY-SA 3.0. The guided meditations' voices were recorded with Kokoro-82M, under
the Apache License 2.0 (`NOTICE`, `licenses/Kokoro-Apache-2.0.txt`).
