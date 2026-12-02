# Performance

How fast the server, the web app and the phone app are, how to measure it, and what was done about
it. The numbers below come from one person with two years of data, on the sandbox the work was
done in (4 cores, shared with other builds), so read them as before-and-after, not as absolutes.

## The server's benchmark

```bash
SAMH_SERVER_ONLY=1 ./gradlew :server:benchmark                        # seeds a new data folder, about a minute
SAMH_SERVER_ONLY=1 ./gradlew :server:benchmark -Pdir=/tmp/samh-bench   # keeps the seeded folder there and reuses it
SAMH_SERVER_ONLY=1 ./gradlew :server:benchmark -Pdir=/tmp/samh-bench "-Pprofile=/api/trends?days=365"   # one endpoint, warm, for a profiler
```

`server/src/test/kotlin/com/health/server/Benchmark.kt` seeds an encrypted data folder (SQLCipher,
as a real server keeps it) through the real ingest and API: a Colmi ring's heart rate every minute
for 730 days (1.19 million readings with its HRV, stress, SpO2 and steps), a night with stages each
day, the phone's steps, a weigh-in most mornings, four meals a day, two medications with their
doses, a mood and a coffee each day, a weekly headache, 600 medical record items and 400 insurance
claims. It serves them with Netty on a local port and, signed in as that person:

- times each hot endpoint **cold** (nothing kept in `day_cache`, as after a new time zone or a
  `DayStats.VERSION` raise) and **warm** (median of five), with the statements each ran (the
  database counts them) and its size plain and gzipped;
- counts `day_cache` hits over ten syncs, each followed by Today and Body;
- sends a 20,000-reading batch from the phone, new and again;
- times start-up on the seeded folder (key, at-rest checks, migrations, bootstrap) and the first
  `/api/day` after it;
- prints the query plans of the busiest queries.

It writes `server/build/benchmark.md`. Timings run on a copy of the seeded folder, so one seeded
folder serves any server version (a newer one migrates its copy). `-Pprofile=<path>` runs only that
endpoint, warm, 20 times, recorded for Java Flight Recorder in `server/build/benchmark.jfr`
(`jfr print --events jdk.ExecutionSample server/build/benchmark.jfr`); add `-Pcold` to clear
`day_cache` before each time.

## Before and after

Each is the mean of two runs of each, back to back on the same seeded folder: "before" is the
benchmark alone on 0.16.0's server, "after" the server with the changes below. Cold: nothing kept
in `day_cache`. Warm: the median of five. Sizes are the answers', plain and (gzipped).

