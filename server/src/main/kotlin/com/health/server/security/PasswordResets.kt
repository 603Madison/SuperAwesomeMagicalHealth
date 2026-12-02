package com.health.server.security

import com.health.api.AccessKind
import com.health.api.DataPath
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.PasswordResetLink
import com.health.api.PasswordResetPending
import com.health.api.PasswordResetStart
import com.health.api.PasswordResetState
import com.health.api.PasswordResetStatus
import com.health.api.PasswordResets
import com.health.api.Profile
import com.health.api.ResetCheck
import com.health.api.ResetDone
import com.health.api.ResetRequest
import com.health.api.ResetToken
import com.health.api.SignInMethod
import com.health.api.User
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.UserStore
import com.health.server.auth.publicBase
import com.health.server.auth.requireAdmin
import com.health.server.db.Row
import com.health.server.platform.FeatureHooks
import com.health.server.util.Days
import com.health.server.util.Random
import com.health.server.util.hex
import com.health.server.util.sha256
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

private val log = LoggerFactory.getLogger("samh.reset")

/**
 * Password resets for local (password) accounts. Admins manage accounts and never read anyone's
 * data, so an admin can't choose someone's password or turn their two-factor off: they start a
 * reset, which makes a single-use link (a random 256-bit token, kept only as a hash, for
 * [PasswordResets.HOURS] hours; a new one replaces the one before), emailed to the person where
 * mail is set up and they've given an address, and shown to the admin once to pass on in person.
 * The person chooses their new password at `/reset`, with a current two-factor code or recovery
 * code where two-factor is on, unless the admin said they've lost it too: then it's turned off with
 * the reset and set up again before anything else at the next sign-in. Finishing signs out every
 * sign-in. Both ends are in the person's access history, and Today says so ([now]).
 *
 * Accounts that sign in through single sign-on reset their password there. The break-glass admin's
 * password can also be reset on the server's command line (`samh-server reset-admin-password`):
 * whoever can run that owns the box, which is the trust boundary.
 */
class PasswordResetService(private val services: Services) : FeatureHooks {
    override val module: Module? = null
    override val ownOnly: Boolean get() = true

    private class Saved(
        val userId: String,
        val tokenHash: String,
        val lostTwoFactor: Boolean,
        val emailed: Boolean,
        val createdAt: Long,
        val expiresAt: Long,
        val completedAt: Long?,
    ) {
        fun state(now: Long) = when {
            completedAt != null -> PasswordResetState.COMPLETED
            now >= expiresAt -> PasswordResetState.EXPIRED
            else -> PasswordResetState.STARTED
        }

        fun status(now: Long) = PasswordResetStatus(state(now), createdAt, expiresAt, completedAt, lostTwoFactor, emailed)
    }

    private fun saved(row: Row) = Saved(
        row.string("user_id"), row.string("token_hash"), row.bool("lost_two_factor"), row.bool("emailed"),
        row.long("created_at"), row.long("expires_at"), row.longOrNull("completed_at"),
    )

    private suspend fun savedFor(userId: String): Saved? =
        services.db.tx { one("SELECT * FROM password_resets WHERE user_id = ?", userId, map = ::saved) }

    /** Where [userId]'s latest reset stands (Admin › People), or null if an admin never started one. */
    suspend fun status(userId: String): PasswordResetStatus? = savedFor(userId)?.status(services.clock())

    /** Everyone's, for Admin › People. */
    suspend fun statuses(): Map<String, PasswordResetStatus> {
        val now = services.clock()
        return services.db.tx { query("SELECT * FROM password_resets", map = ::saved) }.associate { it.userId to it.status(now) }
    }

    /** A reset started for the person that can still be used (their own Security, and Today). */
    suspend fun pending(userId: String): PasswordResetPending? =
        savedFor(userId)?.takeIf { it.state(services.clock()) == PasswordResetState.STARTED }?.let { PasswordResetPending(it.createdAt, it.expiresAt, it.emailed) }

    /** Admin › People's list: each account with where its latest reset stands. */
    suspend fun withStatus(users: List<User>): List<User> {
        val all = statuses()
        return users.map { u -> all[u.id]?.let { u.copy(reset = it) } ?: u }
    }

