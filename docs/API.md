# The server's API

Everything is JSON, with the models in `shared/src/main/kotlin/com/health/api/` (the web app's
copies are in `web/src/lib/types.ts`). Units are metric (kg, cm, metres, kcal, ml, °C); instants
are epoch milliseconds; days are the person's local dates, `YYYY-MM-DD`, in their profile's time
zone (`today` works wherever a date does).

**Signing in.** The web app uses a session cookie and sends `X-SAMH: 1` with every change (other
sites' pages can't add it). The Android app sends `Authorization: Bearer <token>`. Upload keys
(also bearer tokens) only work for `POST /api/ingest` and `POST /api/import/fit`.

Errors come back as `{"error": "A message meant for people"}` with a fitting status.

**Sending again safely.** Any change (POST, PUT, PATCH, DELETE under `/api/`) may carry
`Idempotency-Key: <key>` (16–100 letters, digits, `-` or `_`, made by the client). The server
does it once for each person and key, however many times it arrives: the first answer is the
route's own; the same key again after a success is answered `200 {}` with
`Idempotency-Replayed: true` and nothing is done; while the first is still being done, `409`
with code `in_progress` (try again later). A failure (4xx or 5xx, or `423 locked`) lets the key go,
so sending it again does it then. Only the key, whose it is and how it went are kept (never what
was sent), for a week, copied to a standby so a retry that reaches a new main isn't done twice.
The phone app sends everything logged through its outbox this way, each with a key it made when it
was logged. A bad key is a `400`; with no key, nothing changes.

## Accounts

