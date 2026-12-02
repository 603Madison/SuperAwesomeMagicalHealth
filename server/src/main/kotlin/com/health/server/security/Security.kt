package com.health.server.security

import com.health.api.AccessKind
import com.health.api.DisclaimerStatus
import com.health.api.IdleSettings
import com.health.api.IdleSignOut
import com.health.api.Notices
import com.health.api.RecordProvider
import com.health.api.SecurityOverview
import com.health.api.SessionInfo
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.User
import com.health.server.Services
import com.health.server.auth.SessionStore
import com.health.server.auth.clientAddress
import com.health.server.auth.deviceName
import com.health.server.auth.resolvedPrincipal
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory

/** Where [this] request came from, for the access history. */
fun ApplicationCall.where(services: Services): Where =
    Where(ip = clientAddress(request.local.remoteAddress, request.headers, services.config), device = deviceLabel(this))

/** A rough device from the User-Agent: "Firefox on Windows", "The Android app" (never anything finer). */
fun deviceLabel(call: ApplicationCall): String {
    val agent = call.request.header(HttpHeaders.UserAgent).orEmpty()
    return when {
        agent.isBlank() -> "Unknown device"
        agent.contains("okhttp", ignoreCase = true) || agent.contains("Dalvik", ignoreCase = true) -> "The Android app"
        "Mozilla/" in agent -> deviceName(call)
        else -> agent.substringBefore('/').substringBefore(' ').take(40).ifBlank { "Unknown device" }
    }
}

/**
 * Sign-ins as the person's security settings make them (automatic sign-out, two-factor first where
 * the server asks for it, where and how each signed in), the first-run notice, and the scheduler's
 * part: trimming the access history and noting medical records brought up to date in the background.
 */
class SecurityService(private val services: Services) {
    private val log = LoggerFactory.getLogger("samh.security")
    private val settings get() = services.userSettings
    private val access get() = services.access

    @Serializable
    data class Acknowledged(val version: Int, val at: Long)

    // ---- Automatic sign-out ----

    suspend fun idleChoice(userId: String): IdleSignOut = settings.get(userId, IDLE_KEY, IdleSignOut.serializer()) ?: IdleSignOut.DEFAULT

    suspend fun idle(userId: String): IdleSettings {
        val max = services.settings.get().maxIdleSignOut?.takeIf { it != IdleSignOut.OFF }
        val choice = idleChoice(userId)
        return IdleSettings(
            choice = choice,
            effectiveMinutes = effectiveMinutes(choice, max),
            adminMaximum = max,
            choices = IdleSignOut.entries.filter { choice -> max == null || choice.minutes?.let { it <= max.minutes!! } == true },
        )
    }

    suspend fun setIdle(userId: String, choice: IdleSignOut): IdleSettings {
        settings.put(userId, IDLE_KEY, choice, IdleSignOut.serializer())
        applyIdle(userId)
        return idle(userId)
    }

    /** The person's browsers follow their automatic sign-out (after they change it, or the admin's maximum changes). */
    suspend fun applyIdle(userId: String) = services.sessions.setIdle(userId, idle(userId).effectiveMinutes?.let { it * 60_000L })

    suspend fun applyIdleToAll() = services.users.list().forEach { applyIdle(it.id) }

    // ---- Signing in ----

    /**
     * A new sign-in for [user] on [kind] (a browser or the app), made only once every step is done:
     * with their automatic sign-out, two-factor first where the server asks for it, and where and
     * how it signed in (sealed on the session, and in their access history).
     */
    suspend fun startSession(user: User, kind: SessionKind, name: String, call: ApplicationCall, method: SignInMethod, detail: String? = null): Pair<String, Boolean> {
        val where = call.where(services)
        val idleMs = if (kind == SessionKind.WEB) idle(user.id).effectiveMinutes?.let { it * 60_000L } else null
        // Two-factor first where the server asks everyone, or where their reset turned a lost one off.
        val setupFirst = method in PASSWORD_METHODS && com.health.server.auth.twoFactorDue(services, user)
        val token = services.sessions.create(user.id, kind, name, idleMs = idleMs, needsTwoFactor = setupFirst, meta = SessionStore.Meta(where.ip, method))
        services.users.touchLogin(user.id)
        val session = SessionInfo(SessionStore.idOf(token), kind, name.take(120), 0, 0, 0)
        val newDevice = rememberDevice(user.id, name)
        // Over plain HTTP across a network, the password or token travelled unencrypted: worth a look.
        val plain = call.overPlainHttp
        val what = signInText(kind, method) + detail?.let { " ($it)" }.orEmpty() + if (plain) ", over plain HTTP (not encrypted)" else ""
        access.record(user.id, AccessKind.SIGN_IN, what, where, method, session, newDevice = newDevice, attention = method == SignInMethod.RECOVERY_CODE || plain)
        return token to setupFirst
    }