    /**
     * An admin starts a reset for [user] (see the class): the link, for the admin to pass on. [base]:
     * this server's public address. Replaces any reset started before (its link stops working).
     */
    suspend fun start(admin: User, user: User, request: PasswordResetStart, base: String): PasswordResetLink {
        if (user.oidc && !user.hasPassword) {
            throw ApiError.badRequest("${user.username} signs in through single sign-on: their password is reset there, not here")
        }
        if (user.disabled) throw ApiError.badRequest("${user.username}'s account is turned off. Turn it on first.")
        val token = Random.token(TOKEN_BYTES)
        val now = services.clock()
        val expiresAt = now + PasswordResets.HOURS * HOUR_MS
        // Only where two-factor is on: there's nothing to lose otherwise.
        val lostTwoFactor = request.lostTwoFactor && user.twoFactor
        services.db.tx {
            update(
                """INSERT OR REPLACE INTO password_resets (user_id, token_hash, lost_two_factor, emailed, created_at, expires_at, completed_at)
                   VALUES (?, ?, ?, 0, ?, ?, NULL)""",
                user.id, hash(token), lostTwoFactor, now, expiresAt,
            )
        }
        val url = "${base.trimEnd('/')}${PasswordResets.PAGE}#$token"
        val emailed = email(user, url)
        if (emailed) services.db.tx { update("UPDATE password_resets SET emailed = 1 WHERE user_id = ?", user.id) }
        log.info("{} started a password reset for {}{}", admin.username, user.username, if (lostTwoFactor) " (they've lost their two-factor too)" else "")
        services.access.record(
            user.id, AccessKind.PASSWORD_CHANGED,
            "An admin started a password reset" + (if (lostTwoFactor) ", saying you'd lost your two-factor too" else "") +
                ". The link works once, for ${PasswordResets.HOURS} hours" + (if (emailed) ", and was emailed to you" else "") +
                ". Your password stays as it is unless it's used.",
            attention = true,
        )
        return PasswordResetLink(url, expiresAt, emailed, lostTwoFactor, user)
    }

    /** Emails [url] to [user], where mail is set up, they've given an address and haven't paused email. Never fails the reset. */
    private suspend fun email(user: User, url: String): Boolean {
        val settings = services.settings.get()
        if (!settings.smtp.ready) return false
        val to = services.profiles.get(user.id).digest.email?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (!services.privacy.allows(user.id, DataPath.EMAIL)) return false
        val (subject, text, html) = emailContent(settings.serverName, user.displayName, url)
        return try {
            services.platform.mailer.send(to, subject, text, html)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never the link, never the address.
            log.warn("The reset email for {} couldn't be sent: {}", user.username, e.javaClass.simpleName)
            false
        }
    }

    /** The reset [token] is for, if it can still be used; otherwise 410 with what to do. */
    private suspend fun usable(token: String): Pair<Saved, User> {
        val trimmed = token.trim()
        if (trimmed.isEmpty() || trimmed.length > 200) throw gone()
        val saved = services.db.tx { one("SELECT * FROM password_resets WHERE token_hash = ?", hash(trimmed), map = ::saved) } ?: throw gone()
        if (saved.state(services.clock()) != PasswordResetState.STARTED) throw gone()
        val user = services.users.byId(saved.userId) ?: throw gone()
        if (user.disabled) throw ApiError.forbidden("This account is turned off")
        if (user.oidc && !user.hasPassword) throw gone()
        return saved to user
    }

    /** What the reset page shows before anything's typed. */
    suspend fun check(token: String): ResetCheck {
        val (saved, user) = usable(token)
        return ResetCheck(user.username, user.displayName, saved.expiresAt, needsCode = user.twoFactor && !saved.lostTwoFactor, lostTwoFactor = saved.lostTwoFactor)
    }

    /**
     * The person finishes the reset: their new password (and a code where two-factor stays on). Used
     * once; every sign-in is signed out; it's in their history, and they're told when they next sign in.
     */
    suspend fun complete(call: ApplicationCall, request: ResetRequest): ResetDone {
        val (saved, user) = usable(request.token)
        UserStore.validPassword(request.password)
        val codeNeeded = user.twoFactor && !saved.lostTwoFactor
        var method: SignInMethod? = null
        if (codeNeeded) {
            val code = request.code?.trim().orEmpty()
            if (code.isEmpty()) throw ApiError.badRequest(CODE_NEEDED)
            method = call.checkingCode(services, user.id) { services.twoFactor.verify(user.id, code) ?: throw ApiError.badRequest(WRONG_CODE) }
        }
        // Used once: of two requests at the same moment, only one gets past this.
        val claimed = services.db.tx {
            update(
                "UPDATE password_resets SET completed_at = ? WHERE user_id = ? AND token_hash = ? AND completed_at IS NULL AND expires_at > ?",
                services.clock(), user.id, saved.tokenHash, services.clock(),
            )
        }
        if (claimed != 1) throw gone()
        services.users.setPassword(user.id, request.password, reset = true)
        val lost = saved.lostTwoFactor
        if (lost) {
            services.twoFactor.clear(user.id)
            services.users.setTwoFactorDue(user.id, true)
        }
        services.sessions.revokeAll(user.id)
        log.info("{} reset their password with the link an admin started{}", user.username, if (lost) ", and will set up two-factor again" else "")
        val left = if (method == SignInMethod.RECOVERY_CODE) services.twoFactor.recoveryLeft(user.id) else null
        services.access.record(
            user.id, AccessKind.PASSWORD_CHANGED,
            "Your password was reset with the link an admin started" +
                (if (method == SignInMethod.RECOVERY_CODE) ", using a recovery code ($left left)" else "") +
                (if (lost) ", and two-factor sign-in turned off to set up again" else "") +
                ". That signed you out everywhere.",
            call.where(services), method, attention = true,
        )
        return ResetDone(user.username, twoFactorSetupNext = lost)
    }