| Endpoint | Cold, before | Cold, after | Warm, before | Warm, after | Statements (warm) | Size (gzip) |
|---|---:|---:|---:|---:|---:|---:|
| `/api/feed?date=today` (Today) | 4.3 s | 290 ms | 44.8 ms | 39.9 ms | 80 → 67 | 2 kB (1 kB) |
| `/api/day/today` (Today) | 32 s | 1.0 s | 124 ms | 58.7 ms | 108 → 82 | 13 kB (4 kB) |
| `/api/trends?days=30` | 16 s | 502 ms | 119 ms | 40.9 ms | 27 → 20 | 18 kB (4 kB) |
| `/api/trends?days=365` (Body, a year) | 105 s | 2.9 s | 1.5 s | 436 ms | 27 → 20 | 198 kB (41 kB) |
| `/api/recent` (Body, 24 hours) | 216 ms | 222 ms | 196 ms | 21.1 ms | 4 → 4 | 29 kB (7 kB) |
| `/api/series` heart rate, a day | 32.2 ms | 26.1 ms | 14.1 ms | 11.9 ms | 2 → 2 | 11 kB (2 kB) |
| `/api/series` heart rate, a week | 35.4 ms | 21.5 ms | 30.4 ms | 18.6 ms | 2 → 2 | 11 kB (2 kB) |
| `/api/series` heart rate, a year | 1.1 s | 442 ms | 1.1 s | 451 ms | 2 → 2 | 11 kB (2 kB) |
| `/api/series` steps, a month | 21.6 ms | 12.3 ms | 12.2 ms | 10.9 ms | 2 → 2 | 9 kB (2 kB) |
| `/api/sleep?days=365` (Body's nights) | 5.8 s | 408 ms | 4.8 s | 342 ms | 3 → 367 | 485 kB (78 kB) |
| `/api/workouts?days=365` | 29.1 ms | 18.0 ms | 5.5 ms | 9.3 ms | 2 → 2 | 46 kB (6 kB) |
| `/api/devices` (Body, Devices) | 164 ms | 15.2 ms | 150 ms | 4.7 ms | 2 → 2 | 539 B |
| `/api/measurements?metric=WEIGHT&days=365` | 19.8 ms | 11.9 ms | 6.8 ms | 6.5 ms | 2 → 2 | 28 kB (6 kB) |
| `/api/claims?days=730` | 91.7 ms | 28.0 ms | 23.8 ms | 14.8 ms | 3 → 2 | 170 kB (12 kB) |
| `/api/claims/summary` | 25.9 ms | 30.2 ms | 13.4 ms | 10.7 ms | 6 → 5 | 2 kB (1 kB) |
| `/api/records/items` | 39.3 ms | 30.4 ms | 15.8 ms | 12.5 ms | 2 → 2 | 110 kB (16 kB) |
| `/api/meditations` | 108 ms | 101 ms | 9.7 ms | 9.0 ms | 1 → 1 | 131 kB (19 kB); 304 and nothing when unchanged |

| | Before | After |
|---|---:|---:|
| Start-up: open the data folder (key, checks, migrations) | 1.1 s | 2.4 s, once: migration 12 builds its index (later starts as before) |
| First `/api/day` after start-up, nothing kept | 33 s | 2.1 s |
| `POST /api/ingest`, 20,000 new readings | 272 ms | 470 ms |
| The same 20,000 sent again | 92 ms | 213 ms |
| `/api/day` right after that upload (two weeks worked out again) | 4.2 s | 371 ms |
| `day_cache` hits over ten syncs, each followed by Today and Body | 99.6% | 99.6% |

Under a millisecond or two apart is noise here (other builds shared the machine). Two trade-offs
are deliberate: a large upload costs more to store (one more index to keep, about 10 µs a reading),
and is then worked out ten times faster, so a sync and the look at Today after it are far quicker
in all; and Body's nights now read each night with its own small query (367 for a year) instead of
one that read every reading of the year.

## What was slow, and what changed

**Working out a day read every reading the person ever had.** `Records.samples` asks for a day's
readings of every kind by `user_id` and `start`; the only indexes led with the metric or the device,
so SQLite searched by user alone (1.2 million rows, decrypting every page) and sorted. Every day
not already in `day_cache` paid that: the first `/api/day` after an upgrade took 33 s, a cold year
of trends 105 s, and the day after a phone uploaded two weeks 4.2 s. Migration 12 adds
`samples(user_id, start)`; the plan is now a range search with no sort.

**A year's trends read half a million heart rates for blood pressure.** `VitalsService.bloodPressure`
read every heart rate in its span to find a reading's pulse (the heart rate at the systolic
reading's very moment). It now reads blood pressure, then the heart rate at those moments only.

**Nights and charts read more than they needed.** `/api/sleep?days=365` (and the connector's sleep)
read every heart rate and HRV over the year and filtered them for each night (365 × 540,000
comparisons); each night now reads its own. `/api/series` read whole readings with their devices to
keep times and values; it reads times and values.

**Reading rows cost more than the rows.** Half of a day's work-out was the JDBC driver finding
columns by name and making strings. Readings are read by position, each device's name once per
query, and the metric by lookup.

**Counting a person's readings read every one.** Body, Devices and the last 24 hours all list the
devices with how many readings each has (150 ms each time); the counts are kept per person until
one of their readings is added or removed.

**A request read the profile up to 26 times.** Profiles are kept as last read or saved (only
`ProfileStore.put` writes them; both fill the cache inside their transaction, and transactions run
one at a time).

**Medians boxed and sorted thousands of numbers.** Each trend day's stress baseline takes a median
of a month's HRV windows; it sorts plain doubles now (the same order).

Answers are unchanged: `PerformanceTest` checks each faster path against the plain one (nights,
series, blood pressure, devices' counts, profiles, medians, the plan).

### Looked at and left

- **`day_cache`** hits 99.6% over a day of syncs: a sync clears today (and tomorrow, for tonight),
  so each sync works out one or two days. Kept days are now also kept decoded in memory (see the
  second round, below).
- **Sealed rows** are decrypted once per query; a request asks for a few kinds more than once (the
  life stage three times, labs twice) but the repeats cost about a millisecond. Two-factor and other
  sealed settings stay out of memory on purpose.
- **JSON**: encoding a year of trends (200 kB) is about 5% of that request; gzip makes it 42 kB.
- **SQLCipher's page cache** stays at 16 MB. A run at 64 MB was within the noise of these numbers
  (a cold day 0.76 s against 0.98 to 1.03 s, a year of trends warm 395 ms against 411 to 462 ms),
  so not worth four times the memory on a small server. Memory-mapped I/O doesn't apply: SQLCipher
  decrypts every page it reads, so it doesn't map the encrypted file.
- **Start-up** is the key's derivation and the at-rest checks (unchanged: they're the security), plus
  migration 12's index the first time (about two seconds on two years of readings).

## The web app

The app was one 1.2 MB script. Now every page but Today is its own chunk, loaded the first time it's
opened (`components/LazyPage.tsx`, with a quiet spinner only if it takes a moment), the + sheet and
each log's dialog load when first needed (the sheet is fetched once the page settles, so the first
tap is instant), and React, the router and zustand are a vendor chunk that stays cached across
releases. Small helpers Today needed moved out of the pages that held them (`lib/nav.ts`'s
`playPath`, `pages/DigestRow.tsx`, `components/insightIcons.ts`, `components/Meter.tsx`,
`components/logStore.ts`), so Today doesn't bring Mind, Transition's voice trainer, the meditation
audio, the charts or the log dialogs with it. There are no duplicate dependencies.

| Today's first load | Before | After |
|---|---:|---:|
| Scripts | 1 | 5 (index, vendor, ui, runtime, one icon) |
| Script, raw | 1,219 kB | 408 kB |
| Script, gzip | 358 kB | 134 kB |
| Script, as sent | 358 kB (gzip on the fly) | 115 kB (Brotli, made at build time) |
| Styles, as sent | 28.7 kB (gzip on the fly) | 24.1 kB (Brotli); 18.2 kB after the second round |

Measure: `cd web && npm run build` prints each chunk and its gzip size; Today's are the ones
`dist/index.html` names.

**Styles per page.** `styles.css` holds the theme's tokens and everything shared; a page that only
loads lazily brings its own rules (`pages/voice.css`, `meditation.css`, `records.css`,
`claims.css`, `energyFocus.css`, `neuro.css`, `photos.css`, `assistant.css`, `transition.css`,
`compare.css`, `shopping.css`, `adminHa.css`, `foodPhoto.css`, `mealie.css`, `wearing.css`),
imported by the page (and its own components), which Vite turns into a stylesheet loaded with the
page's chunk. A rule belongs in a page's file only when every one of its selectors names a class
that page alone writes, and no later rule in `styles.css` of the same specificity could also match
(moving a rule after it would change which wins): keep it so. The split was checked in Chrome
against the build before it: every element's computed style on 25 pages, at 1280 and 390 px, the
same.

**Long lists.** "Show all" on Body (a year of nights, workouts, each day: `useShown` in
`pages/BodyTrends.tsx`) draws 40 rows, then 40 more as the end comes within about a screen (or with
"Show 40 more"), so all 365 are there by scrolling but a year of nights, each with its stages, isn't
drawn at once: about 1,010 ms to draw before, 150 ms now (Chrome, the benchmark's data).

A chunk that can't be fetched (the server was updated while the tab was open, so the old one is
gone) reloads the page once, only when the server answers and at most once a minute; otherwise the
page says it didn't load, with "Try again" (an optional dialog: a note instead, keeping the page).

**Caching.** Files under `/assets` carry a hash of their content: `public, max-age=31536000,
immutable`. The page (and any address the app handles) is `no-cache`, so a new build shows at once.
The service worker still caches only the meditations and their recordings.

## Network

- **Compression.** Once the server named its own compression conditions, Ktor's defaults stopped
  applying, so photos, zips and PDFs were gzipped again; they aren't now (nor fonts, audio, video,
  octet-stream). JSON and text are gzipped (or deflated) above 1 kB. The web app's files are sent
  as the Brotli or gzip copy the build made (`preCompressed`, with `Vary: Accept-Encoding`), so
  nothing of the app is compressed per request. Brotli for JSON would need a native library;
  gzip already takes a year of trends from 203 kB to 42 kB.
