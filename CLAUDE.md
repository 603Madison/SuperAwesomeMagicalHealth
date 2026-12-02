# Notes for Claude

## The project

- `shared/`: the API's models (kotlinx.serialization), used by the server and the Android app.
  The web app's copies are in `web/src/lib/types.ts`; keep them in step. `docs/API.md` lists the
  endpoints.
- `server/`: Kotlin + Ktor + SQLite, built like SuperAwesomeMagicalMusic's server (auth, sessions,
  break-glass admin, OIDC with PKCE, `ApiError`, `Database.tx`). Migrations are in
  `db/Schema.kt`: never edit a released one, add another. Scores are pure functions in
  `insights/Scoring.kt`; `DayService` caches each day's `DayStats` in `day_cache`, so **every
  write path must call `days.changed…`** for the days it touches (raise `DayStats.VERSION` when
  the way days are worked out changes). The MCP server is `mcp/Mcp.kt`.
- Server features by package: `modules/` (mind, cycle, continence, medications), `tracking/`
  (vitals, drinks, symptoms with the weather from the National Weather Service, places from US ZIP codes in
  `zip-centroids.csv`, habits; stress in `insights/Stress.kt`), `care/`
  (hormone therapy, life stages, appointments, sharing via the `X-SAMH-View` header, allowlisted
  per path in `SharedView`; every route a share can reach filters what it returns by
  `call.viewScope`, never only by the owner's features), `platform/` (scheduler, web push,
  webhooks, Home Assistant and watch keys, digest and mail, PDF report, CSV/FHIR/FIT export),
  `conditions/` (the catalog and what each condition turns on), `neuro/` (Autism & ADHD),
  `transition/`, `photos/` (sealed files under the data folder), `ai/` (the optional assistant).
  Each feature plugs into digests, reports, exports, reminders and appointment questions through
  `platform/FeatureHooks`, listed in `Services.hooks`. `IntegrationTest` covers the features
  working together. Food's outside sources are in `food/`: USDA FoodData Central, the food
  database (`UsdaFoods.kt` online with the admin's key, or `UsdaLocal.kt`: its public-domain list
  kept on the server in `usda-foods.db`, so searches never leave it), Open Food Facts (an opt-in
  fallback, English only), with `FoodFinder.kt` merging them, and each person's
  Mealie (`Mealie.kt`: its token sealed in `UserSettingsStore` under `food.mealie`, never sent
  back; `/api/mealie` is never shared; nothing is written to Mealie). `records/`: medical records
  from Epic and athenahealth portals by SMART on FHIR (sealed, read-only, never shared or offered to
  AI; labs go into Labs with `source`/`ref`; outbound only to directory-listed https bases and the
  sign-in addresses they give). A person's own settings go
  in `UserSettingsStore` (sealed, one row per key; keys are prefixed by feature). Anything the
  server calls on someone's behalf (webhooks, Mealie, push) uses an OkHttp client with
  `util/OutboundDns` (checked addresses only) and no redirects; `ServerConfig.outboundLoopback` is
  for tests only. Logs never carry what someone wrote. **Every way out** (USDA, Open Food Facts, the
  weather, Mealie, the assistant, connector links, webhooks, push, email, shares, Home Assistant)
  asks `services.privacy.allows(userId, DataPath.…)` first and is listed in
  `platform/Privacy.kt`'s map (Settings › Where your data goes): a new one gets a `DataPath`, a gate
  and an entry there.
- Insurance claims (`records/` with `RecordProvider.ANTHEM`, an insurer; `/api/claims`): CARIN
  ExplanationOfBenefit read through the records machinery, sealed in `record_claims`, never shared or
  offered to AI; a new denial is a Right now item and a phone notification after sync.
- Security (`security/`): two-factor (TOTP and recovery codes), each person's own access history
  (`services.access`; record anything new that reads or widens where data goes), sessions, automatic
  sign-out (the phone mirrors it with an app lock), and HTTPS only (`httpsOnly` WARN by default; ON
  only from an HTTPS request). The whole database is encrypted at rest (`db/AtRest.kt`, SQLCipher 4,
  key from `secret.key` or `SAMH_KEY_FILE`): never weaken the safe-migration steps. Backups are one
  encrypted zip (`db/Backups.kt`), downloaded or made by `db/AutoBackups.kt` from the scheduler
  (off by default; checks free space, writes atomically, prunes only `samh-backup-*.zip`). The app isn't
  HIPAA compliant and copy must never claim it is (README, the first-run notice, TERMS.md, PRIVACY.md).
