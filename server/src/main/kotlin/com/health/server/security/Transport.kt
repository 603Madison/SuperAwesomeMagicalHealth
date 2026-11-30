package com.health.server.security

import com.health.api.ErrorBody
import com.health.server.ServerConfig
import com.health.server.ServerSettings
import com.health.server.Services
import com.health.server.auth.clientAddress
import com.health.server.auth.onHttps
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory

/**
 * Health data only travels encrypted: a request that didn't come over HTTPS (directly, through a
 * trusted proxy's X-Forwarded-Proto, or at the server's https public address) is sent to the https
 * address if it only reads a page (GET, HEAD), and refused otherwise, before anything else looks at
 * it (so a password or a token sent in the clear is never taken). HSTS (App.kt) then keeps browsers
 * on HTTPS for a year.
 *
 * Plain HTTP is still taken from:
 * - this machine itself, with no proxy in between (a health check, an SSH tunnel, development);
 * - `/api/health` (container health checks; it says only the version);
 * - anywhere, with [ServerConfig.allowHttp] (`SAMH_ALLOW_HTTP`): development and tests only, with a warning at start;
 * - home-network addresses, where the admin chose [ServerSettings.plainHttpOnHomeNetwork] (Admin › Server), knowing the risk.
 */
object Transport {
    enum class Verdict { OK, REDIRECT, REFUSE }

    /** Said when plain HTTP is refused. */
    const val REFUSED = "This server only takes HTTPS. Use its https:// address (ask your server's admin if you don't know it)."

    /** What the admin is told before turning [ServerSettings.plainHttpOnHomeNetwork] on. */
    const val HOME_NETWORK_RISK =
        "Plain HTTP isn't encrypted: anyone else on the network (or anything that's been let onto it) can read passwords, " +
            "sign-in tokens and health data on their way, and change them. In a container, every visitor can look like a home-network " +
            "address. Use it only to get started, or for a device that can't do HTTPS, on a network you trust."

    fun decide(
        secure: Boolean,
        method: HttpMethod,
        path: String,
        allowHttp: Boolean,
        fromThisMachine: Boolean,
        homeNetworkAllowed: Boolean,
        fromHomeNetwork: Boolean,
    ): Verdict = when {
        secure || allowHttp || fromThisMachine || path == "/api/health" -> Verdict.OK
        homeNetworkAllowed && fromHomeNetwork -> Verdict.OK
        method == HttpMethod.Get || method == HttpMethod.Head -> Verdict.REDIRECT
        else -> Verdict.REFUSE
    }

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

    private val PROXY_HEADERS = listOf("X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host", "Forwarded", "X-Real-IP")

    private val log = LoggerFactory.getLogger("samh.transport")

    /** Said once at start, in the server's log, when plain HTTP is taken. */
    fun startupWarnings(config: ServerConfig, settings: ServerSettings) {
        if (config.allowHttp) {
            log.warn("SAMH_ALLOW_HTTP is on: plain HTTP is taken from anywhere. That's for development and tests only; never run a server people use like this.")
        }
        if (settings.plainHttpOnHomeNetwork) {
            log.warn("Plain HTTP is taken from home-network addresses (Admin › Server). {}", HOME_NETWORK_RISK)
        }
        val public = settings.publicUrl.toHttpUrlOrNull()
        if (!config.allowHttp && public?.isHttps != true && !config.trustProxy) {
            log.warn("This server only takes HTTPS. Put it behind an HTTPS reverse proxy and set SAMH_PUBLIC_URL (https://…) and SAMH_TRUST_PROXY=true. To get started on a home network first, set SAMH_HTTP_ON_HOME_NETWORK=true.")
        }
    }
}

/** Installs [Transport]'s gate in front of everything else. */
fun Application.httpsOnly(services: Services) {
    intercept(ApplicationCallPipeline.Plugins) {
        val call = call
        val settings = services.settings.get()
        val direct = call.request.local.remoteAddress
        val verdict = Transport.decide(
            secure = call.onHttps(services),
            method = call.request.httpMethod,
            path = call.request.local.uri.substringBefore('?'),
            allowHttp = services.config.allowHttp,
            fromThisMachine = Transport.fromThisMachine(direct, call.request.headers, services.config),
            homeNetworkAllowed = settings.plainHttpOnHomeNetwork,
            fromHomeNetwork = Transport.isHomeNetwork(clientAddress(direct, call.request.headers, services.config)),
        )
        when (verdict) {
            Transport.Verdict.OK -> return@intercept
            Transport.Verdict.REDIRECT -> call.respondRedirect(Transport.redirectTarget(settings.publicUrl, call.request.origin.serverHost, call.request.uri), permanent = true)
            Transport.Verdict.REFUSE -> call.respond(HttpStatusCode.Forbidden, ErrorBody(Transport.REFUSED))
        }
        finish()
    }
}
