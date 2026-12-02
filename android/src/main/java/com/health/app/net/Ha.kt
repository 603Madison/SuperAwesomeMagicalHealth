package com.health.app.net

import android.content.SharedPreferences
import androidx.core.content.edit
import com.health.api.ApiJson
import com.health.api.ErrorBody
import com.health.api.HaInfo
import com.health.api.HaRole
import com.health.app.attempt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * What the phone knows of the owner's two servers (docs/API.md, "High availability"): both
 * addresses, which one is the main, and the highest term heard. Kept on the phone (not with the
 * sign-in, so a sign-out keeps it), for the address the person signs in to ([home]).
 */
@Serializable
data class HaMemory(
    /** The address it was learned for (the one signed in to). */
    val home: String? = null,
    /** Both servers' addresses as this phone reaches them; empty when not paired. */
    val servers: List<String> = emptyList(),
    /** Where changes go, one of [servers]. */
    val main: String? = null,
    /** The highest term heard: sent back on every request. */
    val term: Long = 0,
    /** A server's own name for itself → the address this phone reached it by (when they differ). */
    val aliases: Map<String, String> = emptyMap(),
)

/**
 * The phone's side of high availability, without the network: which server a request goes to,
 * what an answer teaches, and the note You shows. [HaRouter] does the sending.
 */
object HaRouting {
    const val TERM = "X-SAMH-Term"
    const val ROLE = "X-SAMH-Role"

    /** Added here (never sent) to an answer from the server that isn't the main: its 401 doesn't sign the app out. */
    const val VIA_OTHER = "X-SAMH-App-Other"

    /** [ErrorBody.code] of a change sent to a standby. */
    const val STANDBY = "standby"

    /** After the main didn't answer, reads go straight to the other server for this long before trying the main again. */
    const val DOWN_MS = 60_000L

    /** At most this often, the other server is asked where the main is after the main didn't answer. */
    const val RECHECK_MS = 30_000L

    /** Signing in and out: a standby takes these too, so they may go to either server. */
    val SIGN_IN = setOf(
        "/api/auth/login", "/api/auth/login/code", "/api/auth/logout", "/api/auth/app/code", "/api/auth/app/token", "/api/auth/orchestrator", "/api/auth/reset/check",
    )

    const val NOTE_TITLE = "Using your other server"

    /** An address made comparable ("https://Health.example.com:443/" → "https://health.example.com"), or null. */
    fun canonical(url: String?): String? = url?.trim()?.takeIf { it.isNotEmpty() }?.toHttpUrlOrNull()?.toString()?.trimEnd('/')

    /** Anything but a read is a change, and goes to the main. */
    fun isWrite(method: String): Boolean = method.uppercase() !in setOf("GET", "HEAD", "OPTIONS")

    /** [memory] as it applies to [home]: its pair when [home] is one of them, else a fresh start. */
    fun forHome(memory: HaMemory, home: String?): HaMemory {
        val h = canonical(home) ?: return HaMemory()
        return if (memory.home == h || h in memory.servers) memory else HaMemory(home = h)
    }

    fun paired(memory: HaMemory): Boolean = memory.servers.size >= 2

    /** The addresses requests may be meant for: [home], and the pair's when paired. */
    fun servers(memory: HaMemory, home: String?): List<String> {
        val h = canonical(home) ?: return emptyList()
        val m = forHome(memory, home)
        return (listOf(h) + m.servers).distinct()
    }

    /** Where changes go: the main when known, else [home]. */
    fun main(memory: HaMemory, home: String?): String? {
        val m = forHome(memory, home)
        return m.main?.takeIf { it in m.servers } ?: canonical(home)
    }

    /** The other one of the pair. */
    fun other(memory: HaMemory, server: String?): String? = if (paired(memory)) memory.servers.firstOrNull { it != server } else null

    /** The known address [url] is on (the longest that fits), or null for anywhere else. */
    fun serverOf(url: String, known: List<String>): String? =
        known.filter { url == it || url.startsWith("$it/") || url.startsWith("$it?") }.maxByOrNull { it.length }