    /** Whether [device] is new for this account (remembered from now on). The very first sign-in isn't "new". */
    private suspend fun rememberDevice(userId: String, device: String): Boolean {
        val serializer = ListSerializer(String.serializer())
        val known = settings.get(userId, DEVICES_KEY, serializer).orEmpty()
        if (device in known) return false
        settings.put(userId, DEVICES_KEY, (known + device).takeLast(MAX_DEVICES), serializer)
        return known.isNotEmpty()
    }

    /** A sign-in ended: [why] in plain words ("You signed out"). */
    suspend fun ended(userId: String, session: SessionInfo, why: String, where: Where? = null, attention: Boolean = false) {
        val kind = if (session.kind == SessionKind.WEB || session.kind == SessionKind.APP) AccessKind.SIGN_OUT else AccessKind.OTHER
        access.record(userId, kind, why, where, session = session, attention = attention)
    }

    /** A browser signed out by the server for not being used (told by [SessionStore.onIdle]). */
    suspend fun idled(user: User, session: SessionInfo) {
        val label = idleChoice(user.id).takeIf { it != IdleSignOut.OFF }?.label?.lowercase() ?: "a while"
        runCatching { access.record(user.id, AccessKind.SIGN_OUT, "Signed out after $label of not being used", session = session) }
    }

    // ---- The first-run notice ----

    suspend fun disclaimer(userId: String): DisclaimerStatus {
        val seen = settings.get(userId, NOTICE_KEY, Acknowledged.serializer())
        return DisclaimerStatus(acknowledgedAt = seen?.at, show = (seen?.version ?: 0) < Notices.DISCLAIMER_VERSION)
    }

    suspend fun acknowledgeDisclaimer(userId: String): DisclaimerStatus {
        settings.put(userId, NOTICE_KEY, Acknowledged(Notices.DISCLAIMER_VERSION, services.clock()), Acknowledged.serializer())
        return disclaimer(userId)
    }

    suspend fun overview(user: User): SecurityOverview = SecurityOverview(
        twoFactor = services.twoFactor.status(user, services.settings.get().requireTwoFactor),
        idle = idle(user.id),
        disclaimer = disclaimer(user.id),
        passwordSetByAdminAt = user.passwordSetByAdminAt,
        historyKeptDays = AccessLog.KEEP_DAYS,
        passwordResetAt = user.passwordResetAt,
        resetPending = services.resets.pending(user.id),
    )

    // ---- Recording what calls did ----