- **Conditional GET.** `GET /api/meditations` (134 kB, the same for everyone) has an `ETag`; asked
  again with `If-None-Match` it answers 304 with nothing. The phone app's OkHttp sends
  `Accept-Encoding: gzip` and unpacks answers itself.

## The phone app

- **Start-up**: `HealthApp.onCreate` builds the `Container`, which starts reading the settings
  (DataStore, and the sign-in sealed with the phone's keystore) on `Dispatchers.IO`; the main thread
  doesn't wait. `MainActivity` draws only the window's background until `settingsReady`, and its
  `onStart` waits for them in its lifecycle scope. `Container.settings` is made from that first read
  when anything first asks, so a receiver or worker that asks earlier waits for the real settings, as
  everything did when they were read with `runBlocking`: nothing ever sees made-up defaults
  (`ContainerStartTest`).
- **Sync**: a source's readings are sent in batches of at most 5,000 (`IngestBatch.chunked`; the
  server takes 20,000), and Health Connect's first sync reads a month back (2,000 records a page),
  so a large upload is a few hundred kilobytes a request. On the server, the days a batch touches
  are now worked out in well under a second instead of seconds.
- **Compose**: Today and Body are columns of cards, not long lazy lists; Kotlin 2.4's strong skipping
  remembers lambdas and skips unchanged unstable parameters. Body's details page is a `LazyColumn`:
  its list (the first few rows until "Show all"; a year is 365, each night with its stages) is one
  card drawn in slices, a lazy item per row, so only the rows in view are composed.