    /** [url], on [from], moved to [to]. */
    fun rewrite(url: String, from: String, to: String): String = if (from == to) url else to + url.removePrefix(from)

    /** Where a request goes first, and where it may go if that server doesn't answer. */
    data class Route(val first: String, val fallback: String?)

    /**
     * A request for [server] ([path] on it): changes go to the main (signing in may fall back to
     * the other server, which takes it too); reads go to the main, or straight to the other server
     * for a while after the main didn't answer ([downAt]), each falling back to the other.
     */
    fun route(memory: HaMemory, home: String?, server: String, method: String, path: String, downAt: Long?, now: Long): Route {
        val m = forHome(memory, home)
        if (!paired(m) || server !in servers(m, home)) return Route(server, null)
        val main = main(m, home) ?: server
        val other = other(m, main)
        if (isWrite(method)) return Route(main, other.takeIf { path in SIGN_IN })
        if (downAt != null && now - downAt < DOWN_MS && other != null) return Route(other, main)
        return Route(main, other)
    }

    private fun alias(memory: HaMemory, url: String?): String? = canonical(url)?.let { memory.aliases[it] ?: it }

    /** An answer's `X-SAMH-Role` and `X-SAMH-Term` from [answeredBy]: the highest term is kept, and a main at it is the main. */
    fun heard(memory: HaMemory, answeredBy: String, role: String?, term: Long?): HaMemory {
        if (term == null) return memory
        var next = if (term > memory.term) memory.copy(term = term) else memory
        if (role == HaRole.MAIN.name && term >= memory.term && answeredBy in memory.servers) next = next.copy(main = answeredBy)
        return next
    }

    /**
     * A change answered 409 "standby" by [answeredBy]: where the main is now ([ErrorBody.main], one
     * of the pair), and the server to send the change to again (null: none to try).
     */
    fun standby(memory: HaMemory, answeredBy: String, body: ErrorBody): Pair<HaMemory, String?> {
        if (body.code != STANDBY) return memory to null
        val next = memory.copy(term = maxOf(memory.term, body.term ?: 0))
        val main = alias(memory, body.main) ?: return next to null
        if (main == answeredBy || main !in next.servers) return next to null
        return next.copy(main = main) to main
    }

    /** `GET /api/ha` asked at [askedAt] answered [info]: both addresses, the main, the term. */
    fun learn(memory: HaMemory, home: String?, askedAt: String, info: HaInfo): HaMemory {
        val h = canonical(home)
        val asked = canonical(askedAt) ?: return memory
        val base = forHome(memory, home)
        // Not paired (any more): just the server signed in to.
        if (info.role == HaRole.ALONE || info.servers.isEmpty()) return HaMemory(home = h)
        // It names itself first: that's the address this phone reached it by.
        val itself = canonical(info.servers.first())
        val aliases = if (itself != null && itself != asked) base.aliases + (itself to asked) else base.aliases
        fun map(url: String?) = canonical(url)?.let { aliases[it] ?: it }
        val servers = info.servers.mapNotNull(::map).distinct()
        val main = (if (info.term >= base.term) map(info.main) ?: base.main else base.main)?.takeIf { it in servers }
        return HaMemory(home = h, servers = servers, main = main, term = maxOf(base.term, info.term), aliases = aliases)
    }

    /** You's quiet note while the app isn't using the server signed in to. */
    data class Note(val title: String, val text: String)

    /** [readingFrom]: the other server, answering reads while the main doesn't. Null when all is as usual. */
    fun note(memory: HaMemory, home: String?, readingFrom: String?): Note? {
        val m = forHome(memory, home)
        if (!paired(m)) return null
        if (readingFrom != null) {
            return Note(NOTE_TITLE, "Your main server isn't answering, so the app is reading from ${host(readingFrom)}. Device data waits on this phone until it's back.")
        }
        val main = main(m, home) ?: return null
        if (main == canonical(home)) return null
        return Note(NOTE_TITLE, "${host(main)} is your main server now, so changes go there. Nothing to do.")
    }