    /**
     * After a request is answered: medical records brought up to date or connected (records/ is
     * left as it is; its routes are recognised here by their paths).
     */
    suspend fun afterCall(call: ApplicationCall, ok: Boolean) {
        if (!ok || call.request.httpMethod != HttpMethod.Post) return
        val path = call.request.path()
        val sync = RECORDS_SYNC.matchEntire(path)
        val connect = path == "/api/records/confirm"
        if (sync == null && !connect) return
        val principal = call.resolvedPrincipal() ?: return
        try {
            val userId = principal.user.id
            if (connect) {
                access.record(userId, AccessKind.RECORDS_SYNCED, "Connected medical records", call.where(services), session = principal.session)
            } else {
                val id = sync!!.groupValues[2]
                val what = recordsText(providerOf(id)) ?: "Your ${sync.groupValues[1]} were brought up to date"
                access.daily(userId, "records:$id", AccessKind.RECORDS_SYNCED, what, call.where(services), session = principal.session)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Couldn't note a medical records sync in the access history: {}", e.message)
        }
    }

    // ---- The scheduler's part ----

    @Volatile private var lastTrim = 0L

    @Volatile private var lastRecordsScan: Long? = null

    /** Each minute (the scheduler): hourly, the background records syncs; daily, the history trimmed and old sign-ins removed. */
    suspend fun tick(now: Long) {
        if (now - lastTrim > TRIM_EVERY_MS) {
            lastTrim = now
            val trimmed = access.trim(now)
            services.sessions.purgeExpired()
            if (trimmed > 0) log.info("Access history: {} entries older than {} days removed", trimmed, AccessLog.KEEP_DAYS)
        }
        val since = lastRecordsScan ?: (now - RECORDS_SCAN_MS)
        if (now - since >= RECORDS_SCAN_MS) {
            lastRecordsScan = now
            noteRecordSyncs(since, now)
        }
    }

    /** Records connections brought up to date since [since] (the daily round included): one entry a day each. */
    suspend fun noteRecordSyncs(since: Long, now: Long) {
        val synced = try {
            services.db.tx {
                query("SELECT id, user_id, provider FROM record_connections WHERE last_sync_at > ? AND last_sync_at <= ?", since, now) {
                    Triple(it.string("id"), it.string("user_id"), it.stringOrNull("provider"))
                }
            }
        } catch (e: Exception) {
            return
        }
        synced.forEach { (id, userId, provider) ->
            runCatching { access.daily(userId, "records:$id", AccessKind.RECORDS_SYNCED, recordsText(provider) ?: "Medical records were brought up to date", null) }
        }
    }

    private suspend fun providerOf(connectionId: String): String? = runCatching {
        services.db.tx { one("SELECT provider FROM record_connections WHERE id = ?", connectionId) { it.stringOrNull("provider") } }
    }.getOrNull()

    private fun recordsText(provider: String?): String? {
        val name = provider?.let { p -> RecordProvider.entries.firstOrNull { it.name == p }?.label ?: p.lowercase().replaceFirstChar { it.uppercase() } } ?: return null
        return "Medical records from $name were brought up to date"
    }

    companion object {
        const val IDLE_KEY = "security.idle"
        const val NOTICE_KEY = "security.notice"
        const val DEVICES_KEY = "security.devices"
        private const val MAX_DEVICES = 100
        private const val TRIM_EVERY_MS = 6L * 3600 * 1000
        private const val RECORDS_SCAN_MS = 60L * 60 * 1000

        /** Sign-ins made with this server's own password (single sign-on and the orchestrator have their own). */
        val PASSWORD_METHODS = setOf(SignInMethod.PASSWORD, SignInMethod.TWO_FACTOR, SignInMethod.RECOVERY_CODE)

        /** A records (or claims) connection brought up to date by hand: `/api/records/{id}/sync`. */
        private val RECORDS_SYNC = Regex("/api/(records|claims)/([A-Za-z0-9_-]{1,64})/sync")

        /** The person's choice, or the admin's maximum where that's shorter; null: off. */
        fun effectiveMinutes(choice: IdleSignOut, max: IdleSignOut?): Int? {
            val own = choice.minutes
            val limit = max?.minutes
            return when {
                own == null -> limit
                limit == null -> own
                else -> minOf(own, limit)
            }
        }

        fun signInText(kind: SessionKind, method: SignInMethod): String {
            val on = if (kind == SessionKind.APP) "the app" else "a browser"
            return when (method) {
                SignInMethod.PASSWORD -> "Signed in on $on with a password"
                SignInMethod.TWO_FACTOR -> "Signed in on $on with a password and a code"
                SignInMethod.RECOVERY_CODE -> "Signed in on $on with a password and a recovery code"
                SignInMethod.SSO -> "Signed in on $on through single sign-on"
                SignInMethod.ORCHESTRATOR -> "Signed in on $on through SuperAwesomeMagicalOrchestrator"
                SignInMethod.APP_APPROVAL -> "Signed in on the app, approved from a browser"
                SignInMethod.PASSKEY -> "Signed in on $on with a passkey"
            }
        }
    }
}