- **R8** shrinks release builds (`isMinifyEnabled`, `isShrinkResources`, `android/proguard-rules.pro`)
  and renames nothing (`-dontobfuscate`: stack traces and logs read as the source, and F-Droid's
  builds stay easy to compare). The APK goes from 74.3 MB to 11.5 MB (the extended icon set was most
  of it). The rules keep every `@Serializable` model's serializer and companion and every enum
  constant; the libraries bring their own (kotlinx.serialization, OkHttp, WorkManager, Compose,
  Health Connect, CameraX, DataStore). The app names every serializer itself (no reflection, no
  polymorphism). Checked without a device: R8 reports no missing classes; `apkanalyzer` finds every
  manifest component, both workers with the constructor WorkManager calls, and all 340 serializers in
  the minified dex; the API's models run through R8 with these rules (on the JVM, as class files)
  decode and re-encode twelve real answers from the benchmark's server (Profile, a day, a year of
  trends, the 24 hours, the feed, alerts, claims, nights, workouts, devices, records, meditations)
  byte-for-byte as the plain ones do; and the release, signed with a debug key, verifies. A new model
  needs nothing; something found by name (reflection, `Class.forName`, a resource by name) would
  need a rule here.
- **Photos** are decoded off the main thread, scaled down with `inSampleSize` to the size shown, and
  kept in a bounded LRU cache.
