package com.health.server.security

import com.health.api.ApiJson
import com.health.api.ErrorBody
import com.health.api.HttpsOnly
import com.health.api.PlainHttpStatus
import com.health.server.ServerConfig
import com.health.server.ServerSettings
import com.health.server.Services
import com.health.server.auth.clientAddress
import com.health.server.auth.onHttps
import com.health.server.db.Database
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory

/**
 * Health data only travels encrypted. With [ServerSettings.httpsOnly] [HttpsOnly.ON], a request
 * that didn't come over HTTPS (directly, through a trusted proxy's X-Forwarded-Proto, or at the
 * server's https public address) is sent to the https address if it only reads a page (GET, HEAD),
 * and refused otherwise, before anything else looks at it (so a password or a token sent in the
 * clear is never taken). Every server starts at [HttpsOnly.WARN]: plain HTTP is answered as before
 * and noted ([PlainHttpLog]: Admin › Server, the log once a day, and sign-ins over it are marked in
 * the person's history), so an upgrade behind a proxy the server wasn't told to trust locks nobody
 * out; Admin only turns it on from a request that reached the server over HTTPS. HSTS (App.kt) is
 * sent only on HTTPS answers, in every mode.
 *
 * Plain HTTP is always taken, and never noted, from:
 * - this machine itself, with no proxy in between (a health check, an SSH tunnel, development);
 * - `/api/health` (container health checks; it says only the version);
 * - anywhere, with [ServerConfig.allowHttp] (`SAMH_ALLOW_HTTP`): development and tests only, with a warning at start.
 *
 * And, with it on, from home-network addresses where the admin chose [ServerSettings.plainHttpOnHomeNetwork], knowing the risk.
 */
object Transport {
    enum class Verdict { OK, REDIRECT, REFUSE }

    /** Said when plain HTTP is refused. */
    const val REFUSED = "This server only takes HTTPS. Use its https:// address (ask your server's admin if you don't know it)."

    /** Said when Admin is asked to turn HTTPS-only on from a page that came over plain HTTP. */
    const val WOULD_LOCK_OUT =
        "This page reached the server over plain HTTP, so turning this on would lock you out. Set SAMH_PUBLIC_URL and SAMH_TRUST_PROXY first (see README)"

    /** What the admin is told before turning [ServerSettings.plainHttpOnHomeNetwork] on. */
    const val HOME_NETWORK_RISK =
        "Plain HTTP isn't encrypted: anyone else on the network (or anything that's been let onto it) can read passwords, " +
            "sign-in tokens and health data on their way, and change them. In a container, every visitor can look like a home-network " +
            "address. Use it only to get started, or for a device that can't do HTTPS, on a network you trust."

    /** What HTTPS-only (on) would do with this request. */
    fun decide(
        secure: Boolean,
        method: HttpMethod,
        path: String,
        allowHttp: Boolean,
        fromThisMachine: Boolean,
        homeNetworkAllowed: Boolean,
        fromHomeNetwork: Boolean,
    ): Verdict = when {
        exempt(secure, path, allowHttp, fromThisMachine) -> Verdict.OK
        homeNetworkAllowed && fromHomeNetwork -> Verdict.OK
        method == HttpMethod.Get || method == HttpMethod.Head -> Verdict.REDIRECT
        else -> Verdict.REFUSE
    }

    /** HTTPS, or plain HTTP that never crossed a network (or development): never refused, never noted. */
    fun exempt(secure: Boolean, path: String, allowHttp: Boolean, fromThisMachine: Boolean) =
        secure || allowHttp || fromThisMachine || path == "/api/health"

    /** A request from this machine itself, with no proxy's headers (a proxy here may be passing on anyone's). */
    fun fromThisMachine(direct: String, headers: Headers, config: ServerConfig): Boolean {
        val forwarded = PROXY_HEADERS.any { headers[it] != null } || config.clientIpHeader?.let { headers[it] != null } == true
        return !forwarded && isLoopback(direct)
    }

    fun isLoopback(address: String): Boolean {
        val a = address.trim().removePrefix("[").removeSuffix("]").lowercase()
        return a == "localhost" || a.startsWith("127.") || a == "::1" || a == "0:0:0:0:0:0:0:1" || a.startsWith("::ffff:127.")
    }

