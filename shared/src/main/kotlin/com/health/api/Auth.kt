package com.health.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How the server and apps read and write JSON: unknown fields are skipped, so either can be newer. */
val ApiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

@Serializable
enum class Role { ADMIN, USER }

@Serializable
data class User(
    val id: String,
    val username: String,
    val displayName: String,
    val role: Role,
    /** The local admin made at first start, which can always sign in with its password. */
    val breakGlass: Boolean = false,
    val disabled: Boolean = false,
    /** Signs in through the identity provider (Authentik etc.). */
    val oidc: Boolean = false,
    val hasPassword: Boolean = false,
    val createdAt: Long,
    val lastLoginAt: Long? = null,
    /**
     * An admin chose this password (accounts made, or reset, before set-up and reset links): until
     * the person chooses their own, only that (and signing out) works. Admins can't choose anyone's
     * password any more: a new account gets a set-up link, and a reset is finished by the person ([reset]).
     */
    val mustChangePassword: Boolean = false,
    /** When an admin last chose the password (a new account's, or an old-style reset), so the person can notice. */
    val passwordSetByAdminAt: Long? = null,
    /** Two-factor sign-in is on (the secret itself is never sent anywhere). */
    val twoFactor: Boolean = false,
    /** When an admin last turned two-factor off (with an old-style password reset), so the person can notice. */
    val twoFactorClearedByAdminAt: Long? = null,
    /** When the person last reset their password with a link an admin started ("Your password was reset on …"). */
    val passwordResetAt: Long? = null,
    /** They reset their password having lost their two-factor: their next password sign-in sets it up again before anything else. */
    val twoFactorSetupDue: Boolean = false,
    /** Admin › People only: where the latest password reset an admin started for them stands (never the link). */
    val reset: PasswordResetStatus? = null,
    /** Their data is locked with their own key (single sign-on accounts; Admin › People sees only this, never a key). */
    val ownKey: Boolean = false,
) {
    val isAdmin: Boolean get() = role == Role.ADMIN
}

/**
 * A browser, the app, an upload key (which can only send data in), an AI connector link (MCP):
 * read-only, or able to log entries too (MCP_ALL: an admin's old every-account link, which now
 * reads only its own account); a Home Assistant key
 * (reads /api/integrations/state only); or the watch app (/api/watch/… only).
 */
@Serializable
enum class SessionKind {
    WEB, APP, UPLOAD, MCP, MCP_WRITE, MCP_ALL, INTEGRATION, WATCH;

    val isConnector: Boolean get() = this == MCP || this == MCP_WRITE || this == MCP_ALL
}

@Serializable
data class ConnectorRequest(
    /** Let the AI log food, water, weight, workouts and check-ins (not only read). */
    val allowLogging: Boolean = false,
    /** No longer offered: a link only reads its own account. Sent true, it's refused. */
    val allAccounts: Boolean = false,
    val name: String = "",
    /** The sensitive modules (mind, cycle, bladder and bowel, medications, symptoms, hormones, appointments) it may read. */
    @Serializable(with = ModuleSetSerializer::class) val modules: Set<Module> = emptySet(),
)

@Serializable
data class ConnectorLink(val url: String, val token: String)

/** A signed-in browser or app, as shown in the account's list of devices. */
@Serializable
data class SessionInfo(
    val id: String,
    val kind: SessionKind,
    val name: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val expiresAt: Long,
    val current: Boolean = false,
    /** For connector links: the sensitive modules it may read. */
    @Serializable(with = ModuleListSerializer::class) val scope: List<Module> = emptyList(),
)

@Serializable
data class OidcButton(val label: String)

