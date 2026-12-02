package com.health.api

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Signing in safely, and seeing who signed in: two-factor sign-in, the person's own access history,
 * their sign-ins, automatic sign-out and the first-run notice (docs/API.md, "Security"). Built to
 * HIPAA's Security Rule technical safeguards as good practice; the app isn't covered by HIPAA, so
 * nothing here ever says it's "HIPAA compliant".
 */
object Notices {
    /** Shown once per person, at their first sign-in on either app, with [DISCLAIMER_BUTTON]. */
    const val DISCLAIMER =
        "This app isn't covered by HIPAA and isn't HIPAA compliant. It follows HIPAA's security safeguards where it can, " +
            "but it's software you or someone you trust runs, so put in only what you're comfortable with."

    const val DISCLAIMER_BUTTON = "Got it"

    /** Raised when [DISCLAIMER] changes in a way people should read again. */
    const val DISCLAIMER_VERSION = 1
}

// ---- Two-factor sign-in ----

/** How someone signed in. */
@Serializable
enum class SignInMethod {
    /** A password alone (no two-factor on the account). */
    PASSWORD,
    /** A password, then a code from an authenticator app. */
    TWO_FACTOR,
    /** A password, then one of the account's recovery codes. */
    RECOVERY_CODE,
    /** The identity provider (single sign-on). */
    SSO,
    /** A ticket from SuperAwesomeMagicalOrchestrator on the same device. */
    ORCHESTRATOR,
    /** The app, approved from a browser that was signed in (`/api/auth/app/token`). */
    APP_APPROVAL,
}

/** What the second step of a sign-in takes. */
@Serializable
enum class SecondStepMethod { TOTP, RECOVERY_CODE }

/**
 * A right password for an account with two-factor on: no sign-in yet, only [token], which lasts
 * until [expiresAt] (five minutes) and takes a few wrong codes before it's dropped.
 */
@Serializable
data class SecondStep(
    val token: String,
    val expiresAt: Long,
    val methods: List<SecondStepMethod> = listOf(SecondStepMethod.TOTP, SecondStepMethod.RECOVERY_CODE),
)

/**
 * `POST /api/auth/login`'s answer when the password was right and a code is needed: HTTP 401, so an
 * app that doesn't know about two-factor shows [error] instead of signing in half-way.
 */
@Serializable
data class SecondStepNeeded(val error: String, val secondStep: SecondStep)

/** `POST /api/auth/login/code`: the code from the authenticator app (6 digits), or a recovery code. */
@Serializable
data class SecondStepRequest(val token: String, val code: String)

/** Where the person's two-factor sign-in stands (`GET /api/security/two-factor`). */
@Serializable
data class TwoFactorStatus(
    /** Whether this account can use it: it signs in with a password (single sign-on relies on its provider). */
    val available: Boolean,
    val enabled: Boolean,
    val enabledAt: Long? = null,
    /** Recovery codes not used yet. */
    val recoveryCodesLeft: Int = 0,
    /** The server's admin asks everyone with a password to use it. */
    val required: Boolean = false,
    /** When an admin last turned it off, with a password reset (so the person can notice). */
    val clearedByAdminAt: Long? = null,
)

/**
 * A new authenticator to add (`POST /api/security/two-factor/setup`): the apps show [otpauthUri] as
 * a QR code, and [secret] for typing in. Nothing changes until a first code confirms it.
 */
@Serializable
data class TwoFactorSetup(
    /** Base32, without padding. */
    val secret: String,
    val otpauthUri: String,
    val issuer: String,
    val accountName: String,
    val algorithm: String = "SHA1",
    val digits: Int = 6,
    val periodSeconds: Int = 30,
    /** Confirm before this, or start again. */
    val expiresAt: Long,
)

/** A code from the authenticator app, or a recovery code. */
@Serializable
data class CodeRequest(val code: String)

/** Turning two-factor off: the password and a code. */
@Serializable
data class TwoFactorOff(val password: String, val code: String)

/** New recovery codes: shown this once, never again (only their hashes are kept). */
@Serializable
data class RecoveryCodes(val codes: List<String>, val status: TwoFactorStatus)

// ---- Automatic sign-out ----

/** "Sign out after N of not using it". */
@Serializable
enum class IdleSignOut(val minutes: Int?, val label: String) {
    OFF(null, "Off"),
    MINUTES_15(15, "15 minutes"),
    HOUR_1(60, "1 hour"),
    HOURS_8(480, "8 hours"),
    DAY_1(1440, "1 day"),
    WEEK_1(10080, "1 week"),
    ;

    companion object {
        val DEFAULT = WEEK_1
    }
}

/**
 * The person's automatic sign-out (`GET/PUT /api/security/idle`). Browsers are signed out by the
 * server after [effectiveMinutes] unused; the Android app keeps its sign-in (it syncs in the
 * background) and locks itself after the same time instead.
 */