    /**
     * Whether [address] is on a home network: private IPv4 (10/8, 172.16/12, 192.168/16), shared
     * address space (100.64/10, as Tailscale uses), link-local, IPv6 unique-local, or this machine.
     * Only addresses written as numbers: a name is never looked up.
     */
    fun isHomeNetwork(address: String): Boolean {
        val a = address.trim().removePrefix("[").removeSuffix("]").lowercase().removePrefix("::ffff:")
        if (isLoopback(a)) return true
        val v4 = a.split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull() ?: return false }
        if (v4 != null) {
            if (v4.any { it !in 0..255 }) return false
            val (x, y) = v4
            return x == 10 || (x == 172 && y in 16..31) || (x == 192 && y == 168) || (x == 100 && y in 64..127) || (x == 169 && y == 254)
        }
        if (':' !in a || a.any { !(it.isDigit() || it in 'a'..'f' || it == ':' || it == '%' || it == '.') }) return false
        val first = a.substringBefore(':').ifEmpty { "0" }.toIntOrNull(16) ?: return false
        return (first and 0xfe00) == 0xfc00 || (first and 0xffc0) == 0xfe80
    }

    /** Where a page read over plain HTTP is sent: the https public address, else this host over https. */
    fun redirectTarget(publicUrl: String, host: String, uri: String): String {
        val public = publicUrl.trim().trimEnd('/').toHttpUrlOrNull()?.takeIf { it.isHttps }
        val path = uri.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
        if (public != null) return public.toString().trimEnd('/') + path
        val bare = host.substringBefore(':').ifBlank { "localhost" }
        return "https://$bare$path"
    }

    /** `SAMH_HTTPS_ONLY`: off, warn or on (true/false read as on/off). */
    fun modeOf(text: String?): HttpsOnly? = when (text?.trim()?.lowercase()) {
        "off", "false", "0", "no" -> HttpsOnly.OFF
        "warn" -> HttpsOnly.WARN
        "on", "true", "1", "yes" -> HttpsOnly.ON
        else -> null
    }

    private val PROXY_HEADERS = listOf("X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host", "Forwarded", "X-Real-IP")

    private val log = LoggerFactory.getLogger("samh.transport")

    /** Said once at start, in the server's log. */
    fun startupWarnings(config: ServerConfig, settings: ServerSettings) {
        if (config.allowHttp) {
            log.warn("SAMH_ALLOW_HTTP is on: plain HTTP is taken from anywhere. That's for development and tests only; never run a server people use like this.")
        }
        if (settings.httpsOnly == HttpsOnly.ON && settings.plainHttpOnHomeNetwork) {
            log.warn("Plain HTTP is taken from home-network addresses (Admin › Server). {}", HOME_NETWORK_RISK)
        }
        val public = settings.publicUrl.toHttpUrlOrNull()
        if (!config.allowHttp && public?.isHttps != true && !config.trustProxy) {
            when (settings.httpsOnly) {
                HttpsOnly.ON -> log.warn("HTTPS only is on, but neither SAMH_PUBLIC_URL (https://…) nor SAMH_TRUST_PROXY is set: behind a reverse proxy, every request looks like plain HTTP and is refused.")
                else -> log.info("Plain HTTP is answered for now (HTTPS only: ${settings.httpsOnly.name.lowercase()}). Behind an HTTPS reverse proxy, set SAMH_PUBLIC_URL (https://…) and SAMH_TRUST_PROXY=true, then turn HTTPS only on in Admin › Server.")
            }
        }
    }
}

/** Set on a request that came over plain HTTP across a network (not this machine itself, not development). */
val PlainHttpKey = AttributeKey<Boolean>("samh.plainHttp")

/** Whether [this] request came over plain HTTP across a network: sign-ins made so are marked in the history. */
val ApplicationCall.overPlainHttp: Boolean get() = attributes.getOrNull(PlainHttpKey) == true

/**
 * When plain HTTP last reached the server from the network, kept in `settings` (`transport.plainHttp`),
 * written at most once a minute, and said in the log at most once a day while HTTPS only is "warn".
 */
class PlainHttpLog(private val db: Database, private val clock: () -> Long = System::currentTimeMillis) {
    @Serializable
    data class Seen(val watchingSince: Long, val lastAt: Long? = null, val fromHomeNetwork: Boolean = false, val loggedAt: Long? = null)