- Per-person keys (`keys/`, docs/API.md "Your own key"): single sign-on accounts can lock their
  sealed data with their own key. Seal and open everything that's a person's own through
  `services.personal` (`PersonalBox`, with the userId), never `services.box` directly; **never fall
  back to the server key for someone with their own key** (no key in hand: `KeyLocked`, 423, or
  `background(…)` waits). A new sealed kind gets a `Spec` in `KeyMigration.SPECS`; a setting the
  server needs without the key goes in `UserSettingsKeys.server`; new background work for a person
  runs in `services.keys.background(userId, job)`; a new sign-in or key goes through
  `SessionStore.create` (so it's wrapped). What isn't sealed today (device measurements, food,
  vitals, habits, check-ins, `day_cache`) isn't covered yet (phase 2).
- High availability (`ha/`, docs/API.md "High availability"): a main and a standby. On a main,
  triggers made at start from the live schema log every committed change to `repl_log`, so **every
  new table is replicated** unless it's listed in `ReplTables.LOCAL` (or its rows in
  `LOCAL_SETTINGS`); every table needs a primary key, and a row known across servers by a UNIQUE
  key where its id is SQLite's row number. **All writes go through `Database.tx`** (one
  connection). A new file in the data folder that matters is named in the change log
  (`ha.journal`/`fileChanged`, as photos do). Something kept in memory from a table must be
  refreshed in `HaService.afterChanges`/`afterWholeCopy` (a standby's rows change underneath).
  **Scheduled jobs check `services.ha.runsJobs`** (the scheduler does, for everything in its
  round). Between the servers: signed, sealed, HTTPS only; `secret.key` is never sent.
- Admins manage accounts and never read anyone's data: no cross-account reads anywhere (no
  every-account connector link, no "view as"). An admin never chooses a local account's password or
  turns its two-factor off (`security/PasswordResets.kt`): a new account (`POST /api/admin/users`,
  no password) comes with a set-up link (72 hours), and a reset (`POST /api/admin/users/{id}/reset`)
  is a link for a day; both single-use, 256-bit, kept hashed, emailed where mail is set up, and
  finished by the person at `/reset` with their own password (a reset also with their second factor
  unless the admin said it's lost). A reset's both ends are in the person's access history and
  Today. Accounts flagged `mustChangePassword` before this are still asked to choose their own. The
  break-glass admin and its CLI (`reset-admin-password`) are the exception: owning the box is the
  trust boundary.
- Signing in through SuperAwesomeMagicalOrchestrator (`POST /api/auth/orchestrator`, when
  `ServerSettings.orchestratorUrl` is set): `auth/OrchestratorTickets.kt` and the app's
  `orchestrator/OrchestratorLink.kt` are the family's kits, kept in SAM-DeviceOrchestrator (only the
  package line differs: change them there and copy). The account is found by the same rules as
  single sign-on (`ssoAccount` in `AuthRoutes.kt`). Only sign-in goes through the orchestrator:
  Health never publishes activities to it (nothing about what someone logs leaves the phone that way).
- Health alerts (`insights/AlertRules.kt`, pure; `insights/Alerts.kt`, sealed rows in
  `health_alerts`): each spell or night keeps one key, levels never go down, and what could need
  care now always says when to call emergency services. They never claim a diagnosis, are never
  shared, and reach the phone by its own notifications after each sync (no push service). A chest
  strap (`DeviceKind.HEART_RATE_STRAP`) is placed on the chest in `Combine`: its heart rate wins
  where it measured; `Metric.IRREGULAR_RHYTHM` comes only from a strap's beat-to-beat timing.