    // ---- Today: the person's own Right now ----

    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        val zone = Days.zoneOf(profile.timezone)
        val saved = savedFor(userId)
        val items = mutableListOf<NowItem>()
        if (saved != null && saved.state(at) == PasswordResetState.STARTED) {
            items += NowItem(
                id = "reset:${saved.createdAt}", kind = NowKind.ACCOUNT, title = STARTED_TITLE,
                detail = "If you didn't ask for one, tell them. The link works until ${TIME.format(Instant.ofEpochMilli(saved.expiresAt).atZone(zone))}.",
                action = NowAction("Look", NowAction.SECURITY_OPEN), priority = PRIORITY, at = saved.createdAt,
            )
        }
        val resetAt = services.users.byId(userId)?.passwordResetAt
        if (resetAt != null && at - resetAt in 0 until DONE_SHOWN_MS) {
            items += NowItem(
                id = "reset-done:$resetAt", kind = NowKind.ACCOUNT, title = doneTitle(resetAt, zone),
                detail = "With the link an admin started. If that wasn't you, tell them.",
                action = NowAction("Look", NowAction.SECURITY_OPEN), priority = PRIORITY - 10, at = resetAt,
            )
        }
        return items
    }

    companion object {
        /** 256 bits. */
        const val TOKEN_BYTES = 32
        private const val HOUR_MS = 3_600_000L
        /** Today says the password was reset for this long after. */
        const val DONE_SHOWN_MS = 7L * 24 * HOUR_MS
        /** Above gentle nudges, below anything about health now. */
        const val PRIORITY = 55
        const val STARTED_TITLE = "An admin started a password reset for you"
        const val CODE_NEEDED = "Enter a code from your authenticator app, or a recovery code, as well."
        const val GONE = "This reset link has run out or was already used. Ask your admin for a new one."

        private val TIME = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.ENGLISH)
        private val DAY = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)

        fun doneTitle(at: Long, zone: java.time.ZoneId) = "Your password was reset on ${DAY.format(Instant.ofEpochMilli(at).atZone(zone))}"

        /** How a token is kept: never the token itself. */
        fun hash(token: String): String = sha256("samh-reset:$token").hex()

        private fun gone() = ApiError(HttpStatusCode.Gone, GONE)

        private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        /** The email: what happened, the link, and what to do if they didn't ask. Nothing about their health. */
        fun emailContent(serverName: String, name: String, url: String): Triple<String, String, String> {
            val subject = "Choose a new password for $serverName"
            val text = """
                |Hi $name,
                |
                |An admin on $serverName started a password reset for you. To choose a new password, open this link within ${PasswordResets.HOURS} hours. It works once:
                |
                |$url
                |
                |If two-factor sign-in is on, you'll need a code from your authenticator app or a recovery code too.
                |
                |If you didn't ask for this, tell your admin. Your password stays as it is unless the link is used.
                |""".trimMargin()
            val html = """
                |<p>Hi ${escape(name)},</p>
                |<p>An admin on ${escape(serverName)} started a password reset for you. To choose a new password, open this link within ${PasswordResets.HOURS} hours. It works once:</p>
                |<p><a href="${escape(url)}">Choose a new password</a></p>
                |<p>If two-factor sign-in is on, you'll need a code from your authenticator app or a recovery code too.</p>
                |<p>If you didn't ask for this, tell your admin. Your password stays as it is unless the link is used.</p>
                |""".trimMargin()
            return Triple(subject, text, html)
        }
    }
}

/** Starting a reset (admins) and finishing one (the person, signed out, with the link's token). */
fun Route.passwordResetRoutes(services: Services) {
    post("/api/admin/users/{id}/reset") {
        val admin = call.requireAdmin(services)
        val user = services.users.byId(call.parameters["id"].orEmpty()) ?: throw ApiError.notFound("No such user")
        val request = runCatching { call.receive<PasswordResetStart>() }.getOrDefault(PasswordResetStart())
        call.respond(services.resets.start(admin, user, request, publicBase(services, call)).let { it.copy(user = it.user.copy(reset = services.resets.status(user.id))) })
    }
    // Admins can't choose anyone's password any more: the old route says what to do instead.
    post("/api/admin/users/{id}/password") {
        call.requireAdmin(services)
        throw ApiError(HttpStatusCode.Gone, SET_PASSWORD_GONE)
    }
    post("/api/auth/reset/check") { call.respond(services.resets.check(call.receive<ResetToken>().token)) }
    post("/api/auth/reset") { call.respond(services.resets.complete(call, call.receive<ResetRequest>())) }
}

/** Said by the old "set a password" route. */
const val SET_PASSWORD_GONE =
    "Admins can't set someone's password any more. Start a password reset instead: they choose their own new password with the link."