- **Baseline Profile**: `android/src/main/baseline-prof.txt` (hand-written: no device here to record
  one) covers start-up, the shell, Today, Body and the API models; release builds merge it with the
  AndroidX libraries' own, and `profileinstaller` (with Compose) installs them on F-Droid and GitHub
  copies too. The release profile grows from 13.9 to 16.2 kB.

## The second round

The first round's follow-ups, measured the same way (the mean of two runs each, back to back on one
seeded folder; "before" is 0.18.0's server).

| Endpoint | Cold, before | Cold, after | Warm, before | Warm, after | Statements (warm) |
|---|---:|---:|---:|---:|---:|
| `/api/trends?days=365` (Body, a year) | 3.1 s | 2.7 s | 351 ms | 82 ms | 20 → 19 |
| `/api/trends?days=30` | 434 ms | 460 ms | 31.3 ms | 25.9 ms | 20 → 19 |
| `/api/day/today` | 1.4 s | 1.4 s | 43.2 ms | 41.2 ms | 82 → 79 |
| `/api/feed?date=today` | 231 ms | 285 ms | 33.0 ms | 34.1 ms | 69 → 67 |
| `/api/sleep?days=365` | 421 ms | 408 ms | 404 ms | 362 ms | 367 → 367 |

The other endpoints didn't change (their paths are untouched); their numbers moved by a few
milliseconds either way, as other builds shared the machine.

**Kept days, decoded.** `DayService` keeps each person's kept days decoded in memory (an LRU of 800
days a person, 8 people; about 5 kB a day, 3 MB for two years of one person), cleared with
`day_cache` by every `changed…` (with the person's generation, under one lock, so a day worked out
while something changed is never kept), by a standby taking a whole copy (`changedEveryone`), and
when an account is deleted. A day comes only from what the server's own key opens (readings,
nights, workouts, food, water, drinks, the device choices), never from anything sealed with a
person's own key, so memory holds nothing `day_cache` doesn't already keep without that key.
Measured alone, it saves little: a warm year of trends from `day_cache` only (the benchmark's
"nothing decoded in memory" lines) is 76 ms against 82 ms with it, within the noise; the first
round's "a quarter of the time decoding" was a quarter of a request that was then mostly something
else. It does save the statement and the decoding on every Body and Today, and costs 3 MB.

**What the year of trends really spent.** A profile (`-Pprofile=/api/trends?days=365`) showed two
fifths of the warm request in one query: blood pressure (and weight with body fat, and transition's
measurements) asked for two metrics at once, and with `metric IN (…)` over two values SQLite chose
`samples(user_id, start)` to save a sort, so it read every reading of the year (half a million heart
rates) to find a handful. `Records.samples` and `samplesDuring` now use `samples(user_id, metric,
start)` (`INDEXED BY`) whenever metrics are named, ordered by `start, id` as before
(`PerformanceTest` checks the answers are the same and the plan). A warm year of trends: 351 ms to
82 ms.

**Web and phone**: styles per page and Body's long lists (the web app, above); R8, the settings read
off the main thread and Body's lazy details (the phone app, above).

| | Before | After |
|---|---:|---:|
| Web: Today's stylesheet, raw | 166 kB | 118 kB |
| Web: Today's stylesheet, as sent (Brotli) | 25.0 kB | 18.2 kB |
| Web: Body, a year of nights, "Show all" drawn | 1,010 ms | 150 ms (40 rows, more as it scrolls) |
| Phone: release APK | 74.3 MB | 11.5 MB |
| Phone: main thread at start | waits for DataStore and the keystore | doesn't wait |

## Follow-ups

- Try the R8 release on a phone before it ships (start-up, sign-in, a sync, Body, the strap, a
  photo, the QR scanner): the checks above cover what's found by name and the models, not every
  path on a device.
- Record a real Baseline Profile with a Macrobenchmark module on a device or emulator (it would also
  measure start-up with R8 and without the main thread's wait).
- Brotli for JSON answers (a native encoder, e.g. brotli4j) if bandwidth matters more than a dependency.
- Body's nights (`/api/sleep?days=365`) still read each night with its own small query (367).