@Serializable
data class IdleSettings(
    val choice: IdleSignOut = IdleSignOut.DEFAULT,
    /** What applies: the person's choice, or the admin's maximum if that's shorter. Null: off. */
    val effectiveMinutes: Int? = IdleSignOut.DEFAULT.minutes,
    /** The longest the server's admin allows; null: no limit. */
    val adminMaximum: IdleSignOut? = null,
    /** The choices to offer (none longer than [adminMaximum]). */
    val choices: List<IdleSignOut> = IdleSignOut.entries,
)

@Serializable
data class IdleChange(val choice: IdleSignOut)

// ---- Sign-ins ----

/** A browser or the app signed in, for "Was this you?" (`GET /api/security/sessions`). */
@Serializable
data class SignInSession(
    val id: String,
    /** [SessionKind.WEB] or [SessionKind.APP]. */
    val kind: SessionKind,
    /** "Firefox on Windows", the app's device name. */
    val device: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val expiresAt: Long,
    val current: Boolean = false,
    /** The address it signed in from (sign-ins from before this was kept have none). */
    val signedInFrom: String? = null,
    val method: SignInMethod? = null,
)

@Serializable
data class SignedOut(val count: Int)

// ---- Access history ----

/** What an access history entry is about. Kinds a newer server adds read as [OTHER]. */
@Serializable(with = AccessKindSerializer::class)
enum class AccessKind {
    SIGN_IN,
    SIGN_IN_FAILED,
    SIGN_OUT,
    /** A key or link made: an upload key, Home Assistant, the watch, an AI connector link. */
    KEY_MADE,
    TWO_FACTOR_ON,
    TWO_FACTOR_OFF,
    RECOVERY_CODES_MADE,
    RECOVERY_CODE_USED,
    PASSWORD_CHANGED,
    /** Someone viewing what's shared with them: one entry a day for each. */
    SHARE_VIEWED,
    /** An AI connector link used: one entry a day for each. */
    CONNECTOR_USED,
    RECORDS_SYNCED,
    EXPORT,
    REPORT,
    /** A way out paused or resumed (Settings › Where your data goes). */
    DATA_PATH_CHANGED,
    /** Their own key turned on or off (Security › Lock my data with my own key). */
    OWN_KEY_ON,
    OWN_KEY_OFF,
    /** A new sign-in given their key from a signed-in device (or turned away). */
    DEVICE_APPROVED,
    /** The recovery key used to unlock a sign-in, or a new one made. */
    RECOVERY_KEY_USED,
    /** Their key given to a key or connector link (made while unlocked, or approved). */
    KEY_WRAPPED,
    OTHER,
}

object AccessKindSerializer : KSerializer<AccessKind> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("com.health.api.AccessKind", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: AccessKind) = encoder.encodeString(value.name)
    override fun deserialize(decoder: Decoder): AccessKind = decoder.decodeString().let { name -> AccessKind.entries.firstOrNull { it.name == name } } ?: AccessKind.OTHER
}

/**
 * One thing that happened to the account. A day's summary ([SHARE_VIEWED], [CONNECTOR_USED],
 * wrong passwords from one address, a records connection brought up to date) is one entry from
 * [at] to [until].
 */
@Serializable
data class AccessEvent(
    val id: String,
    val at: Long,
    val kind: AccessKind,
    /** In plain words: "Signed in with a password and a code", "Sam looked at what you share". */
    val what: String,
    /** The last time, for a day's summary. */
    val until: Long? = null,
    /** How many times, where that means something (wrong passwords). */
    val count: Int? = null,
    val method: SignInMethod? = null,
    /** The address it came from, as this server saw it (never looked up anywhere). */
    val ip: String? = null,
    /** "Firefox on Windows", "The app", from the User-Agent or the app's device name. */
    val device: String? = null,
    /** The sign-in it was made with, where there's one (it may have ended since). */
    val sessionId: String? = null,
    val session: String? = null,
    /** The first sign-in from this device. */
    val newDevice: Boolean = false,
    /** Worth a look: wrong passwords or codes, a recovery code used, two-factor turned off, an admin's change. */
    val attention: Boolean = false,
)

/** `GET /api/security/history?days=`: the person's own, newest first. Admins can't read anyone's. */
@Serializable
data class AccessHistory(val events: List<AccessEvent>, val days: Int, val keptDays: Int = 400)

// ---- HTTPS only ----

/**
 * What the server does with plain HTTP from the network (`ServerSettings.httpsOnly`,
 * `SAMH_HTTPS_ONLY`). [WARN] for every server until its admin turns it [ON], so an upgrade never
 * locks anyone out behind a proxy the server wasn't told to trust.
 */
@Serializable
enum class HttpsOnly {
    /** Plain HTTP is answered, and noted for Admin › Server. */
    OFF,
    /** Plain HTTP is answered, noted for Admin › Server, logged once a day, and sign-ins over it are marked in the person's history. */
    WARN,
    /** Plain HTTP is sent to the https address (GET, HEAD) or refused. */
    ON,
}