    /** "health.example.com" (with its port when it isn't the usual one). */
    fun host(url: String): String {
        val u = url.toHttpUrlOrNull() ?: return url
        return if (u.port == okhttp3.HttpUrl.defaultPort(u.scheme)) u.host else "${u.host}:${u.port}"
    }
}

/**
 * Sends each request for the owner's servers to the right one ([HaRouting]), as an OkHttp
 * interceptor: keeps the highest term and sends it back, sends changes to the main, follows a
 * 409 "standby" to the main and sends the change again there (one at a time, so the outbox's order
 * holds), reads from the other server while the main doesn't answer, and asks `/api/ha` again
 * when it doesn't. Changes that can't reach a main fail as "can't reach the server", so the outbox
 * keeps them.
 */
class HaRouter(
    /** The address signed in to (kept after a sign-out too). */
    private val home: () -> String?,
    private val load: () -> HaMemory? = { null },
    private val save: (HaMemory) -> Unit = {},
    /** Asks a server's `GET /api/ha` (with the term to send back); null when it doesn't answer. */
    private val ask: (server: String, term: Long) -> HaInfo?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var memory: HaMemory = attempt { load() }.getOrNull() ?: HaMemory()

    @Volatile private var downAt: Long? = null
    @Volatile private var readingFrom: String? = null
    private var checkedAt = Long.MIN_VALUE / 2

    private val _note = MutableStateFlow<HaRouting.Note?>(null)

    /** You's note while the app isn't using the server signed in to. */
    val note: StateFlow<HaRouting.Note?> = _note.asStateFlow()

    init {
        publish()
    }

    fun memory(): HaMemory = synchronized(lock) { HaRouting.forHome(memory, home()) }

    /** Where changes go now. */
    fun main(): String? = HaRouting.main(memory(), home())

    private fun update(change: (HaMemory) -> HaMemory) {
        synchronized(lock) {
            val before = HaRouting.forHome(memory, home())
            val next = change(before)
            if (next != memory) {
                memory = next
                attempt { save(next) }
            }
        }
        publish()
    }

    private fun publish() {
        _note.value = HaRouting.note(memory(), home(), readingFrom)
    }

    private fun mainAnswered() {
        if (readingFrom == null && downAt == null) return
        readingFrom = null
        downAt = null
        publish()
    }

    /** What `/api/ha` said at [server]. */
    fun learned(server: String, info: HaInfo) = update { HaRouting.learn(it, home(), server, info) }

    /**
     * Asks `/api/ha` (when the app starts, and after each sync): the main first, then the other.
     * Returns whether either answered. Blocking: call it off the main thread.
     */
    fun refresh(): Boolean {
        val h = home() ?: return false
        val m = memory()
        val main = HaRouting.main(m, h) ?: return false
        for (server in (listOf(main) + HaRouting.servers(m, h)).distinct()) {
            val info = attempt { ask(server, m.term) }.getOrNull() ?: continue
            learned(server, info)
            if (server == HaRouting.main(memory(), h)) mainAnswered()
            return true
        }
        return false
    }

    /** After [failed] didn't answer: the other server is asked where the main is (not too often). Returns whether the main moved. */
    private fun recheck(failed: String): Boolean {
        val now = clock()
        synchronized(lock) {
            if (now - checkedAt < HaRouting.RECHECK_MS) return false
            checkedAt = now
        }
        val before = main()
        val m = memory()
        for (server in HaRouting.servers(m, home()).filter { it != failed }) {
            val info = attempt { ask(server, m.term) }.getOrNull() ?: continue
            learned(server, info)
            break
        }
        return main() != before
    }

    val interceptor: Interceptor = Interceptor { chain -> intercept(chain) }

    private fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val h = home()
        val url = request.url.toString()
        val m = memory()
        val server = HaRouting.serverOf(url, HaRouting.servers(m, h)) ?: return chain.proceed(request)
        val path = "/" + url.removePrefix(server).removePrefix("/").substringBefore('?')
        val write = HaRouting.isWrite(request.method)
        val route = HaRouting.route(m, h, server, request.method, path, downAt, clock())
        val response = try {
            send(chain, request, server, route.first)
        } catch (e: IOException) {
            if (route.first == main() && HaRouting.paired(m)) downAt = clock()
            // The other server may have taken over: ask it, and send this there if so.
            if (HaRouting.paired(m) && recheck(route.first)) {
                val moved = main()
                if (moved != null && moved != route.first) return afterStandby(chain, request, server, moved, write, send(chain, request, server, moved))
            }
            val fallback = route.fallback ?: throw e
            val answer = try {
                send(chain, request, server, fallback)
            } catch (_: IOException) {
                throw e
            }
            if (fallback != main()) {
                readingFrom = fallback
                if (downAt == null) downAt = clock()
                publish()
            }
            return answer
        }
        return afterStandby(chain, request, server, route.first, write, response)
    }

    /** A change [target] refused as a standby goes again to the main it named (once). */
    private fun afterStandby(chain: Interceptor.Chain, request: Request, server: String, target: String, write: Boolean, response: Response): Response {
        if (!write || response.code != 409) return response
        val body = attempt { ApiJson.decodeFromString(ErrorBody.serializer(), response.peekBody(65_536).string()) }.getOrNull() ?: return response
        if (body.code != HaRouting.STANDBY) return response
        var to: String? = null
        update { HaRouting.standby(it, target, body).let { (next, retry) -> to = retry; next } }
        if (to == null && body.main != null) {
            // The pair isn't known yet (or by other names): ask the server that answered.
            attempt { ask(target, memory().term) }.getOrNull()?.let { learned(target, it) }
            to = HaRouting.standby(memory(), target, body).second
            if (to != null) update { it.copy(main = to) }
        }
        val retry = to ?: return response
        if (retry == target) return response
        response.close()
        return send(chain, request, server, retry)
    }

    /** Sends [request] (for [server]) to [target], with the term; learns from the answer's role and term. */
    private fun send(chain: Interceptor.Chain, request: Request, server: String, target: String): Response {
        val term = memory().term
        val moved = request.newBuilder().url(HaRouting.rewrite(request.url.toString(), server, target).toHttpUrl()).apply {
            if (term > 0) header(HaRouting.TERM, term.toString())
        }.build()
        val response = chain.proceed(moved)
        val heardTerm = response.header(HaRouting.TERM)?.toLongOrNull()
        if (heardTerm != null) update { HaRouting.heard(it, target, response.header(HaRouting.ROLE), heardTerm) }
        val main = main()
        return if (HaRouting.paired(memory()) && target != main) {
            response.newBuilder().header(HaRouting.VIA_OTHER, "1").build()
        } else {
            if (target == main && response.code < 500) mainAnswered()
            response
        }
    }

    companion object {
        /** Asks `/api/ha` with [http] (one without this interceptor, with short timeouts). */
        fun asker(http: OkHttpClient): (String, Long) -> HaInfo? = { server, term ->
            val request = Request.Builder().url("${server.trimEnd('/')}/api/ha").get().apply {
                if (term > 0) header(HaRouting.TERM, term.toString())
            }.build()
            attempt {
                http.newCall(request).execute().use { r ->
                    if (!r.isSuccessful) null else ServerApi.AppJson.decodeFromString(HaInfo.serializer(), r.body.string())
                }
            }.getOrNull()
        }
    }
}

/** Keeps [HaMemory] on the phone (not with the sign-in: a sign-out keeps it). */
class HaStore(private val prefs: SharedPreferences) {
    fun load(): HaMemory? = prefs.getString(KEY, null)?.let { attempt { ApiJson.decodeFromString(HaMemory.serializer(), it) }.getOrNull() }

    fun save(memory: HaMemory) {
        prefs.edit { putString(KEY, ApiJson.encodeToString(HaMemory.serializer(), memory)) }
    }

    private companion object {
        const val KEY = "memory"
    }
}