@Serializable
data class AuthConfig(
    val serverName: String,
    val version: String,
    /** Whether the password form is offered (the break-glass admin can always use it). */
    val localLogin: Boolean,
    val oidc: OidcButton? = null,
    /** Whether apps may sign in with a ticket from SuperAwesomeMagicalOrchestrator (`POST /api/auth/orchestrator`). */
    val orchestrator: Boolean = false,
    /**
     * Where passkeys can sign in (`POST /api/auth/passkey`): the host they're tied to, which must be
     * the page's or the app's server. Null: not offered (no password sign-in, or an address without a name).
     */
    val passkeyRpId: String? = null,
)

@Serializable
data class LoginRequest(val username: String, val password: String, val app: Boolean = false, val deviceName: String = "")

/**
 * A sign-in: browsers get a cookie, the app gets [token]. With [twoFactorSetupRequired], the server
 * asks everyone with a password to use two-factor and this person hasn't yet: until they set it up
 * (`/api/security/two-factor/setup`), only that, the notice and signing out work.
 */
@Serializable
data class SignedIn(val user: User, val token: String? = null, val twoFactorSetupRequired: Boolean = false)

@Serializable
data class AppCodeRequest(val challenge: String)

@Serializable
data class AppCodeResponse(val code: String)

@Serializable
data class AppTokenRequest(val code: String, val verifier: String, val deviceName: String = "")

@Serializable
data class DeviceStartRequest(val deviceName: String = "")

/** A code sign-in, started: the device shows [userCode] and the address, and asks every [interval] seconds. */
@Serializable
data class DeviceStart(
    /** The device's own secret, to ask with. */
    val deviceCode: String,
    val userCode: String,
    /** Where to type the code: the server's own /link page. */
    val verificationUri: String,
    /** The same page with the code filled in (for a QR code). */
    val verificationUriComplete: String,
    val interval: Int,
    val expiresIn: Int,
)

@Serializable
data class DevicePollRequest(val deviceCode: String)

/**
 * How a code sign-in is going: "pending", "slow_down" (ask less often: every [interval] seconds),
 * "approved" (with the sign-in's [token], as in [SignedIn]), "denied" or "expired".
 */
@Serializable
data class DevicePoll(
    val status: String,
    val interval: Int? = null,
    val user: User? = null,
    val token: String? = null,
    val twoFactorSetupRequired: Boolean = false,
    val message: String? = null,
)

/** The sign-in waiting under a code, as the person approving it sees it. */
@Serializable
data class DeviceRequest(val userCode: String, val deviceName: String, val expiresIn: Int)

@Serializable
data class DeviceDecision(val userCode: String, val allow: Boolean)

/** A sign-in ticket from SuperAwesomeMagicalOrchestrator on the same device, handed to this server. */
@Serializable
data class OrchestratorSignIn(val ticket: String, val deviceName: String = "")

@Serializable
data class Me(
    val user: User,
    val session: SessionInfo,
    /** Show the first-run notice ([Notices.DISCLAIMER]); "Got it" is `POST /api/security/disclaimer`. */
    val showDisclaimer: Boolean = false,
    /** As in [SignedIn.twoFactorSetupRequired]. */
    val twoFactorSetupRequired: Boolean = false,
    /** Their own key ([OwnKeyStatus]): OFF for everyone who hasn't turned it on. */
    val ownKey: OwnKeyState = OwnKeyState.OFF,
    /** This sign-in doesn't have their key yet: sealed areas show [OwnKeyText.LOCKED] (GET /api/keys for more). */
    val locked: Boolean = false,
    /** Offer "Lock my data with my own key" (after the first-run notice): eligible, off, and not offered yet (`POST /api/keys/offer` to put it away). */
    val offerOwnKey: Boolean = false,
)

@Serializable
data class ErrorBody(
    val error: String,
    /** What kind of refusal, where the apps act on it: "locked" (this sign-in doesn't have the person's own key yet), "locked_share" (shared data locked with its owner's own key), "standby" (a standby server: make the change on [main]). */
    val code: String? = null,
    /** With code "standby": the main's address, where changes go (High availability). */
    val main: String? = null,
    /** With code "standby": the term this server knows of (the apps keep the highest). */
    val term: Long? = null,
)