    @Volatile private var cached: Seen? = null

    @Volatile private var savedAt = 0L

    private val log = LoggerFactory.getLogger("samh.transport")

    suspend fun state(): Seen = cached ?: load().also { cached = it }

    private suspend fun load(): Seen {
        val saved = db.tx { one("SELECT value FROM settings WHERE key = ?", KEY) { it.string("value") } }
            ?.let { runCatching { ApiJson.decodeFromString(Seen.serializer(), it) }.getOrNull() }
        return saved ?: Seen(watchingSince = clock()).also { save(it) }
    }

    private suspend fun save(seen: Seen) {
        savedAt = clock()
        db.tx { update("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)", KEY, ApiJson.encodeToString(Seen.serializer(), seen)) }
    }

    /** Plain HTTP reached the server from the network; [logIt]: say so in the log (once a day). */
    suspend fun seen(fromHomeNetwork: Boolean, logIt: Boolean) {
        val now = clock()
        val before = state()
        val sayIt = logIt && (before.loggedAt == null || now - before.loggedAt >= DAY_MS)
        val next = before.copy(lastAt = now, fromHomeNetwork = fromHomeNetwork, loggedAt = if (sayIt) now else before.loggedAt)
        cached = next
        if (sayIt) {
            log.warn(
                "Some requests reached this server over plain HTTP (from {} address). Behind an HTTPS reverse proxy, set SAMH_PUBLIC_URL and SAMH_TRUST_PROXY=true; then HTTPS only can be turned on in Admin › Server.",
                if (fromHomeNetwork) "a home-network" else "an outside",
            )
        }
        if (sayIt || now - savedAt >= SAVE_EVERY_MS || before.lastAt == null || before.fromHomeNetwork != fromHomeNetwork) save(next)
    }

    suspend fun status(): PlainHttpStatus {
        val seen = state()
        val now = clock()
        return PlainHttpStatus(
            lastAt = seen.lastAt,
            fromHomeNetwork = seen.fromHomeNetwork,
            watchingSince = seen.watchingSince,
            readyToTurnOn = now - seen.watchingSince >= DAY_MS && (seen.lastAt == null || now - seen.lastAt >= DAY_MS),
        )
    }

    companion object {
        const val KEY = "transport.plainHttp"
        private const val DAY_MS = 86_400_000L
        private const val SAVE_EVERY_MS = 60_000L
    }
}

/** Installs [Transport]'s gate in front of everything else. */
fun Application.httpsOnly(services: Services) {
    intercept(ApplicationCallPipeline.Plugins) {
        val call = call
        val settings = services.settings.get()
        val direct = call.request.local.remoteAddress
        val path = call.request.local.uri.substringBefore('?')
        val secure = call.onHttps(services)
        val thisMachine = Transport.fromThisMachine(direct, call.request.headers, services.config)
        if (Transport.exempt(secure, path, services.config.allowHttp, thisMachine)) return@intercept
        call.attributes.put(PlainHttpKey, true)
        val fromHomeNetwork = Transport.isHomeNetwork(clientAddress(direct, call.request.headers, services.config))
        val verdict = Transport.decide(secure, call.request.httpMethod, path, services.config.allowHttp, thisMachine, settings.plainHttpOnHomeNetwork, fromHomeNetwork)
        when (settings.httpsOnly) {
            // Answered as before; what HTTPS only would turn away is noted for Admin › Server (and, warning, in the log once a day).
            HttpsOnly.OFF, HttpsOnly.WARN -> {
                if (verdict != Transport.Verdict.OK) services.transport.seen(fromHomeNetwork, logIt = settings.httpsOnly == HttpsOnly.WARN)
                return@intercept
            }
            HttpsOnly.ON -> when (verdict) {
                Transport.Verdict.OK -> return@intercept
                Transport.Verdict.REDIRECT -> call.respondRedirect(Transport.redirectTarget(settings.publicUrl, call.request.origin.serverHost, call.request.uri), permanent = true)
                Transport.Verdict.REFUSE -> call.respond(HttpStatusCode.Forbidden, ErrorBody(Transport.REFUSED))
            }
        }
        finish()
    }
}