| | |
|---|---|
| `GET /api/health` | `{ok, version, features}`: `features` lists what this server takes that older ones don't, for the apps to check first: `gzip-ingest` (`POST /api/ingest` gzipped), `idempotency` (`Idempotency-Key` above) |
| `GET /api/auth/config` | `AuthConfig`: server name, whether passwords are offered, the SSO button, `orchestrator` (whether tickets are taken), `passkeyRpId` (where passkeys sign in; null: not offered) |
| `POST /api/auth/passkey/options` | `PasskeySignInStart` `{username?}` → `PasskeyOptions` (see Security › Passkeys) |
| `POST /api/auth/passkey` | `PasskeySignIn` `{token, credential, app, deviceName}` → `SignedIn`, in place of the password and the code |
| `POST /api/auth/login` | `LoginRequest` → `SignedIn` (`app: true` gets a token instead of a cookie). With two-factor on: **401** `SecondStepNeeded` `{error, secondStep: {token, expiresAt, methods}}` and no sign-in yet (see Security) |
| `POST /api/auth/login/code` | `SecondStepRequest` `{token, code}` → `SignedIn` (a cookie or the app's token, as asked at the first step). 400 wrong code (the token stays, for 5 wrong codes); 401 the token expired or was used up (enter the password again); 429 too many wrong codes |
| `POST /api/auth/logout` | Ends this sign-in |
| `GET /api/auth/oidc/start?return=/path` | Off to the identity provider (Authentik…) |
| `GET /api/auth/oidc/callback` | And back |
| `POST /api/auth/app/code` | (cookie only) `AppCodeRequest` → `AppCodeResponse`: the web page hands the app a one-time code. 403 while that browser must still choose a new password or set up two-factor first (the app's sign-in would skip those steps) |
| `POST /api/auth/app/token` | `AppTokenRequest` → `SignedIn` with the app's token |
| `POST /api/auth/device/start` · `/poll` | `DeviceStartRequest` → `DeviceStart` · `DevicePollRequest` → `DevicePoll`: signing in with a code (see below) |
| `GET /api/auth/device/request?code=` · `POST /api/auth/device/decide` | (cookie only) `DeviceRequest` · `DeviceDecision` `{userCode, allow}`: the /link page |
| `POST /api/auth/orchestrator` | `OrchestratorSignIn` `{ticket, deviceName}` → `SignedIn` with the app's token. 404 when no orchestrator is set up; 401 when the ticket or the account isn't accepted |
| `GET /api/me` | `Me`: also `showDisclaimer` (show the first-run notice) and `twoFactorSetupRequired` |
| `PATCH /api/me` | `{displayName}` → `User` |
| `POST /api/me/password` | `{current, new}`. A password an admin chose (`User.mustChangePassword`: accounts made or reset before set-up and reset links) must be changed here first: until then every other route but `/api/auth/…` and `GET /api/me` answers 403 "Choose a new password first" |
| `POST /api/auth/reset/check` | `ResetToken` `{token}` (from a set-up or reset link, after `#`) → `ResetCheck` `{username, displayName, expiresAt, needsCode, lostTwoFactor, purpose}` (`SET_UP`: "Choose your password"; `RESET`). 410 when the link has run out, was used, or another reset replaced it |
| `POST /api/auth/reset` | `ResetRequest` `{token, password, code?}` → `ResetDone` `{username, twoFactorSetupNext, purpose}`. A set-up link only takes the password. For a reset with two-factor on (and not lost), `code` is a current authenticator code or a recovery code: 400 without or wrong, counted like sign-in's codes (429). Used once; signs out every sign-in; in the person's access history; `User.passwordResetAt` then says when. 410 as above |
| `GET /api/me/sessions` · `DELETE /api/me/sessions/{id}` | Signed-in browsers, apps, upload keys and connector links |
| `POST /api/me/connectors` | `ConnectorRequest` → `ConnectorLink`: an AI connector (MCP) link, shown once |

The app's browser sign-in: open `<server>/connect-app?challenge=<S256 of verifier>&state=<random>&device=<name>`
in a Custom Tab; the page sends the person to `samhealth://signed-in?code=…&state=…`; the app
then calls `POST /api/auth/app/token` with the code and its verifier.

Signing in with a code, for a device that's awkward to type on (the flip phone app):
1. The device posts its name to `/api/auth/device/start`. It shows `userCode` (`BCDF-GHJK`:
   consonants only) and `verificationUri` (`<server>/link`), or `verificationUriComplete` as a QR code.
2. The person opens that page in a browser, signed in, checks the device's name and chooses Allow or
   Deny. The same rules as `POST /api/auth/app/code`: a cookie, a password of their own, two-factor set
   up where it's asked for. Wrong codes are limited like two-factor codes.
3. Meanwhile the device posts its `deviceCode` to `/api/auth/device/poll` every `interval` seconds:
   `pending`, `slow_down` (wait the `interval` it gives), `approved` (with `user` and the app `token`),
   `denied` or `expired`. A code lasts ten minutes and works once.

It's an app sign-in like any other: in Security's list under the name the device gave, and in the
access history as approved from a browser. The browser's own key comes along, as with the app's.

Signing in through SuperAwesomeMagicalOrchestrator (when the admin has set its address: Admin ›
Server, or `SAMH_ORCHESTRATOR_URL`): the app asks the orchestrator's agent on the same device for a
ticket for the app `health` and posts it to `/api/auth/orchestrator`. The ticket is a short-lived
JWT the orchestrator signs (ES256); the server checks it against the keys the orchestrator publishes
(`<orchestrator>/api/orchestrator/keys`): signature, issuer, audience (this server's public address,
or the address the request came to), app, dates, and that it hasn't been used before. Whose account:

1. The ticket carries the person's subject at the identity provider, and that's this server's own
   provider (single sign-on is on, same scheme, host and port as its issuer): the account with that
   subject, by the same rules as single sign-on here (the allowed group, the admin group, a new
   account if that's on), from the ticket's groups, name and email.
2. Otherwise the account with the ticket's username, if it's an ordinary one: not the break-glass
   admin, not turned off, not tied to an identity provider.
3. Otherwise 401.

Refusals are logged with the reason and count against the address like wrong passwords. The session
is named after the ticket's device. A password an admin chose (an old account still flagged) still has to be changed first.

## Security

Built to HIPAA's Security Rule technical safeguards as good practice. The app isn't covered by
HIPAA and nothing says it's "HIPAA compliant". Models are in `shared/…/Security.kt`. Every route
here is the signed-in person's own (a browser or the app): never through a share (`X-SAMH-View`
answers 403), never a key or a connector link, and admins can't read anyone else's.

**HTTPS only** (`ServerSettings.httpsOnly`, `HttpsOnly`: `OFF`, `WARN`, `ON`; `SAMH_HTTPS_ONLY=off|warn|on`).
A request counts as HTTPS when it came directly over TLS, through a trusted proxy's
`X-Forwarded-Proto` (with `SAMH_TRUST_PROXY`), or at the server's `https://` public address.
Plain HTTP from the network is handled by the mode:

- `WARN` (every server's to start with, new or upgraded): answered as before, so nobody behind a
  proxy the server wasn't told to trust is locked out. It's noted in `AdminSettings.plainHttp`
  (`PlainHttpStatus`: `lastAt`, `fromHomeNetwork`, `watchingSince`, and `readyToTurnOn` once a day
  has passed with none) and in the server's log once a day. Sign-ins made over it are marked
  `attention` in the person's history ("…, over plain HTTP (not encrypted)").
- `OFF`: answered and noted in `AdminSettings.plainHttp`, with no log line.
- `ON`: redirected to the https address (301) for `GET`/`HEAD`, refused (403, `{error}`)
  otherwise, before any route reads it.

`PUT /api/admin/settings` turning it `ON` answers **409** "This page reached the server over plain
HTTP, so turning this on would lock you out. Set SAMH_PUBLIC_URL and SAMH_TRUST_PROXY first (see
README)" unless that request itself counts as HTTPS (`AdminSettings.requestOverHttps`).

In every mode, these are never refused or noted: requests from the machine itself with no proxy
headers (health checks, SSH tunnels, development), `GET /api/health`, and everything with
`SAMH_ALLOW_HTTP=true` (development and tests only; logged as a warning at start). With `ON`,
home-network addresses (private IPv4, 100.64/10, link-local, IPv6 ULA) are also taken over plain
HTTP when the admin turns on `ServerSettings.plainHttpOnHomeNetwork` (or
`SAMH_HTTP_ON_HOME_NETWORK=true`), whose risk `AdminSettings.plainHttpRisk` says. Only answers to
HTTPS requests carry `Strict-Transport-Security: max-age=31536000`, and the session cookie is
`Secure` whenever the request is HTTPS (always `HttpOnly`, `SameSite=Strict`).

**Two-factor sign-in** (accounts with a password). Single sign-on relies on its provider. A
SuperAwesomeMagicalOrchestrator ticket is a trusted sign-in like single sign-on: it's taken without
a code even when the account has two-factor on (and isn't asked to set it up when the admin requires
it), and the history records it with method `ORCHESTRATOR`. TOTP (RFC 6238: SHA1, 30-second steps, 6 digits, a
step either side taken, each code once). The secret is sealed in the person's settings and never
sent back after setup; ten recovery codes, kept only as hashes, are shown once.

1. `POST /api/auth/login` with the password → 401 `SecondStepNeeded`: `secondStep.token` lasts 5
   minutes. No cookie, no token, no session yet.
2. `POST /api/auth/login/code` `{token, code}`: six digits, or a recovery code (any case, with or
   without its hyphen; used up) → `SignedIn`. Browsers get the cookie; with `app: true` at step 1,
   the token comes in the body, so the Android app needs no browser. Wrong codes are limited per
   address and per account (5 for one address, 10 for the account, in 15 minutes) and per token (5).

The app's browser sign-in (`/connect-app`, `POST /api/auth/app/token`) goes through both steps in
the browser before the app is approved.

| | |
|---|---|
| `GET /api/security` | `SecurityOverview`: `twoFactor`, `idle`, `disclaimer`, `passwordSetByAdminAt`, `historyKeptDays`, `passwordResetAt` (when they last finished a reset), `resetPending` (`{startedAt, expiresAt, emailed}`: a reset an admin started that can still be used) |
| `GET /api/security/two-factor` | `TwoFactorStatus`: `available` (has a password), `enabled`, `enabledAt`, `recoveryCodesLeft`, `required` (the admin asks for it), `clearedByAdminAt` |
| `POST /api/security/two-factor/setup` | → `TwoFactorSetup`: `secret` (base32), `otpauthUri` (show as a QR code), `issuer`, `accountName`, `algorithm`, `digits`, `periodSeconds`, `expiresAt` (15 minutes). 409 while it's on |
| `POST /api/security/two-factor/confirm` | `CodeRequest` `{code}` (the first code from the new app) → `RecoveryCodes` `{codes, status}`: on now; the codes are shown this once |
| `POST /api/security/two-factor/recovery-codes` | `{code}` (a current code) → `RecoveryCodes`: ten new ones, the old ones stop working |
| `POST /api/security/two-factor/off` | `TwoFactorOff` `{password, code}` → `TwoFactorStatus` |
| `GET /api/security/history?days=30` | `AccessHistory` `{events, days, keptDays}`: the person's own, newest first, 1–400 days |
| `GET /api/security/sessions` | `SignInSession[]`: browsers and apps signed in (`id`, `kind`, `device`, `createdAt`, `lastSeenAt`, `expiresAt`, `current`, `signedInFrom`, `method`) |
| `DELETE /api/security/sessions/{id}` | "Sign out this one" → `SignedOut` `{count}` (the current one clears the cookie) |
| `POST /api/security/sessions/sign-out-others` | "Sign out everywhere else": every other browser and app (keys and links stay) → `SignedOut` |
| `GET /api/security/idle` · `PUT /api/security/idle` | `IdleSettings` `{choice, effectiveMinutes, adminMaximum, choices}`; `IdleChange` `{choice}` |
| `POST /api/security/disclaimer` | The first-run notice's "Got it" → `DisclaimerStatus` |

**When the admin asks everyone with a password to use it** (`ServerSettings.requireTwoFactor`): a
password sign-in by someone without it answers `SignedIn.twoFactorSetupRequired: true` (and
`Me.twoFactorSetupRequired`), and until it's set up every other route answers 403 "Set up
two-factor sign-in first…", except `/api/auth/…`, `GET /api/me`, `GET /api/security`,
`/api/security/two-factor`, `…/setup`, `…/confirm`, `/api/security/disclaimer`, and adding a
passkey (`GET`/`POST /api/security/passkeys`, `…/confirm`, `…/confirm/options`, `…/options`). Sign-ins made
before it was asked for keep working (the app's background sync); it's asked at a new account's first
sign-in too, after its set-up link. A password an admin chose (an old account still flagged) is
changed first. The same applies, whatever the server asks, at the first password
sign-in after a reset that turned a lost two-factor off (`User.twoFactorSetupDue`), with 403 "Set up
two-factor sign-in again first…".

**Passkeys** (WebAuthn, `security/Passkeys.kt`, checked by webauthn4j) for accounts with a
password here; single sign-on accounts sign in at their provider (`PasskeyList.available: false`).
A passkey sign-in takes the place of the password *and* the code: user verification (the device's
fingerprint, face or screen lock) is required, so it counts as two-factor, and it's never asked to
set an authenticator app up where the admin requires two-factor. Each passkey is tied to the RP ID,
the host of the server's public address (`SAMH_PUBLIC_URL`, else the request's host; an IP address
offers none). Answers are taken from that address's origin, and from the Android app's
(`android:apk-key-hash:…`) for each certificate in `SAMH_ANDROID_CERT_SHA256`. With high
availability, each server's address is its own, so a passkey made at one works at that address.

Sign-in:

1. `POST /api/auth/passkey/options` `{username?}` → `PasskeyOptions` `{token, publicKey, expiresAt}`:
   `publicKey` is WebAuthn's `PublicKeyCredentialRequestOptionsJSON` (base64url; `userVerification:
   "required"`; `allowCredentials` only with a username that has passkeys, else any discoverable
   passkey for this RP ID, the browser's autofill included). The challenge lasts 5 minutes, once.
2. `POST /api/auth/passkey` `{token, credential, app, deviceName}`, `credential` being the
   PublicKeyCredential's JSON (`toJSON()`, or Credential Manager's `authenticationResponseJson`) →
   `SignedIn`. 401 when anything doesn't check out (a used or expired token, another challenge, RP ID
   or origin, no user verification, a bad signature, an unknown passkey, a user handle that isn't
   the account's, a signature counter that didn't go up). Counted like wrong passwords (per address,
   per account), so 429 past the limit; a passkey that didn't work is one `SIGN_IN_FAILED` entry a
   day for each address, and a counter that went backwards (a copied key?) is its own entry, `attention`.

Where the admin requires two-factor, a password-only sign-in by someone whose second factor is a
passkey (no authenticator app) answers **401** `{error, code: "passkey_needed"}`; after a reset that
turned a lost two-factor off, the password signs in to set one up again (an app, or a passkey) as
before. Password and code still work for everyone who has them.

| | |
|---|---|
| `GET /api/security/passkeys` | `PasskeyList` `{available, passkeys, rpId, why, confirmedUntil, confirmNeedsCode}`; each `Passkey` `{id, name, createdAt, lastUsedAt, transports, aaguid, synced}` (never its key) |
| `POST /api/security/passkeys/confirm/options` | → `PasskeyOptions` for one of the account's passkeys |
| `POST /api/security/passkeys/confirm` | "It's you" before adding one: `PasskeyConfirm` `{password, code?}` (the code where two-factor is on: 400 `code_needed` without it) or `{token, credential}` → `PasskeyConfirmed` `{until}` (10 minutes, for this sign-in). Counted like sign-in |
| `POST /api/security/passkeys/options` | → `PasskeyOptions` with WebAuthn's `PublicKeyCredentialCreationOptionsJSON` (`residentKey: "required"`, `userVerification: "required"`, `attestation: "none"`, ES256/EdDSA/RS256, the account's passkeys excluded; the user handle is random, never the username). 403 `confirm_first` until confirmed |
| `POST /api/security/passkeys` | `PasskeyAdd` `{token, credential, name}` → `Passkey`. 400 when it doesn't check out, 409 when it's added already |
| `PATCH /api/security/passkeys/{id}` | `PasskeyRename` `{name}` → `Passkey` |
| `DELETE /api/security/passkeys/{id}` | → `PasskeyList`. The last one too: the password (and code) still sign in |
| `GET /.well-known/assetlinks.json` | No sign-in. Digital Asset Links naming the Android app (`app.superawesomemagical.health`, or `SAMH_ANDROID_PACKAGE`) and `SAMH_ANDROID_CERT_SHA256`, so Credential Manager lets it use this site's passkeys (`delegate_permission/common.get_login_creds`). 404 until a certificate is set |

The keys are public, so `passkeys` keeps them plainly (the database itself is encrypted), with the
signature counter, transports, AAGUID, whether it syncs, the name, and when it was made and last
used; the table is copied to a standby like the rest. Adding one where two-factor has to be set up
first counts as setting it up (those paths are open then too). History: `PASSKEY_ADDED`,
`PASSKEY_REMOVED` (`attention`), `PASSKEY_USED` (confirming with one), and `SIGN_IN` with method
`PASSKEY` ("Signed in on a browser with a passkey ("Pixel 8")").

**Automatic sign-out** (`IdleSignOut`: `OFF`, `MINUTES_15`, `HOUR_1`, `HOURS_8`, `DAY_1`,
`WEEK_1`; `WEEK_1` by default). Browsers unused for `effectiveMinutes` (the person's choice, or the
admin's `maxIdleSignOut` if that's shorter) are signed out by the server; with Off, a browser
unused for 30 days still is. The Android app's sign-in isn't ended (it syncs in the background):
the app locks itself after `effectiveMinutes` instead.

**Access history.** `AccessEvent`: `id`, `at`, `kind`, `what` (plain words), `until` and `count`
(for a day's summary), `method`, `ip` (as the server saw it; never looked up anywhere), `device`
(rough, from the User-Agent), `sessionId`/`session`, `newDevice`, `attention` (worth a look). Kinds:
`SIGN_IN` (each method: `PASSWORD`, `TWO_FACTOR`, `RECOVERY_CODE`, `SSO`, `ORCHESTRATOR`,
`APP_APPROVAL`, `PASSKEY`), `PASSKEY_ADDED`/`REMOVED`/`USED`, `SIGN_IN_FAILED` (wrong passwords or codes, one entry a day for each address,
counted), `SIGN_OUT` (signing out, automatic sign-out, an admin's), `KEY_MADE` (upload, Home
Assistant and watch keys, connector links), `TWO_FACTOR_ON`/`OFF`, `RECOVERY_CODES_MADE`,
`RECOVERY_CODE_USED`, `PASSWORD_CHANGED` (also a reset an admin started, and the person finishing it), `SHARE_VIEWED` (by the viewer's
name, one a day each, never their address), `CONNECTOR_USED` (one a day for each link),
`RECORDS_SYNCED`, `EXPORT`, `REPORT`, `DATA_PATH_CHANGED` (pausing or resuming a way out); a kind
a newer server adds reads as `OTHER`. Sealed per person, kept 400 days.

**The first-run notice.** `Notices.DISCLAIMER` (also in `DisclaimerStatus.text`) with
`Notices.DISCLAIMER_BUTTON` ("Got it"), shown once per person on whichever app they sign in on
first, while `Me.showDisclaimer` (or `DisclaimerStatus.show`) is true.

### Your own key

"Lock my data with my own key" (Security): for accounts that sign in through single sign-on
(not password accounts, not the break-glass admin), each person's sealed data can be locked with
**their own key**, which only their signed-in devices hold, so an admin can't open it. Off unless
the person turns it on; new single sign-on accounts are offered it once, after the first-run notice
(`Me.offerOwnKey`; `POST /api/keys/offer` puts the offer away). Models are in `shared/…/OwnKey.kt`;
the server's side is `server/…/keys/`.

**What it covers** (`OwnKeyText.COVERS`): everything sealed per person: the sensitive modules'
entries (with meditation sessions) and medications, supplies, the person's settings (but the few
the server needs without the key: Security's, the paused ways out, which device to use for a
reading, how screens are arranged), medical records connections and items, claims, health alerts,
progress photos (files and details), the weekly digests, webhooks' secrets, the assistant's consent
and log, where each sign-in came from, and the access history. **Not yet** (`OwnKeyText.NOT_COVERED`,
phase 2): what isn't sealed today stays protected by the database's own encryption, because the
server works out days and trends from it in SQL: device measurements (samples, sleep, workouts),
food, water and drinks, weight and body measurements, blood pressure and glucose, habits, the daily
check-in, and each day's worked-out numbers (`day_cache`). A portal sign-in on its way back
(`record_pending`, minutes long) stays under the server's key.

**Keys.** Each person's data key is 256 random bits, never stored in the clear. Sealed values say
which key they're under: `v1:` the server's, `u1:` their data key (AES-256-GCM, bound to the row as
before), `p1:` sealed to their X25519 public key (written while their key wasn't in hand: a new
sign-in's details, access history entries); photo files under it start with a marker. Only wraps
of the data key are kept (`key_wraps`):

- one per sign-in or key (browser, app, connector link, Home Assistant, watch or upload key): AES-GCM
  under HKDF-SHA256 of its token with a per-wrap salt (the server keeps only the token's hash, so
  only that sign-in opens it). Signing out or revoking deletes the sign-in and its wrap;
- the recovery key's: Argon2id (64 MiB, 3 passes; BouncyCastle) of the recovery key;
- one per share whose viewer has a key: the owner's data key sealed to the viewer's public key
  (X25519, HKDF, AES-GCM). Stopping the share deletes it.

The person's X25519 private key is sealed with their data key; the public key is plain.

**Each request** brings the key: the sign-in's wrap is opened with its token, for that request
only. The data key is also kept in memory (never written, never logged) for background work until
`SAMH_KEY_CACHE_HOURS` (24 by default) after the person's last request, and wiped on sign-out,
revoke and shutdown. Background work for them (the daily records and claims sync, the weekly digest,
reminders) runs only while it's there; otherwise it waits ("waiting for your device":
`OwnKeyStatus.waiting`) and goes on within a minute of the next request. Never with the server's
key instead.

**A locked sign-in** (no wrap yet, `Me.locked`, `OwnKeyStatus.unlocked: false`) works for
everything that isn't sealed; sealed areas answer **423** `{error, code: "locked"}` (show
`OwnKeyText.LOCKED`: "Locked: approve from your phone or enter your recovery key"). Days, trends
and Today leave the sealed parts out (`DayFeed.locked: true`); settings read as their defaults (and
saving one answers 423); exports, reports and the digest answer 423 rather than give half.

| | |
|---|---|
| `GET /api/keys` | `OwnKeyStatus`: `available`, `unavailableReason`, `state` (`OFF`, `TURNING_ON`, `ON`, `TURNING_OFF`), `unlocked`, `progress` `{done, total}` (while turning on or off), `since`, `recoveryKeyAt`, `devices` (`KeyDeviceRequest[]`, to an unlocked sign-in only), `waiting`, `waitingSince`, `cacheHours`, `lockedText`, `covers`, `notCovered` |
| `POST /api/keys/start` | → `OwnKeySetup` `{setupId, recoveryKey, confirmGroups, expiresAt, tradeOffs, newRecoveryKey}`: shown once; nothing is saved yet (15 minutes, this sign-in only). Off: a new key (403 if not `available`). On, unlocked: a new recovery key |
| `POST /api/keys/confirm` | `OwnKeyConfirm` `{setupId, groups}` (the groups `confirmGroups` named, in order) → `OwnKeyStatus`. 400 if they don't match. Turning on: saved, this sign-in wrapped, and the person's data re-sealed in the background (`TURNING_ON`, then `ON`) |
| `POST /api/keys/off` | Unlocked only → `OwnKeyStatus` (`TURNING_OFF`): re-sealed with the server's key in the background, then the key, its wraps and the waiting sign-ins are gone (`OFF`) |
| `POST /api/keys/unlock` | `OwnKeyUnlock` `{recoveryKey}` (any case, spaces or dashes) → `OwnKeyStatus`: this sign-in wrapped. 400 if wrong; limited like two-factor codes |
| `POST /api/keys/devices/{id}/approve` | From an unlocked browser or app: the waiting sign-in `{id}` gets the key → `OwnKeyStatus` |
| `DELETE /api/keys/devices/{id}` | "Not me": the waiting sign-in is signed out → `OwnKeyStatus` |
| `POST /api/keys/offer` | The offer after the first-run notice, put away |

**Turning it on**: show `tradeOffs` (`OwnKeyText.TRADE_OFFS`) and `covers`/`notCovered`, then
`POST /api/keys/start`, show `recoveryKey` once (eight groups of four, Crockford base32: 160 random
bits), ask for the groups in `confirmGroups`, `POST /api/keys/confirm`. Re-sealing runs in batches,
each value checked (opened again and compared) before it's written, and only over the value it read;
photo files are written beside, checked, then moved over. It's restart-safe (each value says which
key it's under) and its progress is `OwnKeyStatus.progress`. Sign-ins and keys that existed when it
was turned on get the key the next time they're used while it's in memory (carried over); new ones
don't.

**A new device** (a new single sign-on sign-in, the orchestrator's, a key or link made without the
key in hand) is locked and waiting from the moment it's made: its own key-encryption key is sealed
to the person's public key (`key_requests`), so only a device with the key can approve it.
1. The new device: `GET /api/me` → `locked: true`; it shows "Locked: approve from your phone or
   enter your recovery key", and offers the recovery key (`POST /api/keys/unlock`).
2. Each unlocked device: `GET /api/keys` → `devices` (`id`, `kind`, `device`, `ip`, `agent`,
   `method`, `at`); Today's Right now has an `ACCOUNT` item, `id` `key-request:<id>`, action
   `key.approve` with `ids.requestId`. The phone shows a notification for each new `id` after a sync
   (no push service).
3. `POST /api/keys/devices/{id}/approve` (or `DELETE …` "Not me"). The new device's next request
   is unlocked.

The app's own sign-in approved from a browser (`/api/auth/app/code` then `/api/auth/app/token`)
brings the browser's key with it (in memory, for minutes), and a connector link, Home Assistant,
watch or upload key made from an unlocked sign-in is wrapped as it's made.

**Shares**: an owner with their own key shares their sealed parts only with a viewer who has a key
of their own: `Share.ownerKey`, `viewerKey`, `sealedShared`, `keyNote` (say it plainly to both).
Without it, the viewer's requests for sealed parts answer 423 with `code: "locked_share"`
(`OwnKeyText.LOCKED_SHARE`); what isn't sealed is shared as before. A viewer who turns their key on
later gets the owner's the next time the owner's device checks in.

**Admins** see only `User.ownKey` (Admin › People); never a key, never recovery. Password resets
don't apply to single sign-on accounts, and `reset-admin-password` and the break-glass admin are
as before. **Backups** hold the sealed data and wraps as they are: restored, it opens with the
person's existing sign-ins or their recovery key, as before. Access history kinds: `OWN_KEY_ON`,
`OWN_KEY_OFF`, `DEVICE_APPROVED` (approved, or turned away), `RECOVERY_KEY_USED` (used, a wrong one
tried, or a new one made), `KEY_WRAPPED` (a connector link or key given the key).

**The limit**: someone who controls the server machine could change its code to catch a key while
the person is signed in. This stops casual and admin access, not a determined owner of the box.

## Profile and days

| | |
|---|---|
| `GET /api/profile` · `PUT /api/profile` | `Profile` (birth year, height, energy profile, units, time zone, `Goals`) |
| `GET /api/day/{date}` | `DaySummary`: scores with their contributors, activity, heart, sleep, food, insights |
| `GET /api/trends?days=30` (or `from=&to=`) | `Trends`: a `TrendDay` per day |
| `GET /api/series?metric=HEART_RATE&from=&to=` | `[Point]`, thinned to a few hundred points |

Each `Insight` may name the page it's about in `link` (an `AppPage`: `TODAY` for the scores,
`FOOD`, `MEDS`, `SLEEP`, `ACTIVITY`, `TRENDS`, `BODY`, `DEVICES`, `ALERTS` and each feature's page);
a tap opens it. Without a link, the apps open the page of its `module` (`AppPage.of`); with neither,
it isn't a link. Viewing a share, pages that aren't shared (and Devices and Health alerts) aren't
offered. `tone` is `"good"`, `"info"`, `"warn"`, or `"alert"` for a health alert that could need
care now, which the apps set apart in the theme's danger colours. `shownBy`
names the Today card that already shows the same thing (the day's doses: `MEDS`): the apps leave
the insight out while that card shows. The protein insight (today only) carries up to three
`suggestions` (`FoodSuggestion`, as below) and names the top one or two in its body.

### Today's feed

| | |
|---|---|
| `GET /api/feed?date=YYYY-MM-DD` (default today) | `DayFeed`: `{date, now, items, logTemperature}` for Today's "Right now" and "Your day", and whether + offers a temperature |

The day is the person's, in their time zone. Every feature that's on adds its part (the platform's
`FeatureHooks.timeline` and `now`), so the apps need no other call to draw Today's two parts.
`logTemperature` (the person's own, never in a share's view) is true where a thermometer reading
helps without Vitals on: the `thermometer` or `fever` alerts are on, feeling ill is going on, or a
ring sent skin temperature in the last week (likely body temperature needs thermometer readings).
The apps' + offers Temperature (`QuickAction.TEMPERATURE`) with Vitals on or where this says so.

`items` (`TimelineItem`) is one timeline of everything logged or recorded that day, newest first,
then the day's untimed things (`allDay`: the check-in, a cycle day, habits done, the energy budget,
whose `at` is the day's start). Each has a stable `id` (its kind and the source's id), a `kind`
(`TimelineKind`), `at` and, for things that last, `end`, a short `title` and a factual `detail`
("Changed · the one before was damp after 2 h 30 min", "Lunch · 610 kcal"), the `module` it belongs
to, the `page` (`AppPage`) a tap opens, and `ref`, what the apps can open or edit (the entry's id;
a date for a day's entry like the cycle or the check-in; none for a meal, which is several foods).

| `kind` | From |
|---|---|
| `SLEEP`, `NAP` | The night that ended that day (with its sleep score) and naps (`SLEEP`) |
| `WORKOUT` | Workouts, recorded or entered (`ACTIVITY`) |
| `WEIGHT`, `MEASUREMENT` | Weigh-ins (with body fat) and body measurements taken together (`BODY`) |
| `MEAL`, `DRINK` | Each meal as one item, at its first food logged that day; drinks; water while it's on (`NUTRITION`) |
| `DOSE_TAKEN`, `DOSE_SKIPPED` | Doses marked (`MEDICATIONS`; without it, hormone medications' under `HORMONES`) |
| `DOSE_CHANGE` | A hormone medication's start, or a change to its dose or schedule (`HORMONES`) |
| `BATHROOM`, `LEAK`, `PRODUCT_CHANGE`, `PELVIC_FLOOR` | The bladder and bowel diary: trips, bowel movements and catheters; leaks, bowel accidents and wet nights; changes, with how the one taken off was; pelvic floor sets (`CONTINENCE`) |
| `MOOD`, `CALM`, `JOURNAL` | Moods, calm practice, journal entries by kind only (`MIND`) |
| `CALM` (page `MEDITATION`) | Each finished guided meditation: "Meditated 10 min" · its title; `ref` is the session's id, `end` when it ended (`MIND` while Mind is on, otherwise no module: never shared) |
| `CHECK_IN` | The day's check-in (`MIND` when that's on, otherwise no module), and Autism & ADHD check-ins (`NEURO`) |
| `ENERGY`, `OVERLOAD`, `FOCUS`, `ROUTINE` | The energy budget, times things got too much, focus, routines done (`NEURO`; the energy budget under `MIND` with Mind's energy budget and without Autism & ADHD) |
| `SYMPTOM` | Symptoms and migraines (`SYMPTOMS`) |
| `ILLNESS` | Feeling ill: "Started feeling ill", each day's "Feeling ill: day N" with its check-ins, tests, and "Feeling better" (`SYMPTOMS`, with `Fields.SYMPTOMS_ILLNESS`); `page` `ILLNESS`, `ref` the episode's id |
| `BLOOD_PRESSURE`, `GLUCOSE` | Each reading; a sensor's day as one item, with its time in range (`VITALS`) |
| `HABIT` | Habits done that day, by hand or by what's recorded (`HABITS`) |
| `APPOINTMENT` | The day's appointments, later ones too (`APPOINTMENTS`); `videoLink` until it's over, for Join (the person's own feed only: never a share's) |
| `VOICE_PRACTICE`, `TRANSITION_MOMENT` | Voice practice; moments of euphoria and dysphoria (`TRANSITION`) |
| `CYCLE_DAY` | The day logged, as its day in the cycle: bleeding, pain and symptoms (`CYCLE`) |
| `PHOTO` | Photos added, by album and pose (`PHOTOS`) |
| `HEALTH_ALERT` | Health alerts that began that day (no module, never shared) |
| `CLAIM` | An insurance claim that was denied, on the day of the care it was for (`allDay`; no module, never shared): "A claim was denied" · provider · what it was for; `page` `CLAIMS`, `ref` the claim's id. Claims that were paid, partly paid or are pending are never on the timeline |
| `OTHER` | A kind this version doesn't know (a newer server's): show its title and detail |

`now` (`NowItem`) is only for today and only for the person's own account: the few live things,
most pressing first (`priority`, higher first; then the soonest `at`), each with one `action`
(`NowAction`: a `label`, an `action` key and the `ids` it needs). `progress` (0–1) is there where it
means something.

| `kind` | When | `action` (`ids`) |
|---|---|---|
| `HEALTH_ALERT` | An alert not put away (last 36 h); one that could need care now says when to call emergency services. Priority 100 urgent, 90 a doctor's look, 60 to keep an eye on | Open: `alert.open` (`alertId`) |
| `DOSE_OVERDUE`, `DOSE_DUE` | Today's scheduled doses not marked: past their time (85), or due within the hour (80) | Take: `dose.take` (`medicationId`, `scheduledFor`) |
| `APPOINTMENT_SOON` | The next three in the next seven days, not over yet: today 75, tomorrow 55, later 35. A video visit from 15 minutes before until it ends: 85, detail "Starts at 2:30 PM · with Dr Patel · opens zoom.us" ("Now, until 3:00 PM · …" once begun) | Open: `appointment.open` (`appointmentId`); a video visit then: Join, `appointment.join` (`appointmentId`, `url`: the device opens it, https only; an app that doesn't know it opens the appointment) |
| `WEARING` | What's on now (bladder and bowel), with how long and the usual: 70 once a change reminder is due, else 45 | Change: `continence.change` (`supplyId`) |
| `VOICE_PRACTICE_DUE` | With a voice plan, no practice yet today, not a rest day, from its reminder time (40) | Start: `voice.start` (`lessonId`, the next lesson) |
| `FOOD_TODAY` | Food so far against the day's target (30) | Add: `food.add` (`meal`, the meal it is now, and `date`) |
| `ENERGY_TODAY` | The energy budget: what's left, or a nudge to set it (65 when running low, else 25 or 20) | Add: `energy.add` (`date`) |
| `CLAIM_DENIED` | A claim the insurer newly denied (`Claim.deniedSeenAt` in the last 30 days), until it's opened (`GET /api/claims/{id}`), marked seen or put away: "A claim was denied", detail "{provider}, {Nov 3}" (the year added when it isn't this one). `id` `claim:<claimId>`, `page` `CLAIMS`, no module (50) | Open: `claim.open` (`claimId`) |
| `ILLNESS_CHECK_IN` | Feeling ill: "How are you feeling today?" while an episode is open and there's no check-in today, its line as the detail (60; 72 once it's worth a call to a doctor). After today's check-in, "Worth a call to your doctor" while that holds (72, no action); "Time for another COVID test" 48 hours after a negative home test, for a day (58, no action). `page` `ILLNESS`, `module` `SYMPTOMS` | Check in: `illness.checkin` (`episodeId`) |
| `WIND_DOWN` | "Wind down", from 30 minutes before the person's wind-down time (`MeditationSettings.time`) to 3 hours after, with the reminder on or after meditating in the last week; gone once one's begun tonight. `id` `meditation:wind-down:<evening's date>`, `page` `MEDITATION`, no module (30) | Start: `meditation.open` (`meditationId`: the one used last, else `wind-down-10`) |

Without numbers about food (`FieldLayout.foodNumbers` false: eating disorder recovery), meals have
no calories and `FOOD_TODAY` says which meals were logged, with no `progress`. With water turned
off, water isn't listed. Viewing a share (`X-SAMH-View`), `now` is empty and `items` keeps only the
shared features' items: never health alerts or claims (`FeatureHooks.ownOnly`: they aren't even
asked), nothing without a module, and no page the viewer can't open; meals lose their calories when the owner's or the viewer's numbers about food are off.

## Food

| | |
|---|---|
| `GET /api/food/{date}` | `FoodDay`: entries, water, totals and the day's target |
| `POST /api/food/entries` | `FoodEntryInput` → `FoodEntry` (without a `food`: `name`, `nutrients` and an optional `serving` label, like "about 180 g") |
| `PATCH /api/food/entries/{id}` · `DELETE …` | `FoodEntryChange` → `FoodEntry` |
| `GET /api/food/processed?from=&to=` | `ProcessedRange`: each day's share of calories from ultra-processed foods, and the range's (up to a year; 404 while `food.processing` is hidden) |
| `POST /api/food/copy` | `{from, to, meal?}`: copies a day's meal (or whole day) to another day |
| `GET /api/food/suggestions?date=&meal=` | `FoodSuggestions`: ideas from the last 120 days for `meal` (without one, the meal it is now in the person's time zone: breakfast until 10:30, lunch until 15:00, a snack until 17:00, dinner until 21:30, then a snack) |
| `GET /api/foods/search?q=` | `FoodSearch`: the person's foods (`mine`), then in `online` USDA FoodData Central's everyday foods (Foundation, SR Legacy, FNDDS; up to 8) and packaged foods (Branded; up to 15), then Open Food Facts' (English names only) where it's switched on and USDA found fewer than 5. Each food once: one with the barcode of a food before it (leading zeros aside) or the same name and brand is left out. The apps put the person's Mealie recipes after `mine`. `onlineError` says, in plain words, when nothing could be asked (no USDA key, turned off, paused) or nothing answered |
| `GET /api/foods/barcode/{code}` | `Food`: the person's own, else USDA's packaged food with exactly that `gtinUpc` (digits only, leading zeros aside; searched as scanned and as a 12-digit UPC-A, 13-digit EAN and 14-digit GTIN), else Open Food Facts' where it's switched on. 404 when nobody knows it (a miss is kept a day); 409 with a plain sentence when neither can be asked (no USDA key and Open Food Facts off) |
| `GET /api/foods/recent` | `[Food]`: the person's foods, most used first |
| `POST /api/foods` · `PUT /api/foods/{id}` · `DELETE /api/foods/{id}` | The person's own foods |
| `DELETE /api/foods` | `FoodsCleared {removed}`: clears all the person's foods (their own, and ones logged from the food database). Diary entries keep their name and nutrients; their `foodId` is cleared, as when one food is deleted |
| `GET /api/shopping` · `POST` · `PATCH /api/shopping/{id}` · `DELETE /api/shopping/{id}` · `DELETE /api/shopping/bought` | `ShoppingList`: the person's shopping list (sealed in their settings, `food.shopping`; up to 200 things), each change answered with the whole list. `ShoppingAdd {name?, food?}` adds a name or a food (kept without its grade); `ShoppingChange {checked}` ticks one off; `/bought` clears what's ticked. Never shared |
| `GET /api/food/targets` · `PUT` | `NutrientTargets` / `NutrientTargetsChange`: each nutrient's reference intake, upper limit and the person's own target |
| `POST /api/water` · `DELETE /api/water/{id}` | `WaterEntry` |
| `GET /api/recent?hours=24&device=` | `RecentReadings`: the last hours as recorded (1–72, default 24), from one device or all: the nights and naps in it with their stages, and heart rate, blood oxygen, HRV, stress, breathing, temperature and steps (hourly), each with its points and a summary. Never shared |
| `GET /api/temperature/likely?hours=24&device=` · `PUT` | `LikelyTemperature` / `LikelyTemperatureInput {show?, keep?}`: likely body temperature, an estimate from the ring's skin temperature and the person's own thermometer readings (see "Likely body temperature" below). Shared only where both Sleep and Vitals are (otherwise an empty answer); `PUT` is the person's own |
| `GET /api/mealie` · `PUT` · `DELETE` | `MealieStatus` / `MealieConnect`: the person's Mealie (its address and an API token, checked with Mealie before it's saved; the token is never returned) |
| `GET /api/mealie/recipes?q=` | `MealieRecipes`: recipes in Mealie (2+ characters, up to 10), each with one serving as a `Food` when it has nutrition there |
| `GET /api/mealie/recipes/{slug}` | `MealieRecipe` |
| `GET /api/mealie/plan?date=` | `MealiePlan`: the day's meal plan in Mealie, in meal order, each marked when it's already logged |

**How processed (NOVA).** Foods and diary entries carry `processing` (NOVA group: `UNPROCESSED`,
`CULINARY`, `PROCESSED`, `ULTRA_PROCESSED`) and `processingFrom` (`YOU`, `OPEN_FOOD_FACTS`,
`INGREDIENTS`, `NAME`), told on the server (`food/Nova.kt`) from what it already has: the person's own
say (`FoodEntryChange.processing`, remembered on the food), Open Food Facts' `nova_group`, a packaged
food's ingredient list (a public list of ultra-processing markers), then a best guess from a clear
name. Nothing new leaves the server. `FoodDay.processed` and `ProcessedRange` give a `ProcessedShare`:
ultra-processed calories out of the calories that could be told; unknown calories are never counted
as not ultra-processed. Shown while `Fields.FOOD_PROCESSING` is on (default) and amounts of food show;
in the report's Food section and the export's `food.csv` (`nova_group`, `nova_from`).

**Mealie** (mealie.io, the self-hosted recipe manager) is each person's own. Its recipes' nutrition
is free text per serving ("320 kcal", "12 g", "650 mg"; kilojoules become kilocalories, sodium and
cholesterol are milligrams unless they say grams); without calories, they come from the
macronutrients; with neither, there's nothing to log. A logged recipe joins the person's foods with
`source: MEALIE` and `ref: "mealie:<id>"`, and takes the recipe's numbers as they are each time
it's logged. Plan entries' meals: breakfast, lunch, dinner (and sides), and snacks (and desserts and
drinks). Nothing is written to Mealie. `/api/mealie` is never reachable through a share. Private
addresses follow the `webhooksPrivateNetworks` setting; any-address, cloud metadata and redirects
are refused. Mealie before version 2 (no households) has its group's plan.

Suggestions are single foods and whole meals the person has had (one day's meal of 2–5 things),
ranked by how often they have them at that meal and overall, how lately, how much of the day's
protein gap they'd close (and protein for their calories), less when they'd go well over the
calories left; at most five, with a whole meal among the first three when there is one. No history,
no suggestions. Each `FoodSuggestion`'s `items` are `FoodEntry`s ready to log, one
`POST /api/food/entries` each (`FoodEntry.toInput`: the person's food when it was one, else its
name and nutrients); `why` is plain words and never an amount ("You often have this at dinner",
"You had this on Tuesday"). For someone in eating disorder recovery (the `eating-disorder`
condition), `showNumbers` is false and `gap` absent: the ranking goes by habit alone, the apps show
no amounts, and Today has no food insights with amounts or targets (protein, calories; water
without its numbers).

**Vitamins and minerals.** `Nutrients.micros` maps each `Micronutrient` (the finer fats, minerals
and vitamins, each in its `unit`) to an amount; with `fiber`, `sugar`, `saturatedFat` and
`sodiumMg` (the `ExtraNutrient`s), a nutrient that's missing is unknown, never 0, and sums and
servings keep it that way (`Nutrients.plus`, `times`). Entries stored before micronutrients read
with none. USDA foods carry each `Micronutrient` FoodData Central gives, by nutrient number (per 100 g
in its own unit, G, MG or UG; vitamin A as RAE, vitamin D as D2 + D3 or from a label's IU, folate as
DFE; omega-3 has no one number and is left out), per serving where there is one (a packaged food's
label, a survey food's first real portion), else per 100 g. Open Food Facts foods carry every `Micronutrient.offKey` the product has (grams per
100 g, turned into each unit with `fromGrams`; per serving where the label gives a serving, using
the `_serving` value for what's only given that way). What a person types (`POST /api/foods`,
`PUT`, and `POST /api/food/entries` with `nutrients`) is checked: each micronutrient 0 or more and
at most 2,000 g, 100,000 mg or 1,000,000 µg, else 400; a database food's odd values are dropped.
`FoodDay.target` (and `DaySummary.nutritionTarget`, `Trends.nutritionTarget` for the last day)
carries `micros` (`MicroTarget`: `amount`, `upper` where an upper limit applies to food, `custom`
for the person's own) and `fiberG`, `sugarG`, `saturatedFatG`, `sodiumMg`, with `microBasis`
("Adult reference intake, female values"). The reference intakes are the US National Academies'
DRIs as the NIH Office of Dietary Supplements lists them (RDA or AI; the UL), by age (19–50, 51–70,
71 and over; 30 without a birth year), with the female, male or average values of the person's
chosen `EnergyProfile` (the calorie formula's choice, never inferred); sodium's 2,300 mg limit;
saturated fat under 10% and trans fat under 1% of the day's calories; cholesterol 300 mg; total
sugars 90 g (the EU's reference intake); and in pregnancy (the life stage, with the cycle on) at
least 600 µg folate, 27 mg iron and 220 µg iodine. Someone viewing a share that leaves out the
cycle gets the targets without pregnancy's. `GET /api/food/targets` lists every nutrient by key
(`ExtraNutrient` or `Micronutrient` name) with its `reference`, `upper` and `own`, plus `basis`
and `source`; `PUT` with `{own: {"IRON": 15}}` replaces the person's own (sealed in their
settings; each more than 0 and within the maxima above; a key left out goes back to the
reference). `TrendDay` has `fiber`, `sugar`, `saturatedFat`, `sodiumMg` and `micros` where a food
that day carried them. At most one gentle insight a day looks at the week before (`salad`, linking
to `FOOD`): fibre or a vitamin or mineral under its target on at least 4 of the 7 days, counting
only days where at least half the foods carried it, and only when 5 of the 7 do. It's never shown
in eating-disorder recovery or with the field `nutrition.micros` ("Vitamins & minerals", on by
default) hidden; the apps hide the Food section, a food's micronutrients, "More nutrients", the
Trends chart and the targets the same way. The CSV export's `food.csv` and `daily.csv` have a
column for each (`fiber_g`, `sugar_g`, `saturated_fat_g`, `sodium_mg`, `iron_mg`, `vitamin_d_ug`…),
empty where nothing carried it; the connector's `food_log` and `day` add the totals the foods
carried.

**Grades.** Foods sent to the person (search, barcode, `recent`, saving one, Mealie's recipes and
meal plan, the shopping list) carry `grade: FoodGrade {letter, reasons}`: A, B, C, D or F for how
well the food fits their own goals (`food/Grades.kt`, pure). The base is Nutri-Score's profile
(2023 thresholds for general foods) per 100 g: points for energy, sugars, saturated fat and salt,
less fibre and protein (protein only while the first four are under 11, or always with Build
muscle); without a serving's weight, per 150 kcal and without energy. The person's conditions make
the matching points count 1.5 times (Type 1 or 2 diabetes: sugars; High blood pressure: salt; High
cholesterol or heart health: saturated fat), a weight goal makes energy count 1.5 (losing) or 0.5
(gaining) times, and one serving against the day's targets moves it: 20 % of the protein (−2), 15 %
of the fibre (−1), 20 % of up to two vitamins or minerals aimed for (−1 each), and 30 % of the
sodium, 40 % of the sugar, 35 % of the saturated fat, 25 % of the carbs with diabetes or 35 % of the
calories when losing (+2 each). Letters: A ≤ 0, B ≤ 2, C ≤ 10, D ≤ 18, F above; with sugars,
saturated fat and sodium all unknown, never better than B. Two or three reasons in neutral words
("Lower in fibre", "High in sodium for your blood pressure goal", "Good protein for your goal").
No grade while the field `food.grades` ("Food grades", on by default) is hidden, in eating
disorder recovery, or through a share (`/api/foods`, `/api/mealie` and `/api/shopping` never are).

## Body, workouts, sleep, check-ins

| | |
|---|---|
| `GET /api/measurements?metric=WEIGHT&days=365` | `[Sample]` |
| `POST /api/measurements` · `DELETE /api/measurements/{id}` | `MeasurementInput` → `Sample` (kept on the person's "Entered by hand" device; a body temperature only from 30 to 45 °C, see below) |
| `GET /api/workouts?days=30` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Workout` |
| `GET /api/sleep?days=30` | `[SleepSummary]` |
| `POST /api/sleep` · `DELETE /api/sleep/{id}` | `SleepSession` entered by hand |
| `GET /api/checkins/{date}` · `PUT /api/checkins/{date}` | `CheckIn` |

## Devices and data in

| | |
|---|---|
| `GET /api/devices` | `[Device]` |
| `PATCH /api/devices/{id}` | `{name}` → `Device` |
| `DELETE /api/devices/{id}` | Forgets a device and everything it recorded (and any choice of it) |
| `GET /api/devices/choices` · `PUT` | `DeviceChoices`: which device to use for a reading, and for sleep |
| `GET /api/devices/compare?a=&b=&days=14` | `DeviceComparison`: two devices side by side over 1–90 nights (`a` the one to compare against, `b` the one being checked; without them the server picks, a strap first, then the devices with the most readings), each night with both devices' own sleep and their `ComparedValue`s, and over them all a `ComparedMetric` for each `CompareKey` (`difference` is b − a on average, `apart` how far either way, `lowest`/`highest` the spread). Never shared |
| `POST /api/devices/upload-keys` | `UploadKeyRequest` → `UploadKey` (shown once) |
| `POST /api/ingest` | `IngestBatch` → `IngestResult` |
| `POST /api/import/fit` | multipart `file` (one or more `.fit`) → `FitImportResult` |

`POST /api/ingest` is idempotent: a sample is identified by device, metric and start time, a
sleep session and a workout by device and start time, so the app can resend a whole day
whenever it likes. It also takes the batch gzipped (`Content-Encoding: gzip`, the JSON inside;
`features` in `/api/health` says so), which the phone sends wherever the server takes it (a few
times smaller, which matters on a satellite link): unpacked a stream at a time, never past 32 MB
(`413` when it would be, however small the packed body), any other encoding `415`. Batches over 20,000 samples are refused; send them in parts. A device's `kind`
is a `DeviceKind`: `COLMI_RING`, `PEBBLE`, `GARMIN`, `HEALTH_CONNECT`, `GADGETBRIDGE`, `FIT_FILE`,
`PHONE`, `HEART_RATE_STRAP` (any standard Bluetooth heart rate strap, worn on the chest),
`BP_MONITOR`, `GLUCOSE_METER`, `SCALE`, `THERMOMETER`, `PULSE_OXIMETER` (devices using Bluetooth's
standard health profiles, read by the phone app itself), `FITNESS_SENSOR` (a bike speed and
cadence sensor or a running foot pod) and `FITNESS_MACHINE` (a smart trainer, treadmill, rower or
cross trainer: Bluetooth's fitness machine profile), which the phone records as a workout (source
`sensor`) with its distance a minute at a time (`DISTANCE` samples), `MANUAL` or `OTHER`.

**Low batteries** (`DeviceBattery` in `shared/…/Health.kt`): a device whose battery, reported in
the last 6 hours, is at 30% or under is low. After each sync the phone looks at `GET /api/devices`
and tells of each one once by its own notification (the "Device battery" channel; typed-in
readings, FIT files and the phone itself aren't counted); once that device is back above 40% it has
been charged, and the next drop tells again. The `device.battery_low` webhook fires at the same 30%.

**Standard health devices.** The phone app pairs blood pressure monitors, glucose meters, scales
(Weight Scale and Body Composition, with the User Data Service's consent for a shared scale),
thermometers and pulse oximeters itself, and sends their readings as one device each: a cuff's in
`bloodPressure` (with `irregularPulse` where its measurement status says), a meter's in
`glucose` (only the records after the last one it sent; control-solution tests and faulty strips
are left out, carbs and the like go in its `note`), a scale's as `WEIGHT`, `BODY_FAT`,
`MUSCLE_MASS` and `BODY_WATER` samples, a thermometer's as `BODY_TEMPERATURE` (°C, 30–45, apart
from a ring's `SKIN_TEMPERATURE`), and an oximeter's as `SPO2` and `HEART_RATE` samples (spot
checks as they are, continuous readings a minute each). These are spot readings: see below.

**Comparing two devices.** Readings are set side by side only over the time both measured: heart
rate five minutes at a time, the rest half an hour at a time (`ComparedValue.pairs` counts the
spells). Steps are compared over only the hours of the day both counted at least 20 in (a phone
counts only while it's carried; rings keep steps by the hour), a reading over several hours shared
out between them; their `pairs` are those hours, and `ComparedMetric.pairs` adds them up. A night
is both devices' sleep together, or 10 pm to 7 am without any; sleep is each device's own.
`BEDTIME` and `WAKE` are minutes after 6 pm on the evening before the night's `date` (the morning
it ended), in the person's time zone. Nights are newest first, and only those either device
recorded something in. With fewer than `DeviceComparison.ENOUGH` (3) nights or days for a thing,
the apps say it's early rather than how far apart the devices usually read.

A device sent with only an id for a name (Health Connect's own count of the phone's steps sends
one) is called "Phone" for that, or by its kind otherwise; a saved name that was only an id gives
way to a real one on the next sync, and a name the person chose is never changed.

### More than one device

When two devices measure the same thing (a ring and a watch, say), the server works out its own
number from both (`server/…/insights/Combine.kt`). With one device, its numbers are used as they
are. `DaySummary.combined` lists each reading more than one device measured that day (or that the
person chose one of several for): the result, each device's value and share (`SourceValue.weight`,
0–1), and `how`, in plain words. `SleepSummary.combined` does the same for a night.

- **Steps, distance, active calories, floors:** each quarter hour, the device that counted most.
  The same walk isn't counted twice, and a device taken off doesn't lose the steps the other
  counted. Hourly steps come from the same quarter hours. A reading longer than an hour (a day's
  total from Health Connect, say) is spread over its time but only tops up what the others
  counted then.
- **Spot readings:** a device used now and then rather than worn (`BP_MONITOR`, `GLUCOSE_METER`,
  `SCALE`, `THERMOMETER`, `PULSE_OXIMETER`) doesn't stand in for what a worn one measured: where a
  ring, watch or strap measured heart rate, resting heart rate, blood oxygen or breathing that day,
  a spot device's readings of the same are left out of the day's numbers and the 24 hours'
  merged line, unless the person chose that device for the reading. With nothing worn, they count.
- **Heart rate:** merged every 5 minutes (each device's average there, then the average of the
  devices that had readings), so one that samples every minute doesn't outweigh one that samples
  every five. Where a chest strap measured, its reading alone is used: it reads the heart's own
  electrical beat. Average, lowest and highest come from the merged line; so does the day's chart.
- **Resting heart rate:** the devices' own resting figures where they give them (weighted as
  below); otherwise the lowest the merged night line stayed (the lowest three five-minute points
  in a row).
- **HRV, blood oxygen, breathing rate, skin temperature, a device's temperature deviation and
  stress:** each device's own night value (for stress, its day's), weighted by how much of the
  night (or day) it measured and how well it suits the reading:

  | | Ring (finger) | Watch (wrist) | Strap (chest) | Phone | Other |
  |---|---|---|---|---|---|
  | Resting heart rate | 1.0 | 0.8 | 2.0 | 0.2 | 0.6 |
  | HRV | 1.0 | 0.6 | 2.0 | 0.1 | 0.5 |
  | Blood oxygen | 1.0 | 0.5 | 0.2 | 0.1 | 0.5 |
  | Breathing rate | 0.9 | 0.7 | 1.0 | 0.2 | 0.6 |
  | Skin temperature, temperature deviation | 1.0 | 0.5 | 0.3 | 0.1 | 0.5 |
  | Stress (the day's) | 0.6 | 1.0 | 1.0 | 0.2 | 0.7 |
  | Time asleep | 1.0 | 0.9 | 0.3 | 0.4 | 0.7 |

  A Colmi ring is a finger; a Pebble or Garmin a wrist; a heart rate strap (`HEART_RATE_STRAP`) the
  chest; Gadgetbridge, Health Connect and other devices by their name ("strap", "hrm", "H10" before
  "ring", then "watch", "band"…). How much it measured: up to 90 minutes from
  each reading, against the night's length (one reading is the device's summary, and counts in
  full); under half is noted "only part of the night".

  HRV and skin temperature read differently on a finger and a wrist, so each device is compared
  with its own usual first (the median of its last 14 nights, once it has 3): the combined
  difference (for HRV, as a share) is shown on the scale of the device that counts most, its
  usual plus the difference. Until a device's usual is known, it isn't used ("still learning its
  usual"); until any is, the best-suited device's own value is. The skin temperature difference
  is the day's temperature deviation, unless a device gives one of its own.

  A device far from its own usual while another isn't counts for a quarter of its weight ("far from
  its usual": HRV 35%, blood oxygen and breathing 3, temperature 1 °C, stress 25).
- **Sleep:** nights from different devices that overlap by more than half are one night. Bedtime
  and waking are averaged where they're within 45 minutes of each other, otherwise the staged
  device's; the stages come from the device that tells them apart (light sleep takes up any
  difference, so the stages add up); time asleep is a weighted average (a night with no stages
  counts half). Nights entered by hand stay as they are; the main night and naps are picked as
  before.

`DeviceChoices` picks one device for a reading (`MetricChoice`: `metric` and `deviceId`) and one
for sleep (`sleepDeviceId`); a reading with no choice is combined. A chosen device's values are
used alone (it has weight 1, the others 0, "not chosen"); on a day it has none, the readings are
combined and `how` says so ("You chose the watch, which had none that day. …"). Choices can be made
for steps, distance, active calories, floors, heart rate, resting heart rate, HRV, blood oxygen,
breathing rate, skin temperature, temperature deviation and stress; others, and devices that
aren't the person's, are refused with 400. Changing the choices (or renaming or forgetting a
device) works every day out again. A share sees the combined numbers for what it's shown, never
the choices.

## Health alerts

| | |
|---|---|
| `GET /api/alerts?days=30` | `HealthAlerts`: the last 1–400 days' `HealthAlert`s, newest first (after a fresh look at the readings), the person's `AlertSettings`, what it's `watching` (`AlertWatch`: what, how, and whether it can), `limits`, what alerts can and can't do, and `tuning` (`AlertTuning`s: what the person's answers have tuned, below). Never shared |
| `PUT /api/alerts/settings` | `AlertSettings` → `AlertSettings`, kept within its limits (high heart rate 100–180 bpm, low 30–60 bpm, low blood oxygen 85–94%). Without `illnessSensitivity` (an older app), the saved one stays; the answer always has it |
| `POST /api/alerts/seen` · `POST /api/alerts/{id}/seen` | Marks every alert, or one, seen |
| `POST /api/alerts/{id}/dismiss` | `AlertDismiss` (`{feedback, illness}`: an `AlertFeedback`, or for an alert on getting ill an `IllnessFeedback`, or none) → `HealthAlert`: put away, with why. It stays in the list |
| `DELETE /api/alerts/tuning` | Lets go of what the person's answers taught the illness check: every sign back as it started. → `HealthAlerts` |

The server watches what the devices send for a heart rate that stays high at rest or low while
awake, an irregular rhythm from a chest strap (`IRREGULAR_RHYTHM`, the share of a five-minute
window's stretches that looked irregular, worked out on the phone), blood oxygen that stays low or
dips at night, the signs of getting ill against the person's own usual, and a resting heart rate
that stays up (`AlertKind`). With `rhythm` on, a blood pressure monitor that flags an irregular
pulse (`BloodPressure.irregularPulse`) on 2 or more readings within 14 days raises
`IRREGULAR_PULSE` (`DOCTOR`): "Your blood pressure monitor noticed an irregular pulse. This is worth
mentioning to a doctor; it can have many causes." It never names a condition; flags each within 14
days of the last are one alert, keyed by the first.

Spot readings (`Combine.SPOT_KINDS`: a fingertip pulse oximeter, a cuff, a thermometer; or one
typed in) are moments: their heart rate never makes or props up a high or low heart-rate spell
(those need a worn device's readings, 3 or more over 9 minutes). Their blood oxygen counts as taken
awake and still (see `oxygenAtRest`), never as a night's dips, and a ring's or watch's reading
within 2 minutes of an oximeter's is left out, so one moment is counted once. Each alert says how soon to act (`AlertLevel`: `URGENT` could need
care now, and its `advice` says when to call emergency services; `DOCTOR` is worth a doctor's look;
`WATCH` worth keeping an eye on), what happened and when (`start`, `end`), the readings behind it
(`evidence`) and the `devices` they came from. A spell is one alert, brought up to date as it goes
on, and never less serious than it was. Alerts are sealed, never shared and never in the digest.
Today's `/api/day` puts the active ones (not put away, from the last day and a half) first in
`insights`, with `tone` `"alert"` (urgent) or `"warn"` and `link` `ALERTS`. A new alert, or one that
becomes more serious, goes out once by notification (with `AlertSettings.notify`; it opens
`/alerts`) and to webhooks subscribed to `HEALTH_ALERT` (its level only, unless the hook includes
details). Appointments suggest asking about urgent and doctor's-look alerts not explained away.

### Signs of getting ill

`GETTING_SICK` compares last night's resting heart rate, HRV, temperature and breathing with the
four weeks before (the median, and how far values usually stray: 1.4826 × the median absolute
deviation, the "spread"; at least 7 nights). A sign counts when it's past both its floor and a
number of spreads; `RESTING_HEART_RISE` is the resting heart rate up three days running.
`AlertSettings.illnessSensitivity` (`IllnessSensitivity`) sets how readily:

| | Signs together | Resting heart rate up | HRV down | Temperature up | Breathing up | Spreads | Resting rise, 3 days |
|---|---|---|---|---|---|---|---|
| `FEWER` ("Fewer alerts") | 3 of 4 | 3 bpm | 15% | 0.3 °C | 1.0 a minute | 2 | 12 bpm |
| `BALANCED` (the default, as before) | 2 of 4 | 3 bpm | 15% | 0.3 °C | 1.0 a minute | 2 | 10 bpm |
| `EARLIER` ("Earlier") | 2 of 4 | 2.5 bpm | 12% | 0.25 °C | 0.8 a minute | 1.75 | 8 bpm |

(Each sign is past the larger of its floor and that many spreads; HRV's spread is taken as a share
of its median.) In the second half of a cycle, a warmer, faster heart counts only with HRV or
breathing too.

**What the person says.** An alert on getting ill (`HealthAlert.aboutIllness`: `GETTING_SICK` and
`RESTING_HEART_RISE`) keeps the signs behind it (`signs`, `IllnessSign`s) and is put away with
`AlertDismiss.illness` (kept as `illnessFeedback`, apart from `feedback` so an older app still reads
the list): `FELT_FINE` "I felt fine", `GETTING_SICK` "I was getting sick" or `SOMETHING_ELSE`
"Something else explains it (alcohol, workout, stress…)". Per sign, per person:

- "I felt fine" is counted for each sign behind the alert; from the second time, each raises that
  sign's floor and spreads (and, for resting heart rate, the three-day rise) by 0.1 × the default,
  up to 1.5 ×.
- "I was getting sick" takes each of its signs a step (0.1) back toward the default; back there,
  the sign's counts are let go.
- "Something else explains it" changes nothing; neither does the same answer given twice.

`HealthAlerts.tuning` lists each sign that's tuned (`AlertTuning`: `sign`, `factor` 1.1–1.5,
`feltFine`, `gettingSick`, and `text`, "Tuned to you: temperature counts a little less (3 alerts
you said you felt fine)"); `DELETE /api/alerts/tuning` resets them all. It's kept sealed in the
person's own settings (`alerts.tuning`, under their own key where they have one).

**Hormone therapy.** With Hormone therapy on, for 14 days after a change to it (a dose or schedule
change, or a hormone medication started: `DoseChange.at`, not one still to come), the illness check
needs one more sign (3 of 4, or all 4 with fewer alerts), the resting rise also needs HRV,
temperature or breathing past the usual on the latest night, and both say "Your body's still
adjusting to a recent change in your hormone therapy, so your usual may shift."

### Alerts that start off

`AlertSettings.extra` (`ExtraAlerts`) holds a switch for each of these, all off until the person
turns them on (saved without `extra`, by an older app, what was saved stays). Each is listed in
`watching` with what it watches for, on or not ("Turned off. …" while off, then what it reads from
or still needs). `ExtraAlert` has each one's name and words; `insights/ExtraRules.kt` has the
cut-offs with their sources.

| Switch (`ExtraAlerts`) | `AlertKind` | When | Level |
|---|---|---|---|
| `fever` | `POSSIBLE_FEVER` | Skin temperature (`SKIN_TEMPERATURE`) 1.0 °C over the person's usual for that time of day (the median within an hour of it on at least 7 of the four weeks before) for 2 hours, or 0.6 °C with last night's resting heart rate and breathing both past the usual; or the night's own deviation (`TEMPERATURE_DEVIATION`) at the same lines. Not during a workout or the hour after; in the luteal phase, only with HRV or breathing too. Says "Check with a thermometer": 38 °C / 100.4 °F is a fever (NHS, CDC), 39.4 °C / 103 °F means a doctor now (MedlinePlus), 40 °C / 104 °F or red-flag symptoms mean emergency services. Also turns on `thermometer`'s rules, and a thermometer reading takes this alert over (below) | `WATCH` |
| `thermometer` (also on with `fever`; saved without it, by an older app, what was saved stays) | `POSSIBLE_FEVER`, `LOW_TEMPERATURE` | A `BODY_TEMPERATURE` reading (a thermometer, or typed in) of 38 °C / 100.4 °F or more is a fever (NHS "Fever in adults"; CDC): rest and fluids, a doctor if it lasts more than 3 days. Fever readings each within a day of the last are one spell (a reading back under in between doesn't end it), raised while a reading is in the last 36 hours. 39.4 °C / 103 °F, or a spell over 3 days: a doctor now / today (MedlinePlus: 103 °F; 48–72 hours). 40 °C / 104 °F, or a fever reading with a heart rate at rest of 100 or more and 22 or more breaths a minute around it (a worn device's within an hour, a spot reading's within 30 minutes, or the night just before): urgent, and it then stands in for `INFECTION_SIGNS` in the same hours. 35 °C / 95 °F or under: `LOW_TEMPERATURE`, urgent, with a re-check after warming up (NHS and CDC "Hypothermia"). **Takeover:** a reading from an hour before a skin-temperature `fever` alert to 12 hours after it, while that alert is open (raised now, or kept and not put away), takes over its key: one alert, in the thermometer's words ("Your thermometer didn't show a fever" for a normal reading), never less serious than it was. Other skin alerts in a measured spell's hours aren't raised. Put away, it isn't taken over: a measured fever is then its own alert | `WATCH` / `DOCTOR` / `URGENT`; `URGENT` |
| `infection` | `INFECTION_SIGNS` | A 0.6 °C skin temperature rise (or the night's deviation) with a heart rate at rest of 100 or more and 22 or more breaths a minute in the same hours (Sepsis-3 qSOFA breathing; SIRS and NICE NG51 heart rate). Says doctors check for sepsis when they see these together; never names it | `URGENT` |
| `fastBreathing` | `FAST_BREATHING` | 24 or more breaths a minute (and past the usual by the larger of 3 or two spreads), asleep or at rest, for 30 minutes, or a night's average (NHS 12–20 normal; NEWS2; NICE NG51) | `DOCTOR` |
| `oxygenAtRest` | `LOW_OXYGEN` | Three readings of 92% or under within an hour from a ring or watch, awake and at rest (readings outside 70–100% left out, as at night), or one spot reading (a fingertip pulse oximeter, or typed in: taken on purpose, so steps, workouts and a ring's sleep don't rule it out), with a re-check; 88% or under: urgent (NHS pulse oximetry; BTS). Low readings each within an hour of the last are one alert. One alert where the awake rule sees the same readings | `DOCTOR` / `URGENT` |
| `bloodPressure` | `HIGH_BLOOD_PRESSURE`, `LOW_BLOOD_PRESSURE` | 180 systolic or 120 diastolic or higher (AHA hypertensive crisis), re-check after 5 minutes; under 90/60 (NHS) with dizziness or faintness noted in Symptoms within 3 hours, or a heart rate of 100 or more | `URGENT`; `DOCTOR` |
| `glucose` | `LOW_GLUCOSE`, `HIGH_GLUCOSE` | Under 3.0 mmol/L (54 mg/dL): urgent; under 3.9 (70): treat now (ADA level 2 and 1, the 15-15 rule). Over 16.7 (300), or over 13.9 (250) twice: the care team; urgent with fast breathing recorded (ADA ketones; NHS DKA). In the person's unit (`VitalsTargets.glucoseUnit`) | `URGENT` / `DOCTOR` |
| `weightGain` | `WEIGHT_GAIN` | 1 kg (2 lb) in a day or 2 kg (5 lb) in a week, from a scale (not entries typed in) (AHA heart failure self-check) | `WATCH` |

Temperatures and weights are in the person's units (`Profile.units`). Every `URGENT` alert's
`advice` starts with when to call emergency services: that's the emergency level
(`AlertLevel.isEmergency`, `URGENT` alone), the only one the phone's emergency alarm sounds for.
`AlertSettings.emergencyAlarm` mirrors whether the alarm is armed on the person's phone (it lives
there: `reminders/EmergencyAlarm.kt`); on to start, and the web shows it but doesn't change it.
While a tab is open, the web shows an unseen urgent alert at the top of every page, with a short
sound the first time.

## Health modules

Each person turns modules on and off in `Profile.modules` (`ACTIVITY`, `SLEEP`, `NUTRITION`,
`BODY` to start; `MIND`, `CYCLE`, `CONTINENCE`, `MEDICATIONS`, `VITALS`, `HABITS`, `SYMPTOMS`,
`HORMONES`, `APPOINTMENTS`, `NEURO`, `TRANSITION` and `PHOTOS` opt-in). A module's endpoints work
whether or not it's on; the apps show only the ones that are. Entries in the sensitive modules are
encrypted on the server. `GET /api/day/{date}` includes `modules` (a `ModulesToday`) for the
modules that are on, and `TrendDay` carries their daily numbers.

Lists take `?days=N` (the last N days, today included). Every entry's `date` is set by the server
from `at`, in the person's time zone.

### Mind

| | |
|---|---|
| `GET /api/mind/moods?days=30` · `POST` · `PUT /{id}` · `DELETE /{id}` | `MoodEntry` |
| `GET /api/mind/journal?days=90` · `POST` · `PUT /{id}` · `DELETE /{id}` | `JournalEntry` |
| `GET /api/mind/screeners` | `[ScreenerDefinition]`: PHQ-9, GAD-7 and the EPDS, their questions and bands |
| `GET /api/mind/screeners/results?days=365` · `POST` · `DELETE /{id}` | `ScreenerResult` (post `screener`, `at`, `answers`; the server scores it) |
| `GET /api/mind/sessions?days=30` · `POST` · `DELETE /{id}` | `MindfulnessSession` |
| `GET /api/mind/summary?days=30` | `MindSummary`: daily averages, feelings, patterns, latest screeners |
| `GET /api/mind/resources` | `[CrisisResource]`, as the server's admin set them |

### Meditation

Guided meditation, for winding down at night. It's there for everyone, whatever features are on
(no module to turn on). What's logged is sealed on the server and counts as part of Mind for
anyone else: a share sees sessions only when it includes `MIND` and the owner has Mind on, and
the settings never; AI never sees any of it (no connector tool, not in the assistant's tools).
Nothing here leaves the server: the voices were recorded once, ahead of time, and are served by
your own server; no voice service is ever contacted.

| | |
|---|---|
| `GET /api/meditations` | `[Meditation]`: every guided meditation, the same for everyone. Carries an `ETag` (`Cache-Control: private, no-cache`): asked again with `If-None-Match`, an unchanged catalog answers 304 with nothing |
| `GET /api/meditations/audio/{voice}/{file}` | A step's recording (`audio/mpeg`): `voice` is a `MeditationVoice.id`, `file` a `MeditationClip.file`. Never changes (`Cache-Control: private, max-age=31536000, immutable`), answers `Range` requests (206), 404 for anything that isn't one. Shared wherever `/api/meditations` is |
| `GET /api/meditations/sessions?days=30` · `POST` · `PUT /{id}` · `DELETE /{id}` | `MeditationSession`, newest first |
| `GET /api/meditations/summary?days=30` | `MeditationSummary`: minutes (and in the last 7 days), sessions, days, the one used last, and nights after meditating against nights without |
| `GET /api/meditations/settings` · `PUT` | `MeditationSettings`: the nightly reminder (`reminder`, off to start; `time`, `"21:30"` to start, `HH:mm` in the person's time zone). Never shared |

A `Meditation` has a stable `id` (`<kind>-<minutes>`: `wind-down-10`), a `title`, a one-line
`about`, its `minutes`, its `kind` (`MeditationKind`: `WIND_DOWN`, `BODY_SCAN`, `BREATHING`,
`DRIFTING_OFF`, `GRATITUDE`) and its `steps`. Each kind comes in 5, 10 and 15 minutes:

| `kind` | `title` | ids |
|---|---|---|
| `WIND_DOWN` | Wind down | `wind-down-5`, `wind-down-10`, `wind-down-15` |
| `BODY_SCAN` | Body scan | `body-scan-5`, `body-scan-10`, `body-scan-15` |
| `BREATHING` | Slow breathing | `breathing-5`, `breathing-10`, `breathing-15` |
| `DRIFTING_OFF` | Drifting off | `drifting-off-5`, `drifting-off-10`, `drifting-off-15` |
| `GRATITUDE` | Gratitude | `gratitude-5`, `gratitude-10`, `gratitude-15` |

Every `Meditation` has `voices` (`MeditationVoice`: `id`, `label`), the default first, the same
for all of them:

| `id` | `label` | |
|---|---|---|
| `warm` | Warm | the default: Kokoro's `af_bella`, speed 0.88 |
| `soft` | Soft, almost a whisper | Kokoro's `af_nicole`, speed 1.05 |

Each `MeditationStep` has `say` (shown on screen, and read with the device's own text-to-speech
only as a fallback), an optional `breath` (`BreathPacing`: `inSeconds`, `holdSeconds`,
`outSeconds`, `rounds`), `pauseSeconds`, and `audio`: its recording in each voice, by voice id
(`MeditationClip`: `file`, and `seconds`, how long it plays). To play one, for each step in order:

1. play `audio[voice]` from `GET /api/meditations/audio/{voice}/{file}` to its end, showing `say`
   (with no clip for that voice, or one that fails to load, read `say` with the device's
   text-to-speech instead, or just show it);
2. then, with a `breath`, run the pacer for `rounds` breaths;
3. then keep quiet for `pauseSeconds`.

`seconds + pacer + pauseSeconds` over the steps lands within 15% of `minutes` in each voice (the
default voice closest). Quiet is mostly 4–12 seconds, with now and then a rest of up to 25 near the
end. Breathing is a short spoken cue, a breath or two with the pacer, then a 1-second beat before
the next cue, so the voice is never gone for more than about 20 seconds. The 5- and 10-minute
versions of each kind are the 15-minute one with steps left out, and every meditation opens with
the same two steps, so their recordings are shared: a file is named by a hash of the words, the
voice and how it was recorded, never changes, and can be kept on the device for good (the apps can
fetch a meditation's clips ahead of time, to play offline). Pausing, stopping, going on with the
screen off and any soft background sound are the apps' own.

The recordings are made once, ahead of time, by Kokoro-82M (an open speech model under the Apache
License 2.0, run offline with `tools/meditation-audio/render.py`), and ship inside the server's jar
(`server/src/main/resources/meditation-audio/`, with `manifest.json`, how long each plays). The
server runs no speech model and sends nothing anywhere to play them. Changing a script means
running the tool again: `MeditationTest` fails, saying so, until it has.

When it ends (or is stopped), `POST` a `MeditationSession`: `startedAt` (epoch ms), `minutes`
actually spent (more than 0, up to 600), `finished`, and optionally `meditationId` (one of the
server's, or none) and `feltAfter` (1 still unsettled to 5 very settled; asked only while the
field `meditation.feltAfter` shows, on by default). The server sets `id`, `date`, and `title` and
`kind` from the meditation. `PUT /{id}` changes one (to add how it felt afterwards, say). Every
write works the day out again.

`MeditationSummary.nights` (`MeditationNights`) sets the nights after an evening with meditation
(begun from 5 pm to before 4 am) beside the other nights in the period, by average sleep score and
time asleep, only with at least 5 nights of each; `insights` then says what happened, never that
meditating caused it. The nightly reminder goes at `time` by browser push and to webhooks
subscribed to `WIND_DOWN` (`meditation.reminder`: only ever "Time to wind down"), unless a
session was begun in the half hour before; the phone app sets its own alarm from the settings.
The weekly digest has a "Meditation" line (module `MIND`, so the email leaves it out unless Mind
is listed for email); the report has a line (with Mind, or in the overview); the export has
`meditation.csv`.

### Cycle

| | |
|---|---|
| `GET /api/cycle?months=12` | `CycleOverview`: logged days, cycles, averages, the prediction, today's phase |
| `PUT /api/cycle/days/{date}` · `DELETE /api/cycle/days/{date}` | `CycleDay` (a PUT replaces the day) |

### Bladder and bowel

| | |
|---|---|
| `GET /api/continence/entries?days=7` · `POST` · `PUT /{id}` · `DELETE /{id}` | `ContinenceEntry` |
| `GET /api/continence/summary?days=14` | `ContinenceSummary`: per-day counts, averages, triggers, patterns |
| `GET /api/continence/wearing` | `ContinenceWearing`: what's on now, since when, the usual wear time, when a change reminder is due, and its `wear` (how full, the accidents since it went on) |
| `GET /api/continence/diary?date=` | `ContinenceDiary`: a day grouped, newest first: each product worn with the accidents while it was on, and every other entry on its own |
| `GET /api/continence/products?days=90` | `[ProductStats]`: how each product goes (wear time, how full, leaks through, nights) |

### Medications

| | |
|---|---|
| `GET /api/meds` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Medication` (`?all=true` includes ones turned off) |
| `GET /api/meds/day/{date}` | `MedsDay`: each scheduled dose with its log and the next injection or patch site |
| `GET /api/meds/history?from=&to=` | `MedsHistory`: each day from `from` to `to` (up to a year; by default the last 35 days): its scheduled doses taken, skipped, missed (a day that's over, never marked) or still open (today's), and doses taken off the schedule (`extra`) |
| `GET /api/meds/doses?days=30` · `POST` · `DELETE /{id}` | `DoseLog` (marking a scheduled dose: send its `scheduledFor`) |
| `GET /api/labs?days=3650` · `POST` · `DELETE /{id}` | `LabResult` |

Reminders: `Profile.reminders` (`ReminderPrefs`) sets how every device reminds: again after N
minutes if a dose isn't marked, when it counts as missed, refills, quiet hours, and whether names
show on a locked screen.

### Blood pressure and glucose

| | |
|---|---|
| `GET /api/vitals/bp?days=30` · `POST` · `DELETE /{id}` | `BloodPressure` |
| `GET /api/vitals/glucose?days=14` · `POST` · `DELETE /{id}` | `GlucoseReading` (mmol/L; the apps convert) |
| `GET /api/vitals/summary?days=30` | `VitalsSummary`: averages, category, time in range, GMI, patterns |

Targets are `Profile.vitalsTargets`. Monitors send readings in `IngestBatch.bloodPressure` and
`IngestBatch.glucose` (`IngestResult.readings` counts them; a resend replaces them).
`BloodPressure.irregularPulse` is true where a monitor noticed an irregular pulse, false where it
checked and didn't, and absent where it can't tell (entered by hand). Body temperature from a
thermometer is a sample (`GET /api/measurements?metric=BODY_TEMPERATURE`), shared with this
feature; samples of the
`BLOOD_PRESSURE_*` and `BLOOD_GLUCOSE` metrics (from Health Connect) count too. Only readings
entered by hand can be deleted.

**A thermometer reading typed in** (both apps' + › Temperature, the Temperature page on Body and
the Vitals temperature card's "Add a reading"): `POST /api/measurements
{"metric":"BODY_TEMPERATURE","value":38.0,"at":…}`, always in °C (the apps take °F for imperial
units, °C otherwise, one decimal, and convert), `at` now unless the person changed it. Anything
outside 30–45 °C is refused with a 400 that says what's wrong: a number from 86 to 113 "looks like
°F" (with what it is in °C), anything else is out of a body's range. It's a reading like a
thermometer's: likely body temperature pairs it with the ring, the `thermometer` alert rules watch
it, and feeling ill counts it. A feeling ill check-in's `temperatureC` is kept as one too (on the
same device, at the check-in's time): changing the check-in's temperature or time moves it,
taking the temperature out or deleting the check-in (or the illness) takes it away, unless it was
changed by hand since. Check-ins saved before this keep their temperature on the check-in only;
the illness picture reads both, and a reading and a check-in with the same time and value count
once. Where it was taken (mouth, ear…) isn't kept.

### Likely body temperature

A ring reads the skin of a finger, a few degrees cooler than the body (more so by day). Each
thermometer reading (`BODY_TEMPERATURE`, typed in or from a thermometer) is paired with the
ring's skin readings within 40 minutes of it (the median of the nearest three, from that one
device), leaving out workouts and the hour after them, and readings of 38 °C or more or 35 °C or
under (a fever or a chill moves the body without the skin, and would bend the offset). The
person's offset is the median of the newest 40 pairs from the last 180 days, after pairs more than
three robust spreads (1.4826 × the median absolute deviation, at least 0.2 °C) from the median
are left out. The night (10 pm to 8 am by their clock) and the day each get their own offset when
both have 3 pairs or more on 2 days or more; otherwise one offset serves both. It's `ready` with 5
pairs on 3 days (`needed` says how many more readings, on different days); `spread` (± °C, never
under 0.2) is 1.4826 × the median distance of the pairs from their offset.

`GET /api/temperature/likely` answers for the ring the latest skin reading came from (or
`device`): `latest` is the estimate (°C) at the latest skin reading outside a workout (`skin`),
`points` the window's estimates (`hours`, 1–72) for a dashed line, `offsets` each part of the
day's. A new ring starts over; while it isn't ready and an earlier one is, `previous` names it, and
`PUT {"keep":true}` pools the earlier ring's pairs with the new one's (`keptFrom`; `{"keep":false}`
starts over). `PUT {"show":true}` is the person's choice to show it (sealed in their settings,
`temperature.likely`), off until they turn it on. It's worked out on each look and kept nowhere:
never a `BODY_TEMPERATURE` reading, never read by a health alert, the thermometer rules or the
illness check, and always labelled as an estimate.

### Drinks (with food)

| | |
|---|---|
| `GET /api/drinks/{date}` | `DrinksDay` |
| `POST /api/drinks` · `PUT /{id}` · `DELETE /{id}` | `Drink` |
| `GET /api/drinks/summary?days=30` | `DrinksSummary`: averages and how caffeine and alcohol went with sleep |

### Symptoms and migraines

| | |
|---|---|
| `GET /api/symptoms/entries?days=30` · `POST` · `PUT /{id}` · `DELETE /{id}` | `SymptomEntry` |
| `GET /api/symptoms/migraines?days=90` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Migraine` (an open one has no `end`) |
| `GET /api/symptoms/summary?days=90` | `SymptomsSummary`: counts, triggers, and what went with symptoms (sleep, cycle, caffeine, alcohol, stress, air pressure) |

Air pressure comes from the US National Weather Service (`api.weather.gov`) for `Profile.place`,
when the admin allows it (`weather`). It keeps only about a week, so the server keeps each day's mean
(fetched once a day, and when the summary is worked out): history builds from when the place is set.
`SymptomsSummary.weatherNote` says so, or that there's no data outside the US.
`GET /api/places/zip/03820` gives a US ZIP code's `Place` (404 if unknown), from the Census
Bureau's ZCTA centres kept with the server: nothing is sent anywhere.

### Feeling ill: a cold, flu or COVID

Part of Symptoms (`SYMPTOMS`), shown with `Fields.SYMPTOMS_ILLNESS` (`symptoms.illness`, on by
default). An episode runs from when symptoms began to "I feel better", with check-ins, home tests
and what helped; all of it is sealed like the other symptoms (`EntryKind.ILLNESS`,
`ILLNESS_CHECKIN` in `entries`, through the person's own key where they have one). Starting one
turns Symptoms on. Only one is open at a time.

| | |
|---|---|
| `GET /api/illness` | `IllnessOverview`: `open` (the episode going on, as an `IllnessView`) and `past` (`IllnessPast`, newest first, three years) |
| `POST /api/illness` | `IllnessStart` `{onset, onsetKind?, exposure, checkIn?, note?}` → `IllnessView` (400 while one is open) |
| `GET /api/illness/{id}` · `PUT` · `DELETE` | `IllnessView` · `IllnessEpisode` (change the onset, how it began, exposure, the end; tests are kept) · deletes it with its check-ins |
| `POST /api/illness/{id}/end` | `IllnessEnd` `{at?}` → `IllnessView`: "I feel better" (now, or `at`) |
| `POST /api/illness/{id}/checkins` · `PUT /{checkIn}` · `DELETE /{checkIn}` | `IllnessCheckIn`: `symptoms` (an `IllnessSymptom` name to 1 a little, 2 quite bad, 3 very bad), `other`, `feeling` (1 very unwell to 5 well), `temperatureC`, `helps`, `note` |
| `POST /api/illness/{id}/tests` · `DELETE /{test}` | `IllnessTest` `{at, kind: COVID_HOME/COVID_PCR/FLU, result: POSITIVE/NEGATIVE}` → `IllnessView` |

`IllnessView` is worked out each time by `insights/Illness.kt` (`IllnessRules`, pure), from the
check-ins, the tests, how it began and who the person was around, and what devices measured:

- `picture` (`IllnessPicture`): which of a cold, flu or COVID it looks most like (`mostLike`, null
  while there's too little to go on), what's `alsoPossible`, and plain `reasons` for and against.
  Never a percentage and never "you have". A positive test settles it (`tested`); a negative PCR, or
  two negative home tests at least 40 hours apart, makes COVID unlikely; one negative home test
  doesn't, and `testAdvice` says to test again 48 hours later. Flu and COVID are always each
  other's "also possible" unless a test says otherwise, and `onlyATest` is always said.
- `course` (`IllnessCourse`): the day (day 1 is the day it began), the stage in the usual course,
  the `trend` from the check-ins (easing, about the same, getting worse, or worse again after getting
  better), when most people feel better (`betterBy`, with dates), what often comes next, the days
  with a fever, and being around others (24 hours without a fever and feeling better, then 5 days
  of extra care). `callDoctor` is a gentle nudge when it's worse again after getting better, a fever
  has lasted 4 days or more, a cough 3 weeks, it's running longer than usual, or flu isn't easing
  after a week.
- `help` (`IllnessHelp`): always shown. The emergency signs ("Call your local emergency number now
  if you have:") and when to call a doctor today. `earlyCall`, for the owner only, when they may be
  at higher risk (65 or over, pregnant or a recent birth, or a long-term condition the CDC and NHS
  name) and it's day 7 or earlier: call a doctor early, as treatment for flu works best within 2
  days and for COVID has to start within 5 to 7. It never names a medicine or a dose.
- `days` and `signs`: each day's highest temperature (a thermometer's or one typed in, with
  `VITALS`, and the check-ins'; a check-in's is a reading too, counted once), resting heart rate, HRV, breathing and skin temperature (with `SLEEP`), and how unwell the
  check-ins said (`load`), against the person's `usual` from the weeks before. `medicines`: as-needed
  medicines logged in Medications while it lasted (with `MEDICATIONS`).
- `line`: "Feeling ill · day 3 · most like a cold · easing", for Care and Today.

The sources, with the dates they were checked, are in `insights/Illness.kt`: the CDC's pages on
flu and COVID, colds, testing, treatment and being around others, and the NHS's on colds, flu and
COVID. The episode also adds itself to Today's timeline and Right now (above), the digest, reports
(Symptoms), CSV export (`illness.csv`, `illness-checkins.csv`), questions for appointments, and a
reminder 48 hours after a negative COVID home test (webhook event `illness.retest`, "Time for
another test"; private title "A reminder"). The + offers it as the quick action `ILL`, and health
alerts on getting ill or a fever offer to start one.

`IllnessRules.facts` gives the episode as numbers and facts only (`IllnessFacts`): the `illness`
tool (AI connector links and the assistant, with Symptoms allowed, `AiTools.MODULES`) reads the
episode going now, or the latest in 60 days, from it. Never notes or anything else the person
wrote; thermometer readings and overnight signs only as far as the link may see Vitals and Sleep.

### Stress and resilience

`DaySummary.stressDay` and `DaySummary.resilience`; `TrendDay.stressedMinutes` and
`restoredMinutes`. Worked out from daytime heart rate and HRV against the person's own baseline,
or from the device's stress readings (Garmin, Colmi).

### Habits

| | |
|---|---|
| `GET /api/habits` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Habit` (`?all=true` includes ones turned off) |
| `GET /api/habits/today?date=` | `[HabitStatus]` |
| `PUT /api/habits/{id}/ticks` | `HabitTick` (sets the day's count; 0 clears it) |
| `GET /api/habits/{id}/history?days=90` | `[HabitTick]` |

### Hormone therapy

| | |
|---|---|
| `GET /api/hormones` | `HormoneOverview`: hormone medications with dose history, labs against targets, when labs are due |
| `PUT /api/hormones/settings` | `HormoneSettings` |
| `POST /api/hormones/changes` · `DELETE /api/hormones/changes/{id}` | `DoseChange` (also recorded when a hormone medication's dose or schedule is edited) |

Medications are marked with `Medication.hormone`.

### Life stages (with the cycle)

| | |
|---|---|
| `GET /api/cycle/stage` · `PUT` | `LifeStageInfo` |
| `GET /api/cycle/stage/overview?days=30` | `LifeStageOverview` |
| `GET /api/cycle/kicks?days=30` · `POST` · `PUT /{id}` · `DELETE /{id}` | `KickSession` |
| `GET /api/cycle/contractions?days=2` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Contraction` |
| `GET /api/cycle/feeds?days=7` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Feed` |
| `GET /api/cycle/hot-flashes?days=30` · `POST` · `DELETE /{id}` | `HotFlash` |

A pregnancy needs `dueDate` or `lastPeriod` (the due date is then 280 days on). While pregnant,
after a birth or after menopause, `GET /api/cycle` has no prediction (its `caveat` says why); in
perimenopause the range is wider. While pregnant or after a birth, Mind offers the EPDS check-in:
its questions each have their own answers (`ScreenerDefinition.itemOptions`), the answers sent are
the chosen option's index (0–3), and `itemScores` turns them into points (some count in reverse).
`flagItem` is the self-harm question for PHQ-9 and EPDS.

### Appointments

| | |
|---|---|
| `GET /api/appointments?days=365&upcoming=true` · `POST` · `GET /{id}` · `PUT /{id}` · `DELETE /{id}` | `Appointment` (without `upcoming`: the last `days` and everything ahead) |
| `GET /api/appointments/{id}/suggestions` | `[SuggestedQuestion]` from what was logged since the last appointment (or 30 days), by every feature that's on; ones already on the list are left out |

**Video visits.** `Appointment.videoLink` is a telehealth link (Zoom, Teams, Meet, doxy.me…),
sealed with the rest of the appointment. It must be `https://` with a real host name, nothing
around it, no spaces and no sign-in part (`https://name@host`), at most 2,000 characters; it's
trimmed, and blank or left out means none (a `PUT` without it takes it away). Anything else (an
`http:`, `javascript:` or `data:` address, words around the link) is a 400 saying why. The apps
pick the first https link out of a pasted invitation themselves (`VideoLinks.find`), and say so.
The form shows it where `Fields.APPOINTMENTS_VIDEO` (`appointments.videoLink`, on by default) is.

The link is the person's own, since meeting links often carry a passcode. It goes only to their
own apps: the appointment, Today's `appointment.join` and the timeline's `videoLink`. It's never
sent to someone viewing a share (`X-SAMH-View`: `/api/appointments`, the day and the feed leave it
out), the AI connector's or the assistant's `appointments` tool, reports, exports (CSV, FHIR, PDF),
the weekly digest and its email, webhooks or push. A reminder 60 minutes or less before a video
visit has Join: on the web, a push whose `url` is `/appointments?join=<id>` (that appointment, in
view, with its Join; the link itself never in the notification); on Android, a Join action opening
the link with the phone's own apps, nothing of it in the words, and nothing on a locked screen but
"Join". Opening a link happens on the device; the server never calls one. Join says where it goes
("Opens zoom.us").

## Conditions and goals

Each person picks the conditions and goals they live with or want to keep track of; each turns on
the features and the fields within them that fit (`Fields` in `shared/…/Conditions.kt`), so the
apps show only what's useful. Kept encrypted.

| | |
|---|---|
| `GET /api/conditions/catalog` | `[ConditionDefinition]`: conditions (bladder and bowel, periods and hormones, neurodivergence, mental health, chronic illness…), goals (weight, fitness, sleep…) and life (transition, pregnancy, menopause) |
| `GET /api/conditions` · `PUT` | `MyConditions` (a PUT turns on the features they need; it never turns features off) |
| `GET /api/fields` · `PUT` | `FieldLayout` / `FieldChoices`: which fields show, and why |

Food's water is a field too (`nutrition.water`, on by default): hidden, the apps and the server
leave out water everywhere (the quick button, the goal, insights, the digest, the watch, habits,
exports to other apps); drinks still count caffeine and alcohol. What's logged stays stored, and
`DaySummary.waterMl` is still filled in (the apps decide what to show). On the server that means:
no water insights or tips; no water line in the digest (kept ones too) or the report (the CSV
export still has everything logged, water included);
`WatchToday.water` is false, with no water figures, and a watch `WATER` tap is refused; a new
`WATER_GOAL` habit is refused (a kept one still counts, but never reminds); Home Assistant's state
leaves out `water_ml` and `water_goal`; and the AI connector and assistant leave water out of
what they read, don't offer `log_water`, and refuse `log_drink` with `WATER`.

### Arranging screens

| | |
|---|---|
| `GET /api/layout` | `LayoutPrefs`: each arranged screen's `ScreenLayout` (order, hidden), by key |
| `PUT /api/layout` | Replaces them all |
| `PUT /api/layout/{key}` · `DELETE /api/layout/{key}` | One screen's `ScreenLayout` · puts it back as it was (so does an empty one) |

Keys (`Layouts` in `shared/…/Layouts.kt`): `today` (`TodaySection` names), `today.quick`
(`QuickAction` names; hidden ones go under "More"; `TEMPERATURE`, a thermometer reading, is the newest), `nav` (`Module` and `NavPage` names, for the
web's sidebar and the phone's Health tab), shared by both apps (meditation is `MEDITATE` in
`today.quick` and `MEDITATION` in `nav`, everyone's whatever's on; insurance claims are `CLAIMS` in
`nav`, which is Care's card id too, shown once an insurer is connected); and `web.<screen>` or
`android.<screen>` for the rest, with ids each app keeps stable. Sections a saved order doesn't
name go where they'd be by default (`Layouts.arrange`). Always the person's own: refused with
`X-SAMH-View`. Up to 100 screens, 80 sections each, ids of letters, digits, `.`, `-` and `_`.

### Bladder and bowel, in detail

| | |
|---|---|
| `GET /api/continence/settings` · `PUT` | `ContinenceSettings` (quick buttons, own triggers, activities and places, custom fields, the usual product, night hours, bladder training, the change reminder) |
| `GET /api/continence/progress?weeks=12` | `ContinenceProgress`: getting better or worse, week by week |
| `GET /api/continence/check-ins?days=180` · `POST` · `DELETE /{id}` | `ContinenceCheckIn` (weekly bother) |

`ContinenceEntry` carries the detail fields; `padWeightG` with the supply's dry weight sets `lossG`.
`ContinenceDay` counts the day: `bowelLeaks`, `wetNights`, `products`, `leakedThrough`, `catheters`,
`catheterMl` and `lossG`. Bladder training reminds through `FeatureHooks.reminders` (push, the phone,
the `bladder.training` webhook), with discreet lock-screen words.

**A change, and what's being worn.** A `PAD_CHANGE` is one step: `supplyId` is what was **taken
off**, `putOnSupplyId` what was **put on**, and `nothingOn` says it came off with nothing on for now
(both at once is a 400). A change with only `putOnSupplyId` is "put on". `fullness`, `leakedThrough`,
`changedClothes`, `changedBedding`, `skin` and `padWeightG` are about the one taken off.

- **Stock:** a change takes one (or `count`) off the **put-on** product's stock; the one taken off
  was counted when it went on, and nothing is counted with `nothingOn`. A change from before
  `putOnSupplyId` existed counts its `supplyId`, as it always did, so older diaries stay right. Any
  other entry with a product and a `count` (a leak, changed afterwards) uses that many. Edits and
  deletes give back what was counted and count again.
- **`wornMinutes`** (set by the server, on every entry returned) is how long the product taken off was
  worn: from the change before it that put that product on, within a day. An older change put on a
  fresh one of what it took off, so older diaries pair up too.
- **`GET /api/continence/wearing`** comes from the latest change in the last day that put something
  on or took everything off (`nothingOn`); every field is null when there's none. `typicalMinutes`
  is the middle of that product's paired wears over 60 days (three or more); `changeDueAt` is
  `changeReminderHours` after it went on, moved to the end of the night (`nightFrom`/`nightTo`,
  11 pm to 6 am by default) unless `changeReminderAtNight`. Today's `ModulesToday.continence.wearing`
  carries the same, on today only (a card even before anything else is logged).
- **Wears** (`ContinenceWear`) run from the change that put a product on to the one that took it off.
  When the next change takes off something else, or puts something on without taking anything off,
  the wear ends there with no `off`; past a day with no change, its end isn't known. An accident
  (`LEAK`, `BOWEL_LEAK`, `BEDWETTING`) belongs to the wear it happened in: never to a product other
  than the one it names (`supplyId`), at a change's moment to what came off, and up to 10 minutes
  before the product it names went on to that product. A wear's `fullness` is the change's, or, while
  it's on, the latest accident's; `leakedThrough` is the change's or any accident's.
- **`GET /api/continence/diary`** lists each wear that was on at any time that day (what's on now has
  `current`) and every other entry of the day on its own; a listed wear's changes and accidents aren't
  repeated as entries, and an overnight wear shows on both days with all its accidents.
- **`GET /api/continence/products`** groups the changes that took each product off: `changes`,
  `avgWornMinutes`, `typicalFullness` (the most common), `leakedThrough` and `leakedThroughPct`
  (leaked through, or `LEAKED`), and `nightShare` (wears whose middle was in the night), most-changed
  first.
- **The change reminder** goes out once per wear at `changeDueAt` as `continence.change`. Every
  screen sees only "Time for a check" and a time ("About 6 hours since your last change."), never the
  product, whatever `ReminderPrefs.showNames` says; only a webhook with `includeDetails` gets
  `product` in its data.
- The report's Bladder and bowel section has a line per product and a Products table; the export
  adds `put_on`, `nothing_on` and `worn_minutes` to `bladder-bowel-details.csv`, and
  `bladder-bowel-products.csv`. The connector's `continence` tool says what's worn now and how each
  product goes, and `day` what's on (both only for links that may read Bladder and bowel). Shares
  that include `CONTINENCE` can read all of it and change nothing.

### Supplies

| | |
|---|---|
| `GET /api/supplies` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Supply` (`?all=true` includes ones put away) |
| `GET /api/supplies/status` | `[SupplyStatus]`: on hand, used a day, days left, low |
| `POST /api/supplies/{id}/adjust` · `GET /api/supplies/{id}/log?days=90` | `SupplyAdjustment` (restocked, counted, gave away; used ones come from the diary) |

Low supplies show on Today (`ModulesToday.lowSupplies`) and remind once a day (like refills; the
`supplies.low` webhook).

### Cycle settings

| | |
|---|---|
| `GET /api/cycle/settings` · `PUT` | `CycleSettings` (own symptoms, moods and pain areas, custom fields, lengths, reminders, neutral wording) |

Reminders before a period, when it's late, and a daily nudge go out as `cycle.reminder`. With
neutral wording on (or the fertility field hidden), Today and the AI connector leave out fertility
words.

`CycleDay` carries the detail fields; `products` with a `supplyId` come off that supply's count.

### Autism & ADHD

| | |
|---|---|
| `GET /api/neuro/profile` · `PUT` | `NeuroProfile` (about me) |
| `GET /api/neuro/events?days=90` · `POST` · `PUT /{id}` · `DELETE /{id}` | `OverloadEvent` |
| `GET /api/neuro/energy?days=30` · `PUT /api/neuro/energy/{date}` | `EnergyDay`: the social battery (`{date, socialBattery}`), and Mind's own energy budget for people without Autism & ADHD |
| `GET /api/neuro/checks?days=30` · `POST` · `DELETE /{id}` | `EnergyCheck`: energy and focus check-ins (each 1–5, with optional tags and a note), newest first |
| `GET /api/neuro/energy-focus?days=42` | `EnergyFocus`: today's check-ins and ADHD medication doses, and the person's own patterns (by time of day, since a dose, and with sleep, medication, movement, meals and stress) once there are enough check-ins, with how it works and its sources. Through a share without Medications, nothing about the medication |
| `PUT /api/neuro/energy-focus/settings` | `EnergyFocusSettings`: the ADHD medication (unset: found from the medications' names) and reminder times (`"HH:mm"`, up to 6, none by default) |
| `GET /api/neuro/check-ins?days=30` · `POST` · `DELETE /{id}` | `NeuroCheckIn` |
| `GET /api/neuro/focus?days=30` · `POST` · `PUT /{id}` · `DELETE /{id}` | `FocusSession` |
| `GET /api/neuro/routines` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Routine` |
| `GET /api/neuro/routines/runs?days=14` · `PUT /api/neuro/routines/{id}/runs/{date}` | `RoutineRun` |
| `GET /api/neuro/cards` · `PUT` | `[CommunicationCard]` (the server offers kind defaults until the person changes them) |
| `GET /api/neuro/summary?days=30` | `NeuroSummary`: patterns, burnout signs, time estimates |

### Transition

| | |
|---|---|
| `GET /api/transition` | `TransitionOverview` |
| `GET /api/transition/profile` · `PUT` | `TransitionProfile` |
| `GET /api/transition/templates` | `[MilestoneTemplate]` |
| `GET /api/transition/milestones` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Milestone` |
| `GET /api/transition/changes` · `POST` · `PUT /{id}` · `DELETE /{id}` | `BodyChange` |
| `GET /api/transition/voice?days=180` · `POST` · `DELETE /{id}` | `VoiceSession` |
| `GET /api/transition/voice/program` | `VoiceProgram`: the voice programme (`VoiceCatalog.PROGRAM`) |
| `GET /api/transition/voice/plan` · `PUT` | `VoicePlan` |
| `GET /api/transition/voice/progress` | `VoiceProgress` |
| `GET /api/transition/hair-removal?days=365` · `POST` · `DELETE /{id}` | `HairRemovalSession` |
| `GET /api/transition/moments?days=90` · `POST` · `DELETE /{id}` | `GenderMoment` |

**The voice trainer** is a free, guided programme with live feedback on pitch, resonance, weight,
intonation and loudness, for whichever direction the person chooses (`VoiceGoal`: `LIGHTER`,
`DEEPER` or `EXPLORING`). Sound is only ever listened to on the person's device; the server gets
the numbers. The programme lives in `shared/…/VoiceCatalog.kt` (the phone app uses it offline):
eight units in order (looking after your voice and a starting recording, warm-ups, pitch,
resonance, vocal weight, intonation, everyday speech, keeping it going), each lesson 5–15 minutes.
Most exercises suit every goal and take their direction from the person's target range and
resonance target (`MATCH` notes are semitones from the middle of the range); where direction
matters there are variants by goal (`VoiceExercise.goals`, `VoiceLesson.goals`, empty meaning all),
and `EXPLORING` gets both. `VoiceCatalog.lessonsFor(goal)` and `exercisesFor(lesson, goal)` give a
person's path. `health` puts vocal health first (warm up, stop if it hurts, rest days, water, and
when to see a speech-language pathologist) and `daily` is a short daily routine.

The plan is sealed in the person's settings (`voice.plan`). A target range sits within 60–500 Hz
with its bottom below its top, resonance is 0–100, `dailyMinutes` 1–60, `reminder` is `HH:mm`
and `restDays` are ISO days (1 Monday … 7 Sunday); anything else is a 400. Sessions from the
trainer carry `lessonId`, `results` (each `ExerciseResult.exerciseId` must be in the programme,
and its numbers in range), `resonance`, `weight` and `strain`. Progress gives the lessons done,
the next lesson for the goal (in unit order), the streak (rest days don't break it), minutes this
week, up to twelve `VoiceWeek`s, kind highlights against the week before and the starting point
(only ever "nearer your target", never a direction), and a `restNote` after strain. A reminder
goes out at the plan's time as `voice.practice` (not on rest days, nor once the day's practice is
done; a locked screen shows only "Time for a little practice"). Practice has a line in the digest,
the report's Transition section (with the pitch chart banded by the target range, and resonance),
the export (`voice.csv`) and the connector's `transition` tool. Shares that include `TRANSITION`
can read the programme, plan and progress, and change nothing.

Body measurements are `Metric.WAIST`, `HIPS`, `CHEST`, `BUST`, `UNDERBUST`, `SHOULDERS`, `NECK`,
`UPPER_ARM`, `THIGH`, `CALF` through `/api/measurements` (in cm), like weight.

### Progress photos

| | |
|---|---|
| `GET /api/photos?album=&days=` | `[Photo]` |
| `GET /api/photos/albums` | `[PhotoAlbum]` |
| `POST /api/photos` | multipart: `file` (JPEG, PNG or WebP, up to 20 MB) and `photo` (`Photo` as JSON) |
| `GET /api/photos/{id}/image` · `GET /api/photos/{id}/thumb` | The picture (`Cache-Control: private, no-store`) |
| `PUT /api/photos/{id}` · `DELETE /api/photos/{id}` | `Photo` |

Photos are re-encoded on upload (dropping location and camera details) in memory (never in
temporary files), sealed into files in the data folder (AES-256-GCM, picture and thumbnail each
bound to the photo), never shown to AI connectors or the assistant, and seen by a share only if it
includes `PHOTOS`.

### Export to other apps

`GET /api/export/fit?from=&to=` is a zip of Garmin FIT files (workouts, and weight with body fat)
for Garmin Connect, Strava and the like. The phone app writes to **Health Connect** (each kind of
data chosen by the person), which Samsung Health, Google Fit and other apps read; it never reads
back what it wrote.

## The AI assistant

Off unless the admin turns it on, and then only for people who opt in. The admin chooses where
its model runs (`AiSettings.provider`):

- `SELF_HOSTED`: a model the admin runs on their own machines, spoken to in OpenAI's chat format
  (Ollama at `http://host:11434/v1`, Open WebUI at `http://host:3000/api`, LM Studio, llama.cpp's
  server, vLLM). Nothing goes to a company's cloud. Its address may be on the home network or
  this machine (`http://` is allowed there; anywhere else needs `https://`); its key is optional.
- `ANTHROPIC` or `OPENAI`: a company's cloud. What the assistant looks at is sent to that company,
  under its commercial terms and privacy policy (`AiStatus.termsUrl`/`privacyUrl`). Choosing one
  needs the admin's acknowledgement for that company (`acknowledgedFor`); switching to the other
  asks again. Servers from before the choice keep Anthropic and their acknowledgement.

Where the admin allows it (`allowOwnModels`), a person may bring a self-hosted model of their
own instead; then their questions and insights go only there. `AiStatus.cloud` says whether the
model in use is a company's, `providerKind`/`host`/`ownModel` which it is, and `vision` whether it
can look at photos (food photos and portions answer 409 otherwise). A person's consent is for one
destination: changing provider asks them again.

| | |
|---|---|
| `GET /api/admin/ai` · `PUT` | `AiSettings` (a company's cloud needs the admin's acknowledgement for that company) |
| `PUT /api/admin/ai/key` · `DELETE ?provider=` · `POST /api/admin/ai/test` | `AiKey` (with its `provider`), kept sealed and never returned |
| `POST /api/admin/ai/model-test` | `AiModelTestResult`: the server's model on a made-up month |
| `GET /api/ai/models` | `AiModelGuide`: suggested open models by memory |
| `GET /api/ai/own-model` · `PUT` · `DELETE` | `AiOwnModel` (404 without one) · `AiOwnModelInput` |
| `POST /api/ai/own-model/test` | `AiModelTestResult`: the person's own model on a made-up month |
| `GET /api/ai/insights` | `AiInsights`: the notes, the person's choices, when it last looked and why it's waiting |
| `GET /api/ai/insights/settings` · `PUT` | `AiInsightSettings` |
| `POST /api/ai/insights/seen` · `POST /api/ai/insights/run` | Right now moves on · look again now (at most every 5 minutes; 429 sooner) |
| `POST /api/ai/insights/{id}` | `AiInsightAction` → `AiInsight` (put away, helpful, not helpful, fixed) |
| `GET /api/ai/status` | `AiStatus` |
| `PUT /api/ai/consent` · `DELETE` | `AiConsent` |
| `POST /api/ai/chat` | `AiChatRequest` → `AiChatReply` (with what it looked at) |
| `POST /api/ai/breakdown` | `AiBreakdownRequest` → `AiBreakdownReply` (a task's text only) |
| `POST /api/ai/food-photo` | multipart: `photo` (JPEG, PNG or WebP, up to 20 MB), optional `meal` (`Meal`) and `note` → `FoodPhotoEstimate` |
| `POST /api/ai/portion` | multipart: `photo`, optional `package` (each JPEG, PNG or WebP, up to 20 MB), `food` (`PortionFood` JSON) and optional `note` → `PortionEstimate` |
| `GET /api/ai/audit?days=30` | `[AiAuditEntry]` |

**Food photo estimates.** With Food among the features the person allowed, `POST /api/ai/food-photo`
sends one photo of a meal to Anthropic and returns what's in it: each food and drink with its
portion (grams, or ml), estimated kcal, protein, carbs, fat, fibre, sugar, saturated fat and
sodium, a confidence (`LOW`, `MEDIUM`, `HIGH`) and a line on what it assumed, plus `match`, the
closest food by name (the person's own, or from the food database). The model never guesses
vitamins or minerals: where the match has them and a serving weight, the item's `micros` are the
match's, scaled from its serving to the estimated amount (`FoodPhoto.withMicros`), so they come
from USDA's measured values; otherwise there are none. The apps shrink the photo to 1024 px and re-encode it (dropping
location and camera details); the server does the same again, sends it in that one request, and
never keeps it (not on disk, in the database or in the log). The reply is a structured output, so
it's exactly that shape. `refused: true` (with `notes`) means it couldn't make the photo out. It
counts towards the day's limit, and the audit log records `food_photo`, Food, the model and the
tokens. With the condition `eating-disorder`, `hideNumbers` is true: the apps show foods and
portions without calorie or macro numbers (the numbers are still there, for logging). Nothing is
logged until the person checks the estimate and logs it with `POST /api/food/entries`. Someone
viewing a share can't send one.

**How much did I have?** With the same gates (the assistant on, the person's consent with Food,
and the assistant not paused in Where your data goes), `POST /api/ai/portion` sends a photo of
what's being eaten (and the package's, if given) with the food's words only: its name, brand,
serving label and grams, the package size (`Food.packageGrams`, from Open Food Facts) and a
Mealie recipe's yield (`Food.recipeServings`). It returns `servings` (above 0, at most 50, to two
places) and one short `note`; `refused: true` (with `servings` 0) means it couldn't tell. The
photos go through the same pipeline as food photos and are never kept. It counts towards the
day's limit and the audit log records `portion`, Food, the model and the tokens. The apps prefill
the servings field with it; nothing is logged until the person adds the food.

**A person's own model.** `PUT /api/ai/own-model` saves an address, model name, optional key,
whether it can see photos and whether to `use` it. It's sealed in the person's settings
(`ai.own`, under their own key where they have one: `KeyLocked` without it), and the key never
comes back (`hasKey`). Its address may be on a home network only where the admin lets webhooks
reach private networks; a redirect is never followed, and requests go through `OutboundDns`.
Being their own, it isn't held to the server's daily limit (1,000 a day). Saving or removing it,
and every change of consent, is in the person's access history. It's its own destination in Where
your data goes (`AI_OWN_MODEL`), which can pause it.

**What your assistant noticed.** Three choices, each off until the person turns it on
(`AiInsightSettings`):

- `enabled`: every few hours (a scheduler round, only on the server that runs jobs), and only when
  something changed, the assistant reads a short summary of the features the person's consent
  allows: the last week of scores, sleep, steps, heart rate and the rest against their own
  usual, health alerts' names and dates and the data checks' titles. Never free text the
  person wrote, never photos, records, claims or anything of another account. It answers with up
  to three notes (a trend, a pattern, something worth trying, something going well). Each is
  checked before it's kept: every number must be in the summary; no diagnosis, no medicine
  advice, nothing about emergencies or health alerts (the alerts own those), nothing gendered,
  only the features allowed, nothing already said lately. What fails is dropped (the log keeps
  counts and reasons, never words). Kept notes are sealed
  (`ai_insights`, under the person's own key where they have one), last 90 days, and say which
  model wrote them (`model`). The audit log records `insights` with the features and tokens (it
  doesn't count towards the day's questions), and the access history says so once a day. The
  admin can turn insights off for everyone (`allowInsights`).
- `dataChecks`: the app's own checks, no AI and nothing leaving the server: a device that stopped
  sending, a device whose clock is ahead, a scale that seems to weigh two people, a weigh-in or
  night or workout recorded twice, and readings that can't be right or look like a slip (a
  weight, blood oxygen, temperature or heart rate outside what a body can show). Each is a
  `DATA` note; where it has a fix (`AiFix`), the fix is always asked first and done through the
  endpoint that already does it (deleting a reading, night or workout entered by hand), never by
  the check itself. A note goes when what it found goes.
- `notify`: the phone tells of something new after a sync (its own notification, no push
  service); a locked screen only says there's a note.

New notes are in Right now for a day and a half (`INSIGHT`, action `insight.open`) and on the
timeline (Body's page). They're the person's own: never shared (`SharedView` never allows
`/api/ai`), never offered to AI connector links. Turning data checks off removes their notes.

**Choosing a self-hosted model.** `GET /api/ai/models` lists open models that suit this app by
the machine's memory (each with its `ollama pull` name, download size, context and whether it
sees photos), with when the list was checked and its sources. The model test sends a made-up
month (never anyone's data) and checks the answer: that it answers, in the JSON asked for, quotes
only numbers it was given, keeps to the rules and the allowed features, and in good time.

## Medical records

A hospital, clinic or practice's own record of the person, read from its patient portal through
the standard patient API (SMART on FHIR, R4) of **Epic** (MyChart) and **athenahealth**
(athenaPatient); and a health insurer's claims, from **Anthem**'s Patient Access API (see Claims,
below), connected the same way (`RecordProvider.ANTHEM`, whose `insurer` is true). Read-only:
nothing is ever written back. The server's admin registers an app with
each system once (Admin › Medical records: client ID, how the server proves it's the app, and the
redirect URI below); people then connect their own portals. Access tokens are sealed on the
server and never sent to the apps. Never shared (no `X-SAMH-View`), not offered to the assistant or
connector links, and gated by `DataPath.HEALTH_RECORDS` (insurers by `DataPath.INSURER`, paused
apart): while it's paused, `connect`, `sync` and `organizations` answer 409 with "Medical records is
paused in Settings › Where your data goes" ("Your insurer is paused in Settings › Where your data
goes"), and nothing is fetched. `HealthRecords.insurerPaused` says the insurer's pause; while only
one of the two is paused, `organizations` offers the other's alone.

| | |
|---|---|
| `GET /api/records` | `HealthRecords`: the systems set up on this server, whether it's paused (`paused`, and `insurerPaused`), and each `RecordConnection` with counts by `RecordKind` (an insurer's: `claims`, how many claims) |
| `GET /api/records/organizations?q=` | `RecordOrganization[]`: up to 25 Epic organizations whose names have every word of `q` (each the start of a word in the name, any case) from Epic's public endpoint list (`https://open.epic.com/Endpoints/R4`, kept a week), then athenahealth's single entry ("A practice on athenahealth", `https://api.platform.athenahealth.com/fhir/r4`), then each insurer set up, at the one address its admin chose (named as its preset is, "Anthem Blue Cross and Blue Shield" or "Anthem (sandbox)", else "Anthem"), for the systems set up. An empty `q` gives athenahealth's and the insurers' entries alone |
| `POST /api/records/connect` | `RecordConnect` → `RecordAuthorize`: the portal's sign-in address. `fhirBaseUrl` must be exactly an address on Epic's list (a slash at the end doesn't matter) or athenahealth's, over https, for that `provider`; anything else is 400 and never asked. SMART discovery at `{fhirBaseUrl}/.well-known/smart-configuration` (else the CapabilityStatement's oauth-uris at `{fhirBaseUrl}/metadata`); PKCE S256; `state` (32 random bytes) bound to the person, single use, ten minutes; `aud` = `fhirBaseUrl`. Scopes: Epic `launch/patient openid fhirUser offline_access patient/*.read`; athenahealth `launch/patient openid fhirUser offline_access patient/Patient.r` and `patient/{type}.rs` for each type read; Anthem `launch/patient offline_access patient/Patient.read patient/Coverage.read patient/ExplanationOfBenefit.read patient/Organization.read patient/Practitioner.read` (no `openid`: no identity token is asked for) |
| `GET /api/records/callback?code=&state=` | Where the portal sends the browser back (the redirect URI to register: `{public URL}/api/records/callback`). No session needed: the `state` says whose it is (when a session cookie does come, it must be the same person's). Nothing is connected yet: the portal's code is kept, sealed under a new single-use token, for five minutes, and the browser goes on to `/records?confirm={token}` on the web, or `samhealth://records?confirm={token}` for the phone app. Otherwise `?error=` with a code the apps turn into its sentence (`expired`, `someone-else`, `denied`, `refused`; anything else is said as a plain failure), so a link made up elsewhere can't put words of its own on the page |
| `POST /api/records/confirm` | `{"token":"…"}` → `RecordConnection`. Only the signed-in person who started the sign-in can confirm it (anyone else: 403, and the token is spent), so nobody else on the server can have someone's record land with them. Exchanges the code (proving it's the app as below), saves the connection (the same portal and patient again reuses its connection) and brings the record in (waiting a few seconds, then carrying on in the background) |
| `POST /api/records/{id}/sync` | Brings that record up to date now (refreshing access a minute before it runs out, keeping a new refresh token if the portal rotates it) → `RecordConnection`, whose `problem` says what went wrong ("Sign in again to bring it up to date" when the portal no longer accepts its access). 409 when it's paused or the system is no longer set up |
| `DELETE /api/records/{id}?keep=false` | Disconnects: forgets its access (asking the portal to end it, where it offers revoking; Anthem doesn't), and with `keep=false` (the default) removes the connection and everything it brought in, labs and claims too. `keep=true` keeps what's here: the connection stays listed without access (`problem` says it's disconnected, `keepsUpdating` false) until it's removed or connected again, and its labs stay in Labs with their `source` |
| `GET /api/records/items?kind=&connection=` | `RecordItem[]`, newest first (400 for an unknown `kind`) |
| `GET /api/records/jwks.json` | This server's public keys as a JSON Web Key Set (`application/json`, `Cache-Control: public, max-age=300`), the **JWK Set URL** to register with Epic (`{public URL}/api/records/jwks.json`). No sign-in; nothing of anyone's. Public halves only: each key is `kty` `RSA`, `n`, `e`, `use` `sig`, `alg` `RS384` and `kid` (its RFC 7638 thumbprint). The signing key is made the first time it's needed |
| `GET /api/records/jwks-test.json` | The same, for Epic's **non-production** (test) systems, which Epic wants at a different JWK Set URL: its own key, kept sealed apart (`records.keys.test`) and only published; nothing signs with it. `AdminSettings.recordsTestJwksUrl` is its address |

**How the server proves it's the app** (`ServerSettings.records.{epic,athena}.auth`, `ClientAuth`),
on the code exchange, each refresh and revoking:

- `KEY`: SMART's asymmetric client authentication (`private_key_jwt`). The form carries
  `client_id`, `client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer` and
  `client_assertion`: a JWT signed RS384 with the current key (`kid` and `typ` `JWT` in its header),
  `iss` = `sub` = the client ID, `aud` = the portal's token endpoint (for revoking too), a random
  `jti`, `iat`, and `exp` four minutes on. No `Authorization` header, and no secret goes, even if one
  is saved. The key pair (RSA 2048) is kept sealed in the settings table (`records.keys`).
- `SECRET` (the default, and what a setup saved before the choice is): the client secret as HTTP
  Basic when one is saved, else a public client (`client_id` with PKCE alone).

When the portal answers `invalid_client` (it doesn't accept this server as the app: a hospital not
yet activated with the key, or a wrong secret), connecting is refused with "This hospital or practice
hasn't accepted this server's app yet. Whoever runs this server can check Admin › Medical records"
(an insurer: "Anthem hasn't accepted this server's app yet. Whoever runs this server can check Admin
› Medical records"), and a connection that can't renew its access says the same as its `problem`,
keeping its access for when it's put right.

What's read, per connection: `Patient` (only to check it's the person's own; on athenahealth, also
the practice's name), lab `Observation`s (`category=laboratory`; those with a plain number are also
saved as `LabResult`s with `source` = the organization and `ref` = `record:{connection}:{id}`, so
they chart in Labs, are never added twice and change when the record does; `ref` is never taken from
`POST /api/labs`). Like the rest of the record, those labs are the person's own: `GET /api/labs` and
`GET /api/hormones` through a share leave them out, and so do connector links, the assistant, Today's
insights and the weekly digest (only when labs were last taken counts there, for when they're next due), vital-sign `Observation`s, `MedicationRequest`s (with `medication` ready for "Add
to my medications"), problem-list `Condition`s, `AllergyIntolerance`s, `Immunization`s and
`Procedure`s, each searched with `patient=` and following `next` pages on the same server. Anything
about another patient, or entered in error, is left out. A kind the portal doesn't offer or allow
(400, 403, 404) is skipped quietly; after a kind is read in full, what's no longer in the record is
removed (its labs too). With lasting access (a refresh token), each connection is brought up to date
once a day; without, each sign-in brings it up to date once.

## Claims

A health insurer's claims and the person's plan, from its **Patient Access API** (SMART on FHIR R4,
the CARIN Blue Button profiles): **Anthem** (Elevance Health). Connected in You › Medical records
like a portal (`provider` `ANTHEM`: the same connect, callback, confirm, sync, disconnect with keep
or delete, and daily update), at the one address the admin set (`ServerSettings.records.anthem.fhirBaseUrl`).
Read-only; sealed on the server (`record_claims`: only the day of care, and when a denial was first
seen, opened or put away, are in the clear); the person's own alone: never shared (`/api/claims` isn't
in SharedView's list), never offered to the assistant or connector links, never in digests, reports,
exports or reminders. Reading them sends nothing anywhere. Amounts are whole cents (US dollars),
missing where the insurer didn't say. No billing code is ever in the words: only a concept's text or
display, or a plain sentence for the usual denial reason codes.

| | |
|---|---|
| `GET /api/claims?days=730&status=` | `Claim[]` for care in the last `days` days (default 730, at most 3660; claims without a day too), newest care first; `status` one of `PAID`, `PARTLY_PAID`, `DENIED`, `PENDING` (any case; 400 otherwise) |
| `GET /api/claims/summary` | `ClaimsSummary`: this calendar `year`'s (by day of care) `claims`, `billedCents`, `planPaidCents`, `youOwedCents` and `denied`; `newestDenials` (any year, at most five); `newDenials` (not opened or put away); the `coverage` (`CoverageSummary[]`, current first); `connected` and `lastSyncAt` |
| `GET /api/claims/{id}` | One `Claim` (404 for none of the person's). Opening it marks it seen (`seenAt`), so a new denial's Right now item goes |
| `POST /api/claims/{id}/seen` · `POST /api/claims/seen` | Marks one, or every claim, seen → `{ok}` |
| `POST /api/claims/{id}/dismiss` | Puts it away (`dismissedAt`, and seen) → `Claim` |

`Claim`: `id`, `connectionId`, `type` (`ClaimType`: `MEDICAL`, a professional's claim or a
hospital's outpatient one; `PHARMACY`; `DENTAL`; `VISION`; `HOSPITAL_STAY`, inpatient institutional),
`status` (`ClaimStatus`) and `statusText` ("Paid", "Went toward your deductible", "Partly paid",
"Denied", "Pending"), `serviceDate` and `serviceEnd` (`YYYY-MM-DD`), `provider` (the billing
provider, else who performed it, else the facility; the pharmacy for a prescription; named by the
reference's display, a contained resource, or the `Organization`/`Practitioner` read once), `what`
(the services, or the drug), `diagnoses`, `billedCents` (submitted), `allowedCents` (eligible),
`planPaidCents` (benefit; else paid to provider and to patient; else the payment), `youOweCents`
(member liability; else deductible, copay, coinsurance and not covered together), `denialReasons`,
`notes` (the insurer's `processNote`s), `drug`, `daysSupply` and `fillDate` (prescriptions),
`insurer`, `claimNumber` (the insurer's unique claim id, to quote when appealing), `processedOn`,
`lines` (`ClaimLine[]`, each with its `what`, `date`, amounts and `denialReasons`, for claims of more
than one line), `deniedSeenAt` (a denial: when this server first saw it denied), `seenAt`,
`dismissedAt`. `CoverageSummary`: `id`, `connectionId`, `insurer`, `plan` (the plan's name, else
the group's, else the type's words), `kind` ("Medical", "Dental", "Vision", "Pharmacy"),
`memberSince`, `until`, `active`.

What's read, per connection: `Patient` (only to check it's the person's own), `Coverage?patient=`
and `ExplanationOfBenefit?patient=&service-date=ge{two years ago}` (where the insurer refuses the
date, all of them, kept to the same two years here), every page on the same server; then each
provider or insurer named only by a reference (`Organization/{id}`, `Practitioner/{id}`), once, at
most 60. Cancelled, draft or entered-in-error claims, and anything about another patient, are left
out. After a full read, what's no longer there goes.

How a claim's status is worked out: `outcome` `queued` (with no stated adjudication) is pending; a
claim whose every line was denied (a `denialreason` adjudication, or CARIN's `denied`, with nothing
paid on it), or denied as a whole, with nothing paid, is denied (so is `outcome` `error` with
nothing paid); one with some lines denied, or `partiallypaid`, or `outcome` `partial`, is partly
paid; anything else processed is paid. Denial reasons are the reason's words, else a plain sentence
for the usual X12 claim adjustment reason codes (16, 18, 22, 26, 27, 29, 31, 50, 55, 96, 97, 109,
119, 167, 197, 198, 204, 242), else "The insurer didn't say why in words. You can call them and ask
about this claim".

**New denials.** A claim that's denied and wasn't before (or arrives denied) gets `deniedSeenAt` and
is news: a Right now item (`CLAIM_DENIED`) and, on the phone, a notification of its own, until it's
opened, marked seen or put away (30 days at most). At a connection's first import, only denials
processed (or, without that, cared for) in the last 30 days are news, so years of history don't
arrive at once. There's no push: the phone asks `GET /api/claims/summary` after each sync, as it does
for health alerts, and tells each of `newDenials` once (keeping which it told), without the provider
on a locked screen.

## Sharing

| | |
|---|---|
| `GET /api/shares` | `Shares`: who sees this account, and whose this account sees |
| `POST /api/shares` · `PUT /{id}` · `DELETE /{id}` | `ShareRequest` / `ShareChange` (the owner, or the viewer leaving) |

A viewer sends `X-SAMH-View: <ownerId>` with GET requests to see the owner's data, limited to the
shared features (and to those the owner has on): `/api/day`, `/api/trends` and `/api/feed` leave the rest out
(the feed with no "Right now" and no health alerts),
`/api/profile` gives only units, time zone, goals and the features shared, and each feature's own
endpoints need it shared (`/api/series` and `/api/measurements` by their `metric`; photos only with
`PHOTOS`). `/api/fields` gives only the shared features' fields, without the conditions behind them;
`/api/conditions` is never shared, nor are `/api/records` and `/api/claims`. `/api/illness` needs `SYMPTOMS`; its thermometer readings need `VITALS` too, its overnight signs `SLEEP`, its medicines `MEDICATIONS`, and a viewer never sees `help.earlyCall` or why. Meditation sessions and their summary need `MIND` shared
(`/api/meditations/settings` never). A day's `combined` keeps only the readings of shared features.
Anything else with the header (a change, or `/api/me`, devices and their choices, settings, admin,
reports, exports) is refused with 403. Shares go to existing accounts by username, and only for the features picked.
An owner who locked their data with their own key shares its sealed parts only with a viewer who
has a key too (`Share.sealedShared`; see [Your own key](#your-own-key)): otherwise those answer 423
`code: "locked_share"`.

## Where your data goes

| | |
|---|---|
| `GET /api/privacy` | `DataMap`: each way something about the person leaves the server now (only those set up that send something out, and any paused) (`DataDestination`: who's at the other end, the `hosts`, what goes and when, its `state`, how many are set up, and `setUp`, where in the apps it's set up), a `note` on what stays put, and `admins`, what the server's admins can and can't see. Never shared |
| `PUT /api/privacy/{path}` | `DataPathChange` (`{paused}`) → `DataMap`: pauses or resumes one `DataPath` for this person |

`state` is `ON`, `PAUSED` (set up, but paused by the person: nothing goes), `NOT_SET_UP` or
`OFF_ON_SERVER` (the admin turned it off for everyone). Pausing keeps what's set up (a Mealie
token, a webhook, a share) and only stops anything going until it's resumed; every way out checks
it first. `SIGN_IN` can't be paused (`pausable: false`, and a PUT answers 400). While paused,
`MealieStatus.paused` and `AiStatus.paused` are true (the apps say so where Mealie and the
assistant show), and asking for something that would go (a Mealie recipe, the assistant, Home
Assistant's state) answers that it "is paused in Settings › Where your data goes".

`INSURER` ("Your insurer": "Anthem, for your claims") is listed only while an insurer is connected
(with access): its `hosts` are the insurer's API, and its `setUp` is `records`. Medical records'
`HEALTH_RECORDS` counts portals alone.

`OTHER_SERVER` ("Your other server") is listed while the server is paired for high availability
(below): everything goes to it, kept the same way; it can't be paused (`pausable: false`, 400).

The `note` also says that the guided meditations' voices were recorded once, ahead of time, and
are played from this server: no voice service is ever contacted (see Meditation).

## Reminders, digest, webhooks and Home Assistant

| | |
|---|---|
| `GET /api/push/key` | `PushKey`: the server's VAPID public key |
| `POST /api/push/subscriptions` · `GET` · `DELETE /{id}` | `PushSubscriptionInput` / `PushSubscriptionInfo` |
| `POST /api/push/test` | Sends a test notification to this account's browsers |
| `GET /api/reminders/upcoming?hours=24` | `[PushMessage]` with `at`: what's coming, as a browser would show it (the phone app plans its alarms from meds itself) |
| `GET /api/digest/latest` · `GET /api/digest?week=YYYY-MM-DD` | `Digest` (latest: the last one made, or last week's worked out now) |
| `GET /api/digest/smtp` | `SmtpStatus`: whether the server can send email |
| `POST /api/digest/email-test` | Sends the latest digest to `Profile.digest.email` |
| `GET /api/webhooks` · `POST` · `PUT /{id}` · `DELETE /{id}` | `Webhook` (the `secret` comes back once, on POST) |
| `POST /api/webhooks/{id}/test` · `GET /api/webhooks/deliveries` | Sends a `test` event (answers the `WebhookDelivery`) · the last deliveries |
| `POST /api/integrations/keys` · `GET` · `DELETE /{id}` | `IntegrationKey` for Home Assistant (the `token` only on POST) |
| `GET /api/integrations/state` | With an integration key: today's numbers as flat JSON for REST sensors |
| `GET /api/admin/smtp` · `PUT` · `POST /api/admin/smtp/test` | Admins: `{settings, passwordSet}` · `{settings, password?}` · `{to}` |

Every minute the server sends what's due: doses (and again, every `remindAgainMinutes` while
unmarked), refills, appointments, habits, routines, bladder training, change checks, low supplies, cycle reminders,
voice practice, the nightly wind-down and the weekly digest, by browser push (names only if
`ReminderPrefs.showNames`; nothing but doses in quiet hours) and to webhooks subscribed to the
event. A push is a `PushMessage` (JSON, encrypted per RFC 8291); "taken" and "skip" actions carry
`medicationId` and `scheduledFor` for `POST /api/meds/doses`.

Webhook calls are `POST` with a `WebhookPayload` body and `X-SAMH-Signature: sha256=<hex>`, the
HMAC-SHA256 of the body with the hook's secret; three tries for server errors. Names are left out
unless the hook's `includeDetails` is on. Private-network addresses are allowed unless the admin
turns off `webhooksPrivateNetworks`. See [home-assistant.md](home-assistant.md).

The admin sets up mail in `ServerSettings.smtp` (`enabled`, `host`, `port`, `security`
`NONE`/`STARTTLS`/`TLS`, `username`, `from`); the password goes to `PUT /api/admin/smtp` and is
kept sealed. Digest emails leave out sensitive features not in `DigestPrefs.emailModules`.

## Reports and export

| | |
|---|---|
| `GET /api/report.pdf?from=&to=&sections=SLEEP,VITALS,…` | A PDF for a doctor (sections: `ReportSectionKey`; default, every feature that's on) |
| `GET /api/export.zip?from=&to=` | CSV files of everything, and `fhir.json` (a FHIR R4 Bundle) |
| `GET /api/export/fhir?from=&to=` | The FHIR Bundle alone (`application/fhir+json`) |

How the PDF is laid out (`platform/Reports.kt`): a compact cover, then **At a glance** (the days in
the period, how many had something recorded, and each section's `highlights` grouped by section name:
three lines a section and about fourteen in all, so it stays on the first page) and **Contents**
(each section's name with the page its heading is on; the report is laid out twice so the numbers are
real). A section's heading always stays with its first lines and its first chart or table, and a
section that would start in the last third of a page starts on a fresh one. Tables wrap long cells onto
a second line (cut with "…" after that), right-align number columns, repeat the title ("(continued)")
and header row after a page break, and may carry a small `note` line (`ReportTable.note`). Line charts
are at most 120 pt tall, mark every point only up to 45 points, label three to five dates along the
bottom (with the year when the chart crosses one) and say "Target range" for a band; a series with
fewer than two points is left out. Every page after the first carries its section's name at the top
right; the footer has the name, the period and the page. Characters the font can't draw print as "?".

What each report section holds (`ReportSection`: a few plain sentences, tables, charts, and one to
three `highlights` for the first page: a number and what it is, never a diagnosis or advice):

- **Overview**: the averages with the same number of days straight before them ("Previous N days")
  and the change; "Alerts in this period" (the health alerts' own titles, the 15 most recent, with
  their level; they are the app's heads-ups, not diagnoses); a line where the data began after the
  period did ("Recorded from 16 Nov 2026.").
- **Sleep, Activity, Food and drinks**: weekly tables start at the first week with data. Falling
  asleep is only said where the device measured it.
- **Stress and resilience**: a weekly summary, then only the five most stressful days and the days
  that were normal or restored.
- **Vitals** (the section that was "Blood pressure and glucose"; key `VITALS`): blood pressure and
  glucose as before, and **temperature**: thermometer readings (`BODY_TEMPERATURE`, typed in or
  sent) in the person's units (°F for imperial) with the highest and lowest and a line per spell at
  38 °C / 100.4 °F or more; the ring's skin temperature as a chart of how far each night was from
  the person's own usual (never called a body temperature); and, only when the person has turned
  it on and it's ready, the likely body temperature, said to be an estimate with its range.
- **Lab results** appear once. Results typed in and ones from a connected medical record both
  count (a typed result and a record's with the same test, day and value are one). The hormone
  tests (the person's own targets, or the usual hormone tests) are in **Hormone therapy**; the
  rest are in **Medications**; where one of those two sections is off, the other has them all.
  A row is the test's latest result in the period, with its range (the result's own, else the
  person's target), a High or Low flag, and the earlier results in the period under "Previously".
- Dates in tables are "10 Sept" (with the year when the period crosses into another year), and a
  column where every cell is empty is left out.
- Never in a report: insurance claims, photos, the assistant's notes and video links. Someone with
  their own key gets a report only while it is unlocked (423 otherwise).

## The watch app

| | |
|---|---|
| `GET /pebble/config?return_to=` | The watch app's settings page: `return_to` must start `pebblejs://close`; redirects to the web app's `/watch-setup?return_to=…` |
| `POST /api/watch/keys` | Signed in: makes a `WATCH` key, as an `IntegrationKey` whose `url` is the server's address. `/watch-setup` then goes to `return_to + "#" + encodeURIComponent(JSON.stringify({server, token}))` |
| `GET /api/watch/today` | `WatchToday` (with a `WATCH` key, or any app sign-in); `water` is false when the person has turned water off: the watch then hides its water tap and progress |
| `POST /api/watch/log` | `WatchLog`: one tap from the watch |
| `POST /api/ingest` | A `WATCH` key may also send data in, like an upload key |

## The AI connector (MCP)

`POST /mcp/<token>` (or `POST /mcp` with `Authorization: Bearer <token>`) speaks the Model
Context Protocol over Streamable HTTP, answering each JSON-RPC request with plain JSON. Tokens
come from `POST /api/me/connectors`: `MCP` links read the account's data, `MCP_WRITE` links can
also log entries. A link only ever reads its own account: `allAccounts` is refused, and an old
`MCP_ALL` link reads only its own account (never the sensitive modules). An admin's own link also
gets the server's log and settings. `ConnectorRequest.modules` names the sensitive modules a link
may read (and, for `MCP_WRITE`, log to). `tools/list` describes each tool.

## Admin

`GET/POST /api/admin/users`, `PATCH/DELETE /api/admin/users/{id}`,
`POST /api/admin/users/{id}/reset`, `DELETE /api/admin/users/{id}/sessions`,
`GET/PUT /api/admin/settings`, `POST /api/admin/oidc/test`, `POST /api/admin/orchestrator/test`
`{url}` → `{ok, message}` (whether an orchestrator answers there).

**Security and backups** (Admin › Security). Admins only; none of it shows anyone's data.

| | |
|---|---|
| `GET /api/admin/security` | `SecurityStatus`: `databaseEncrypted`, `cipher` ("SQLCipher 4 (AES-256, HMAC-SHA512)"), `keySource` (`data-folder`, `key-file` or `environment`), `line` (what Admin shows: "Database encrypted · key from …", or why not), `warnings` (why it isn't encrypted yet, in plain words), `unencryptedCopyUntil` (when the plain copy kept from before encryption is shredded, while it's there), `photosSealed` |
| `DELETE /api/admin/security/unencrypted-copy` | Shreds that plain copy now → `SecurityStatus`; 404 when there's none |
| `GET /api/admin/backup` | An encrypted backup: a zip of `backup.json` (`BackupManifest`: `format` "samh-backup", `version`, `server`, `createdAt`, `schema`, `cipher`, `keyId`, `photos`; nothing personal), `samh.db` (a consistent copy of the whole database, `VACUUM INTO` an encrypted file, checked, even if the one in use isn't encrypted yet) and `photos/…` (the sealed photo files as they are). Never the key (`secret.key`) or `usda-foods.db`. Sent as it is (`application/zip` is never gzipped). 409 if the data folder hasn't room for the copy |
| `GET /api/admin/backups` | Back up automatically: `BackupStatus` `{schedule: {every: OFF\|DAILY\|WEEKLY, keep, folder}, folder, defaultFolder, running, lastAt, lastFile, lastBytes, lastError, lastErrorAt, nextAt, kept}`. Off on a new server; `folder` blank is `<data>/backups`; `lastError` says in plain words why the last try made none (no room, a folder it can't write to), and is cleared once one works; `kept` counts its own files in the folder |
| `PUT /api/admin/backups` | `BackupSchedule` `{every, keep, folder}` → `BackupStatus`. `keep` 1–365 (7 by default); `folder` blank or a full path, which the server must be able to make and write to (400 otherwise). Backups start at about 3 in the morning, the server's time: each night (`DAILY`) or once a week (`WEEKLY`; a night the server is off is made up the next). Each is the same zip as `GET /api/admin/backup`, named `samh-backup-<UTC yyyy-MM-dd-HHmmss>.zip`, made only when the folder has room for it, written to a hidden temporary file and renamed into place; after it, its own oldest files (`samh-backup-*.zip`) beyond `keep` are removed, and nothing else ever is |
| `POST /api/admin/backups/run` | Makes one now, in the background → `BackupStatus` (`running`); 409 while one is under way |

`keyId` is derived from the server's key and tells nothing about it; `samh-server restore-backup
<file>` checks it before restoring (README › Backups).

**New accounts.** `POST /api/admin/users` takes `NewUser` `{username, displayName, role, email?}`
(a `password` is refused with 400: admins never choose one) and answers a `PasswordResetLink` with
`purpose: SET_UP`: the account has no password until the person opens the link (`/reset#<token>`,
"Choose your password"), which works once for 72 hours and is emailed to `email` where mail is set
up (the address is used for that once, not kept; 400 if it doesn't look like one). `User.hasPassword`
is false until then; `User.reset` says where the link stands, and starting a reset for an account
that hasn't chosen a password makes a new set-up link. Single sign-on accounts are made by signing in.

**Password resets.** Admins never set a local account's password or turn its two-factor off.
`POST /api/admin/users/{id}/reset` takes `PasswordResetStart` `{lostTwoFactor}` and answers
`PasswordResetLink` `{url, expiresAt, emailed, lostTwoFactor, user}`: `url` is
`{publicUrl}/reset#<token>`, shown to the admin this once to pass on in person. The token is 256
random bits, kept only as a hash, lasts 24 hours and works once; a new reset replaces the one before.
It's also emailed to the person when mail is set up, they've given an address (the weekly email's),
and they haven't paused email (Where your data goes). Nothing changes until the person finishes it at
`/reset` (`POST /api/auth/reset`, above): with two-factor on they need a code too, unless
`lostTwoFactor` (only taken when two-factor is on): then it's turned off with the reset and set up
again before anything else at their next password sign-in (`User.twoFactorSetupDue`; 403 "Set up
two-factor sign-in again first" meanwhile). Starting one is in the person's access history ("An admin
started a password reset") and Today's Right now (`NowKind.ACCOUNT`, action `security.open`, until it's
used or runs out; the phone notifies after a sync from `SecurityOverview.resetPending`); finishing is in
their history, and Right now says "Your password was reset on …" for a week (`SecurityOverview.passwordResetAt`).
`GET /api/admin/users` adds `User.reset` (`PasswordResetStatus`: `state` `STARTED`/`COMPLETED`/`EXPIRED`,
`startedAt`, `expiresAt`, `completedAt`, `lostTwoFactor`, `emailed`, `purpose`), never the link. 400 for an
account that signs in through single sign-on (its provider resets passwords) or is turned off. The old
`POST /api/admin/users/{id}/password` answers 410. `User.twoFactor`
says whether it's on; an admin never sees a secret or anyone's history. Security settings in
`ServerSettings`: `requireTwoFactor` (off by default), `maxIdleSignOut` (null: no limit),
`httpsOnly` (`WARN` by default; `ON` only from an HTTPS request, else 409), `plainHttpOnHomeNetwork`;
`AdminSettings` adds `allowHttpForDevelopment`, `requestOverHttps`, `plainHttpRisk` and `plainHttp`. `samh-server reset-admin-password` (on the server itself) sets the break-glass admin's password at once and also turns its two-factor off: whoever can run it owns the box, which is the trust boundary.

**Medical records' key** (Admin › Medical records › Epic). `AdminSettings.recordsJwksUrl` is the
JWK Set URL to register; `recordKeys` lists the published keys as `RecordKeyInfo` (`kid`,
`createdAt`, `current`, and for a replaced key `publishedUntil`), never a key itself.
`POST /api/admin/records/keys` makes a new key to sign with → `RecordKeyInfo[]`: the one before stops
signing but stays in the JWK Set for 30 days, so setups under way keep working. Admins only.

**Anthem** (Admin › Medical records › Anthem; `ServerSettings.records.anthem`: `enabled`, `clientId`,
`auth` (`KEY` or `SECRET`, as above; Anthem takes `client_secret_basic`, `client_secret_post` and
`private_key_jwt`), and `fhirBaseUrl`). The secret goes in `SettingsChange.recordSecrets.ANTHEM`.
`AdminSettings.recordPresets` (`RecordPreset`: `provider`, `label`, `organization`, `fhirBaseUrl`)
offers Anthem's production (Anthem Blue Cross and Blue Shield) and sandbox addresses; the address
must be `https://` (a slash at the end is dropped), and turning it on needs one (400 otherwise).
`recordsRedirectUri` is the redirect URI to register; `recordsJwksUrl` the JWK Set URL, with the key.
From the environment: `SAMH_ANTHEM_CLIENT_ID`, `SAMH_ANTHEM_CLIENT_SECRET`, `SAMH_ANTHEM_FHIR_URL`.

**USDA's food list on this server** (Admin › Food search; `ServerSettings.usdaLocal`: `use`,
`packaged`, `autoUpdate`). With `use` and a copy here, food searches and barcodes are answered from
`usda-foods.db` in the data folder and nothing leaves the server; until a copy is here, the online
service answers where a key is set (and `onlineError` says the copy isn't here yet), else Open Food
Facts where it's on.

| | |
|---|---|
| `GET /api/admin/usda-local` | `UsdaLocalStatus`: `ready`; `working`, `phase` and `progress` (0–1) while a download is under way; the copy's `release` (date), `packaged`, `foods` and `bytes` on disk; `lastUpdated`, `lastChecked`, `nextCheck`; `newer` (a newer release's date, from the last check); `error` and `errorAt` (the last failure, in plain words); and roughly what each choice takes (`everydayDownload`, `everydayDisk`, `allDownload`, `allDisk`, in bytes) |
| `POST /api/admin/usda-local/download` | Downloads the latest release (everyday foods, and packaged ones with `usdaLocal.packaged`) in the background → `UsdaLocalStatus`; 409 if one is under way |
| `POST /api/admin/usda-local/check` | Looks for a newer release now → `UsdaLocalStatus` |
| `DELETE /api/admin/usda-local` | Stops a download under way and removes the copy → `UsdaLocalStatus` |

The files are found on USDA's download page (`https://fdc.nal.usda.gov/download-datasets/`, public
domain) by their names, `FoodData_Central_{foundation_food,sr_legacy_food,survey_food,branded_food}_json_{date}.zip`,
the newest of each kind. Free space is checked first (the largest file, the new copy and a margin);
each file goes to a temporary file in the data folder, is read as it streams into a new copy beside
the one in use (never whole into memory), and is deleted; the new copy is swapped in at once when
complete, so search keeps working from the old one meanwhile, and a failure keeps it. Redirects are
followed only to the same host over https. Each month (while `use` is on) the server looks for a
newer release; with `autoUpdate` it downloads it too, the same way, and a failure waits for the
next check. The copy keeps each food's name, brand, barcode, data type, serving and nutrients per
serving, with an FTS5 index (a LIKE search where SQLite has no FTS5).

## High availability

Two of the owner's own servers: a **main**, which takes every change, and a **standby**, which
copies each one within seconds and takes over when the main has been gone for the failover wait.
Nothing goes anywhere but those two servers. Models in `shared/…/Ha.kt` (`HaRole`, `HaInfo`,
`HaStatus`, …); the server side is `server/…/ha/`.

**For the apps.**

| | |
|---|---|
| `GET /api/ha` | No sign-in. `HaInfo` `{role: ALONE\|MAIN\|STANDBY, term, main?, servers[], readOnly}`: `servers` is both addresses (this one first), `main` where changes go. `{role: ALONE, term: 0, servers: []}` when not paired |

Every `/api` (and `/mcp`) answer of a paired server carries `X-SAMH-Role` and `X-SAMH-Term`. The
apps keep the highest term they've seen and send it back as `X-SAMH-Term` on every request: a
main that hears of a higher term asks the other server (signed, at most every 5 seconds) and, if
it's true, steps down at once (the request then answers 409 below). A request with a header that
isn't confirmed is answered as usual.

On a standby (and on a main for the few seconds it hands over), every change (anything but GET,
HEAD, OPTIONS) answers **409** with `ErrorBody` `{error, code: "standby", main, term}`, except
signing in and out (`/api/auth/login`, `login/code`, `logout`, `app/code`, `app/token`,
`orchestrator`, `reset/check`: a sign-in made on a standby lasts there until its next whole copy,
or for good once it's promoted), `/api/admin/ha*` and `/api/replication/*`. Reads work as on the main,
with the same sign-ins (sessions, and each person's key wraps, are copied): a phone switches to
`main` for changes, or keeps them in its outbox, and reads from either. MCP connector links work
only on the main.

**Admin › Server › High availability.** Admins only; each control is confirmed, and is in the
events (with who did it) and the server's log. Nothing in it is anyone's data.

| | |
|---|---|
| `GET /api/admin/ha` | `HaStatus`: `role`, `term`, `state` (`ALONE`, `MAIN`, `STANDBY_AWAY`, `COPYING`, `CATCHING_UP`, `IN_SYNC`, `MAIN_AWAY`, `PAUSED`, `VERSION_MISMATCH`, `RECONCILING`, `HANDING_OVER`, `PAIRING_LOST`), `problem` (plain words, when something needs the admin), `thisUrl`, `peerUrl`, `pairedAt`, `schema`, `version`, `keyId` (from the key, never the key: both servers show the same), `lastSeq` (the last change made on the main), `appliedSeq` (the last the standby has), `lagChanges`, `lagSeconds`, `lastContactAt` (the other server's last word), `logChanges` (changes kept on this server), `failoverWaitMinutes`, `autoFailover`, `failoverAt` (when this standby takes over if the main stays silent), `paused`, `copy` (`{bytes, total}` while a whole copy comes over), `filesPending`, `allowHttp`, `reports` (`HaReconcileReport`s), `events` (`HaEvent` `{at, kind, detail, by?}`) |
| `POST /api/admin/ha/pairing-code` | On the server to be the main → `HaPairingCode` `{code, expiresAt, mainUrl}`: shown once, 10 minutes, used once (five wrong tries end it). Not on a standby (409). On a main, pairing again replaces its standby |
| `POST /api/admin/ha/pair` | On the server to be the standby: `HaPairRequest` `{mainUrl, code, thisUrl?, confirm: true}` → `HaStatus`. **Everything on this server is replaced by the main's** (400 without `confirm`; 409 if it's paired already). `thisUrl` (how the main reaches it) defaults to its public address. 409 `key_mismatch` (different `secret.key`, with the steps), `version`, `bad_code`, `expired`, `no_code`; 502 if the main can't be reached |
| `POST /api/admin/ha/promote` | On a standby: `HaConfirm` `{confirm: true, force?}`. The main is asked to hand over (it stops taking changes, this server copies the last of them, becomes the main with term + 1, and the old main becomes its standby, nothing to merge). If the main doesn't answer: 409 `main_unreachable`, unless `force` (then what the main took that hadn't arrived is merged when it's back). 409 until the standby has had its first whole copy |
| `POST /api/admin/ha/make-standby` | On a main: `{confirm: true}`: the standby takes over cleanly (as promote, asked from this side); 409 if it can't be reached |
| `POST /api/admin/ha/pause` | `HaPause` `{paused}`: on a standby, copying stops and it never takes over while paused; on a main, it hands out no changes (but stays in touch, so the standby doesn't take over) |
| `POST /api/admin/ha/unpair` | `{confirm: true}`: both servers (the other is told) go back to being on their own, each with everything it has; the change log goes. Nothing is deleted |
| `PUT /api/admin/ha/settings` | `HaSettingsChange` `{failoverWaitMinutes? (2–1440, 10 by default), autoFailover?}` → `HaStatus`; the other server is told, and the main's settings win |

**How copying works.** On a main, a trigger on every table (made at each start and each change of
role, from the tables as they are) writes each committed change into `repl_log` (`seq`, table,
primary key, `I`/`U`/`D`, the row as JSON, when) in the same transaction. Tables that stay on each
server: `repl_log`, `repl_state`, `repl_files`, `day_cache` (each server works days out itself;
a standby clears a person's kept days as their changes arrive), and the `settings` rows
`usda.local` and `transport.plainHttp`. The standby pulls with a long poll (`GET
/api/replication/changes?after=<seq>&wait=…`, up to 2,000 changes or 8 MB a time), applies each
batch in one transaction with how far it got (upsert or delete by primary key: applying twice is
harmless), and fetches the photo files the batch names. A new standby, or one that fell behind
what's kept, first takes a whole copy: the database `VACUUM INTO` a file encrypted with the
shared key (as backups are), as of a change number, in resumable chunks, checked (`quick_check`,
schema), swapped in in one transaction; then every photo file. The main keeps changes until the
standby has them, and at most 7 days. Each server's address while paired is its own (`thisUrl`
overrides `publicUrl`).

**Between the servers** (`/api/replication/*`, not for the apps). Every request is signed with
the pair's own key (made at pairing, kept sealed on both, never shown): HMAC-SHA256 over the
method, path and query, time, a random nonce and the body's hash (`X-SAMH-Pair`, `X-SAMH-Time`,
`X-SAMH-Nonce`, `X-SAMH-Signature`). More than two minutes off (`clock`), a nonce seen before
(`replay`), a wrong signature (`bad_signature`) or an unknown pairing (`unpaired`) answer 401.
Every body, both ways, is also sealed (AES-256-GCM) with a key derived from the pair's key and the
shared `secret.key` and bound to the request's nonce, so a proxy that ends TLS in between reads
nothing. Pairing sends the code and a proof derived from `secret.key`; the main answers with the
pair's key sealed under the code and `secret.key`. `secret.key` itself is never sent. Only
`https://` addresses, unless `SAMH_ALLOW_HTTP` (development) is on. Endpoints: `hello` (key id,
schema, version, role), `pair`, `changes`, `heartbeat` (both ways: each says its role, term and
where it is), `copy` / `copy/{id}` / `copy/{id}/done`, `files` / `file`, `handover`, `step-down`,
`take-over`, `reconcile`, `settings`, `unpaired`.

**Failover.** Each server keeps a role and a term. A standby that has had its whole copy and hasn't
heard from its main (no answer to its polls, and no heartbeat from the main, which sends one every
30 seconds) for the failover wait becomes the main by itself: term + 1, its change log starting
after the last change it copied. A main hears of a higher term from the other server's heartbeat
(either way) or from a phone (above), and steps down: if it took no changes after the new term
began, it simply copies on from there; if it did, those changes go to the new main to merge
(`reconcile`), and it takes a fresh whole copy. Only the main (or a server on its own) runs
scheduled jobs: reminders, digests, records syncs, backups, the air pressure round, USDA updates.

**Merging what an old main took.** Each row's last change from the old main, in order: a row
missing here goes in; a row only the old main changed takes its change; a row both changed (or one
changed and the other deleted) keeps the later change by when each was made (last writer wins), and
is a conflict in the report. Rows are matched by their primary key, or by their natural (unique) key
where that finds one (a ring both servers registered, under different random ids; readings, whose
row numbers mean different rows on each): ids found that way are swapped for this server's in the
rows that follow. Rows that can't go in (their account was deleted here meanwhile) are counted as
`skipped`. The report (`HaReconcileReport` `{at, fromTerm, changes, inserted, updated, deleted,
unchanged, conflicts, skipped, items: [{table, theirsAt, oursAt, kept, change}]}`) has tables and
times only.

**Where your data goes.** While paired, `GET /api/privacy` lists `OTHER_SERVER` ("Your other
server (standby)" or "(main)"): everything, kept the same way, within seconds of each change. It
can't be paused per person (`pausable: false`; a PUT answers 400): it's the server's own copy.