/** Whether plain HTTP has reached the server lately (`AdminSettings.plainHttp`). */
@Serializable
data class PlainHttpStatus(
    /** The last plain HTTP request from the network (not this machine itself); null: none seen. */
    val lastAt: Long? = null,
    /** Whether it came from a home-network address (else from outside). */
    val fromHomeNetwork: Boolean = false,
    /** Since when the server has been watching. */
    val watchingSince: Long,
    /** "Ready to turn on": watched for a day, and no plain HTTP in the last 24 hours. */
    val readyToTurnOn: Boolean = false,
)

// ---- The overview ----

@Serializable
data class DisclaimerStatus(
    val text: String = Notices.DISCLAIMER,
    val button: String = Notices.DISCLAIMER_BUTTON,
    val version: Int = Notices.DISCLAIMER_VERSION,
    val acknowledgedAt: Long? = null,
    /** Show it now: this person hasn't said "Got it" to this version. */
    val show: Boolean = true,
)

/** Settings › Security in one go (`GET /api/security`). */
@Serializable
data class SecurityOverview(
    val twoFactor: TwoFactorStatus,
    val idle: IdleSettings,
    val disclaimer: DisclaimerStatus,
    /** When an admin last chose the password (a new account's). */
    val passwordSetByAdminAt: Long? = null,
    val historyKeptDays: Int = 400,
    /** When the person last reset their password with a link an admin started. */
    val passwordResetAt: Long? = null,
    /** A reset an admin started for this person that hasn't been used or run out yet. */
    val resetPending: PasswordResetPending? = null,
)

// ---- Password resets ----

/**
 * An admin never chooses anyone's password. A new local account comes with a set-up link
 * ([PasswordResetPurpose.SET_UP], [SET_UP_HOURS] hours), and a reset (`POST
 * /api/admin/users/{id}/reset`) makes a single-use link that lasts [HOURS] hours; either way the
 * person chooses their own at [PAGE]. A reset still asks for two-factor unless the admin said
 * they've lost it too.
 */
object PasswordResets {
    const val HOURS = 24
    const val SET_UP_HOURS = 72
    /** The page: the token goes after `#`, so it never reaches a server's log or another site. */
    const val PAGE = "/reset"

    fun hours(purpose: PasswordResetPurpose) = if (purpose == PasswordResetPurpose.SET_UP) SET_UP_HOURS else HOURS
}

@Serializable
enum class PasswordResetState { STARTED, COMPLETED, EXPIRED }

/** What a link is for: a new account's first password, or a reset of one it has. */
@Serializable
enum class PasswordResetPurpose { RESET, SET_UP }

/** Where the latest reset an admin started stands, as Admin › People shows it: never the link, never a password. */
@Serializable
data class PasswordResetStatus(
    val state: PasswordResetState,
    val startedAt: Long,
    val expiresAt: Long,
    val completedAt: Long? = null,
    /** The admin said they've lost their two-factor too: the reset lets them set it up again. */
    val lostTwoFactor: Boolean = false,
    /** The link was emailed to them too. */
    val emailed: Boolean = false,
    val purpose: PasswordResetPurpose = PasswordResetPurpose.RESET,
)

/** `POST /api/admin/users/{id}/reset`. */
@Serializable
data class PasswordResetStart(val lostTwoFactor: Boolean = false)

/**
 * The link, shown to the admin this once to pass on in person (and emailed to the person where
 * that's possible): a reset's, or a new account's set-up link (`POST /api/admin/users` answers one).
 */
@Serializable
data class PasswordResetLink(
    val url: String,
    val expiresAt: Long,
    val emailed: Boolean,
    val lostTwoFactor: Boolean,
    val user: User,
    val purpose: PasswordResetPurpose = PasswordResetPurpose.RESET,
)

/** `POST /api/auth/reset/check`: the token from the link. */
@Serializable
data class ResetToken(val token: String)

/** What the reset page needs to know before the person types anything. */
@Serializable
data class ResetCheck(
    val username: String,
    val displayName: String,
    val expiresAt: Long,
    /** Two-factor is on and stays on: a current code or a recovery code is needed too. */
    val needsCode: Boolean,
    /** Two-factor is turned off with the reset, to be set up again at the next sign-in. */
    val lostTwoFactor: Boolean,
    /** [PasswordResetPurpose.SET_UP]: a new account choosing its first password ("Choose your password"). */
    val purpose: PasswordResetPurpose = PasswordResetPurpose.RESET,
)

/** `POST /api/auth/reset`: the new password, and the code where [ResetCheck.needsCode]. */
@Serializable
data class ResetRequest(val token: String, val password: String, val code: String? = null)

@Serializable
data class ResetDone(
    val username: String,
    /** They sign in next and set up two-factor before anything else. */
    val twoFactorSetupNext: Boolean = false,
    val purpose: PasswordResetPurpose = PasswordResetPurpose.RESET,
)

/** For the person: an admin started a reset for them that hasn't been used or run out yet. */
@Serializable
data class PasswordResetPending(val startedAt: Long, val expiresAt: Long, val emailed: Boolean = false)