- The interface, both apps (the owner's approved redesign): fixed tabs **Today · Body · + · Care ·
  You**, organised by what the person is doing, never a launcher of feature names. Today is what's
  live ("Right now", each with one action) and the day as one timeline, both from `GET /api/feed`
  (`platform/Feed.kt`; each feature adds its part through `FeatureHooks.timeline`/`now`). Body is
  everything devices measured (24 hours, week, month, year). + is the one way to log. Care is one
  live card per area, related things merged (meds with hormones, bladder with supplies, transition
  with measurements, photos and voice). You is devices, records, privacy and settings. Every row
  says something true and current, or isn't shown; every non-tab page has a back arrow; one name
  per place.
- `web/`: React + Vite + TypeScript, built into the server's jar.
- `pebble/`: the Pebble watch app (C + PebbleKit JS, `node --test pebble/test/*.test.js`).
- `fdroid/`: the F-Droid repository's listing, build script and page (see Releases).
- `android/`: Jetpack Compose, signs in to the server; device conduits in `devices/`, sync in
  `sync/`. Use `attempt { }`, never `runCatching`, and rethrow `CancellationException` before any
  catch-all: a screen reloading cancels its earlier work, which must never show as an error
  ("StandaloneCoroutine was cancelled"). `CancellationGuardTest` checks it.
- Health modules (`Module` in `shared/…/Modules.kt`, `server/…/modules/`): each person turns them
  on in `Profile.modules`, or their conditions do. The sensitive ones (mind, cycle, continence,
  medications, symptoms, hormones, appointments, neuro, transition, photos) keep their entries
  sealed in the `entries` and `medications` tables (`EntryStore`, `SecretBox`), add their part of
  a day (Today, Trends, insights tagged with their `module`), and are only visible to AI
  connector links whose `scope` names them; every-account links never see them. Keep it that
  way, and keep the copy for these modules kind, plain and never gendered (neurodiversity-
  affirming for Autism & ADHD; for transition, never assume a direction or steps).
- Fields: optional inputs within a feature have a key in `Fields` (`shared/…/Conditions.kt`) and
  show only when `GET /api/fields` says so (web `lib/fields.ts`, Android `showsField`). A new
  optional input gets a key there, and the catalog entries that should bring it.
- Arranging (`Layouts` in `shared/…/Layouts.kt`, `GET/PUT /api/layout`): every screen's sections
  can be reordered and hidden. Today, quick actions and the features list use shared ids (both
  apps); other screens use `web.<screen>`/`android.<screen>` keys with ids each app keeps stable
  (they're saved: never rename one). A new card or section needs an id in its screen's list.
- The AI assistant (`ai/`) only offers the connector's tools listed in `AiTools.MODULES`, each with
  the feature it reads: add a new tool there, or it stays out. Photos are never offered. Its
  warnings link Anthropic's terms and privacy policy and don't claim anything about retention.

## Design

Match the family (SuperAwesomeMagicalMusic, Weather, Cockpit Manager): Lexend, cool slate
neutrals, rounded cards (white in light themes), a soft aurora glow at the top, Aurora (purple
and green) by default with Violet, Ocean and Ember, light and dark, and a Bold text option.
Charts use the `--c1/--c2/--c3` tokens, whose values per theme and scheme were checked for
colour-blind separation; check new ones the same way. Copy is short, warm and plain.

The calorie formula is chosen by the person ("the female formula", "the male formula", "the
average of both"), never inferred: keep it that way.

## Checks before pushing

```bash
cd web && npm ci && npm run build
```

```bash
./gradlew :server:test :android:testDebugUnitTest :android:lintDebug :android:assembleDebug
```

Look at the PNGs the Android `ScreenshotTest` writes to `android/build/outputs/screenshots/`
after UI changes, and screenshot the web app (Playwright) after web changes.

## Releases

One version for everything: `versionName`/`versionCode` in `android/build.gradle.kts` (the
server and image read it). Bump both, write `release-notes/vX.Y.Z.md`, push, and run the
**Release** workflow with `version: vX.Y.Z`: it builds the signed APK and the Pebble watch app,
publishes the GitHub release, pushes the image to `ghcr.io/603madison/superawesomemagicalhealth`,
and rebuilds the F-Droid repository on GitHub Pages (`fdroid/`, `.github/workflows/fdroid.yml`;
its index is signed with the same key, so the repository's fingerprint is the app's). The owner
has asked Claude to run, watch and fix the workflows itself.

The APK must always be signed with the same key, or installed copies can't update. The key is
not in git: CI reads `RELEASE_KEYSTORE_BASE64` and `RELEASE_KEYSTORE_PASSWORD` from repository
secrets, local builds read `keystore/release.properties` (git-ignored). Never generate a
replacement for an existing key. To make the first one (once):

```bash
keytool -genkeypair -v -keystore release.jks -alias health -keyalg RSA -keysize 4096 -validity 36500
```

```bash
base64 -w0 release.jks
```

## Building in a Claude cloud sandbox

- Android SDK: command-line tools in `/opt/android-sdk/cmdline-tools/latest`, then
  `sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools"`, and
  `sdk.dir=/opt/android-sdk` in `local.properties` (git-ignored).
- `repo.maven.apache.org` answers HTTP 429: serve Maven Central from Google's mirror with an init
  script in `~/.gradle/init.d/` (see SuperAwesomeMagicalMusic's CLAUDE.md for the script).
- Robolectric: add `-Drobolectric.dependency.repo.url=https://maven-central.storage-download.googleapis.com/maven2`
  to `JAVA_TOOL_OPTIONS`.
- Server-only Gradle runs: `SAMH_SERVER_ONLY=1` leaves the Android module out.
- Container builds: `dockerd` can be started in the background. Pull base images from
  `mirror.gcr.io/library/…` and tag them as `docker.io/library/…`. Builds need `--network host`,
  and every stage that downloads needs the sandbox's CA bundle (`/root/.ccr/ca-bundle.crt`;
  import **each** certificate in it into Java's cacerts, not just the first) and Java proxy
  settings: do that in a scratch copy of the Containerfile, never in the real one.
