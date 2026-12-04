package com.health.server.ha

import com.health.api.ApiJson
import com.health.api.ErrorBody
import com.health.api.HaConflict
import com.health.api.HaCopyProgress
import com.health.api.HaEvent
import com.health.api.HaEventKind
import com.health.api.HaInfo
import com.health.api.HaPairRequest
import com.health.api.HaPairingCode
import com.health.api.HaReconcileReport
import com.health.api.HaRole
import com.health.api.HaSettingsChange
import com.health.api.HaState
import com.health.api.HaStatus
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.db.Backups
import com.health.server.db.DatabaseCipher
import com.health.server.db.Schema
import com.health.server.db.ServerKeys
import com.health.server.db.Shred
import com.health.server.db.Tx
import com.health.server.util.Random
import com.health.server.util.secureEquals
import com.health.server.util.sha256
import com.health.server.util.hex
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** The other server answered, and said no ([code] is its ErrorBody's). */
class PeerRefused(val status: Int, val code: String?, message: String) : IOException(message)

/**
 * High availability: this server and one other of the owner's, a main and a standby.
 *
 * The main logs every committed change ([ReplTables]' triggers, in the same transaction) and
 * the standby pulls them in order, a batch at a time, and applies them in a transaction of its
 * own with how far it got: copying is idempotent and never half done. A new standby (or one that
 * fell too far behind) first takes a whole copy, the database encrypted with the shared key as
 * [Backups] makes it, in resumable chunks, then the photo files. Photos are copied as they are
 * (sealed); the log names each file that changed.
 *
 * Roles and terms: each time a server becomes the main, the term goes up. A standby that hasn't
 * heard from its main for the failover wait (and has had a whole copy) takes over by itself. A
 * main that hears of a higher term (from the other server, or from a phone that saw it) steps
 * down: what it took after the new main's term began goes to the new main to merge
 * ([merge]: inserted where missing, last writer wins where both changed a row, each conflict in
 * the report), and it takes a fresh copy.
 *
 * Only the main runs scheduled jobs ([runsJobs]); a standby answers reads and refuses changes.
 */
class HaService(private val services: Services) {
    private val log = LoggerFactory.getLogger("samh.ha")
    private val db get() = services.db
    private val box get() = services.box
    private val config get() = services.config
    private val clock: () -> Long get() = services.clock

    /** How this server reaches the other one (tests cut it, to stand in for a network that's down). */
    var transport: PeerTransport = OkPeerTransport { services.config.outboundLoopback }

    /** How long a standby's request for changes waits for one (tests: none). */
    var pollWaitMs = 20_000L

    /** How often a main checks on its standby. */
    var heartbeatMs = 30_000L

    /** How big a whole copy's chunks are (tests: small, to check resuming). */
    var chunkBytes = 8 * 1024 * 1024

    /** The schema version this server says it runs (always [Schema.version]; tests stand in for an older server). */
    internal var schemaVersion = Schema.version

    private val mutex = Mutex()
    private val nonces = NonceCache()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null

    @Serializable
    data class Copy(val id: String, val seq: Long, val size: Long, val received: Long = 0)

    /** What this server is in the pairing: kept in `repl_state` (never copied). */
    @Serializable
    data class Local(
        val role: HaRole = HaRole.ALONE,
        val term: Long = 0,
        val termId: String = "",
        val termStart: Long = 0,
        val peerUrl: String? = null,
        val thisUrl: String? = null,
        val pairId: String? = null,
        /** The pair's signing key, sealed with this server's key. */
        val pairKey: String? = null,
        val pairedAt: Long? = null,
        /** A standby: the main's last change applied here. */
        val applied: Long = 0,
        /** A standby: it has had a whole copy (until then it never takes over). */
        val synced: Boolean = false,
        val needsCopy: Boolean = false,
        val copy: Copy? = null,
        val paused: Boolean = false,
        val failoverWaitMs: Long = DEFAULT_WAIT_MS,
        val autoFailover: Boolean = true,
        /** An old main: its own changes after this one go to the new main to merge. */
        val divergedAfter: Long? = null,
        val divergedTerm: Long? = null,
        /** The two servers' versions differ ("version"), or the other server doesn't know this pairing ("unpaired"). */
        val problemCode: String? = null,
        val problem: String? = null,
    )

    @Volatile
    var local: Local = Local()
        private set

    // ---- In memory only ----
    @Volatile private var lastContactAt: Long = 0
    @Volatile private var mainSeq = 0L
    @Volatile private var caughtUpAt: Long? = null
    @Volatile private var standbyAck = 0L
    @Volatile private var handingOverUntil: Long? = null
    @Volatile private var away: String? = null
    @Volatile private var lastTrim = 0L
    @Volatile private var lastHeartbeat = 0L
    @Volatile private var lastFileSync = 0L
    @Volatile private var lastVerify = 0L
    @Volatile private var tableCache: Map<String, ReplTables.Table>? = null
    @Volatile private var cryptoCache: Pair<String, PeerCrypto>? = null
    private val filesPending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private class PendingCode(val hash: String, val expiresAt: Long, val mainUrl: String, val by: String, var failures: Int = 0)

    @Volatile private var pending: PendingCode? = null

    init {
        local = db.blockingTx { one("SELECT value FROM repl_state WHERE key = 'ha'") { it.string("value") } }
            ?.let { runCatching { PeerJson.decodeFromString(Local.serializer(), it) }.getOrNull() } ?: Local()
        // Made again at each start, from the tables as the migrations left them; only a main logs.
        db.blockingTx { if (local.role == HaRole.MAIN) ReplTables.install(this) else ReplTables.drop(this) }
        lastContactAt = clock()
        // While paired, each server's address is its own, whatever was copied from the other.
        services.settings.overlay = { s -> local.thisUrl?.takeIf { local.role != HaRole.ALONE }?.let { s.copy(publicUrl = it) } ?: s }
    }

    // ---- What the rest of the server asks ----

    val role: HaRole get() = local.role
    val term: Long get() = local.term

    private val handingOver: Boolean get() = handingOverUntil?.let { clock() < it } == true

    /** Whether this server takes changes: not a standby, and not a main handing over. */
    val readOnly: Boolean get() = local.role == HaRole.STANDBY || (local.role == HaRole.MAIN && handingOver)

    /** Scheduled jobs (reminders, digests, records syncs, backups, USDA updates) run only here: a main, or a server on its own. */
    val runsJobs: Boolean get() = local.role != HaRole.STANDBY
    val isMain: Boolean get() = runsJobs

    /** Where changes go, from here. */
    val mainUrl: String? get() = when (local.role) {
        HaRole.MAIN -> local.thisUrl
        HaRole.STANDBY -> local.peerUrl
        HaRole.ALONE -> null
    }

    fun info(): HaInfo {
        val s = local
        if (s.role == HaRole.ALONE) return HaInfo()
        return HaInfo(s.role, s.term, mainUrl, listOfNotNull(s.thisUrl, s.peerUrl), readOnly)
    }

    /**
     * Names photo files (or a person's photo folder, ending in /) that changed, in the change log of
     * the transaction that changed them, for the standby to fetch: only on a main.
     */
    fun journal(tx: Tx, paths: List<String>) {
        if (local.role != HaRole.MAIN) return
        paths.forEach { tx.update("INSERT INTO repl_log (tbl, pk, op, row, at) VALUES (?, json_array(?), 'F', NULL, ?)", ReplTables.FILES, it, clock()) }
    }

    suspend fun fileChanged(paths: List<String>) {
        if (local.role == HaRole.MAIN && paths.isNotEmpty()) db.tx { journal(this, paths) }
    }

    // ---- Kept state ----

    private fun Tx.saveLocal(next: Local) {
        update("INSERT OR REPLACE INTO repl_state (key, value) VALUES ('ha', ?)", PeerJson.encodeToString(Local.serializer(), next))
        local = next
    }

    private suspend fun save(change: (Local) -> Local): Local = db.tx {
        val next = change(local)
        saveLocal(next)
        next
    }

    private suspend fun event(kind: HaEventKind, detail: String, by: String?) {
        log.warn("High availability: {} ({})", detail, by?.let { "by $it" } ?: "by the server")
        db.tx {
            val list = readList("ha.events", HaEvent.serializer())
            writeList("ha.events", (listOf(HaEvent(clock(), kind, detail, by)) + list).take(100), HaEvent.serializer())
        }
    }

    private fun <T> Tx.readList(key: String, serializer: KSerializer<T>): List<T> =
        one("SELECT value FROM repl_state WHERE key = ?", key) { it.string("value") }
            ?.let { runCatching { PeerJson.decodeFromString(ListSerializer(serializer), it) }.getOrNull() }.orEmpty()

    private fun <T> Tx.writeList(key: String, list: List<T>, serializer: KSerializer<T>) {
        update("INSERT OR REPLACE INTO repl_state (key, value) VALUES (?, ?)", key, PeerJson.encodeToString(ListSerializer(serializer), list))
    }

    private fun Tx.lastSeq(): Long = one("SELECT seq FROM sqlite_sequence WHERE name = 'repl_log'") { it.long("seq") } ?: 0L

    private suspend fun tables(): Map<String, ReplTables.Table> =
        tableCache ?: db.tx { ReplTables.read(this) }.associateBy { it.name }.also { tableCache = it }

    // ---- Talking to the other server ----

    private fun crypto(): PeerCrypto {
        val s = local
        val sealed = s.pairKey ?: throw ApiError(HttpStatusCode.Unauthorized, "This server isn't paired", "unpaired")
        cryptoCache?.takeIf { it.first == sealed }?.let { return it.second }
        val key = Base64.getDecoder().decode(box.open(sealed, "ha.pairKey"))
        return PeerCrypto(box, key).also { cryptoCache = sealed to it }
    }

    private fun checkUrl(raw: String, what: String): String {
        val url = raw.trim().trimEnd('/')
        val parsed = url.toHttpUrlOrNull() ?: throw ApiError.badRequest("$what must be a web address, like https://health2.example.com")
        if (parsed.scheme != "https" && !config.allowHttp) throw ApiError.badRequest("$what must start with https://: the two servers only talk over HTTPS")
        if (parsed.encodedPath.trim('/').isNotEmpty()) throw ApiError.badRequest("$what must be the server's own address, without a path")
        return url
    }

    /** A signed, sealed request to the other server; its sealed answer, opened. */
    private suspend fun request(method: String, path: String, body: ByteArray? = null, timeoutMs: Long = 30_000, url: String? = null): ByteArray {
        val base = url ?: local.peerUrl ?: throw IOException("There's no other server")
        val pairId = local.pairId ?: throw IOException("This server isn't paired")
        val crypto = crypto()
        val nonce = Random.token(18)
        val time = clock()
        val sealed = body?.let { crypto.seal(it, PeerCrypto.requestAad(nonce)) } ?: ByteArray(0)
        val full = (base.trimEnd('/') + path).toHttpUrl()
        val pathAndQuery = full.encodedPath + (full.encodedQuery?.let { "?$it" } ?: "")
        val headers = mapOf(
            PeerCrypto.PAIR to pairId, PeerCrypto.TIME to time.toString(), PeerCrypto.NONCE to nonce,
            PeerCrypto.SIGNATURE to crypto.sign(method, pathAndQuery, time, nonce, sealed),
        )
        val answer = transport.send(method, full.toString(), headers, if (method == "GET") null else sealed, timeoutMs)
        if (answer.status !in 200..299) {
            val error = runCatching { ApiJson.decodeFromString(ErrorBody.serializer(), answer.body.decodeToString()) }.getOrNull()
            // Only the other server's own refusals mean it's there (a proxy's 502 for a server that's down doesn't).
            if (error?.code != null) heard()
            throw PeerRefused(answer.status, error?.code, error?.error ?: "The other server answered HTTP ${answer.status}")
        }
        val opened = crypto.open(answer.body, PeerCrypto.answerAad(nonce))
        heard()
        return opened
    }

    private suspend fun <T> requestJson(method: String, path: String, body: String?, answer: KSerializer<T>, timeoutMs: Long = 30_000): T =
        PeerJson.decodeFromString(answer, request(method, path, body?.toByteArray(), timeoutMs).decodeToString())

    private fun <T> encode(serializer: KSerializer<T>, value: T) = PeerJson.encodeToString(serializer, value)

    /** The other server answered as itself. */
    private fun heard() {
        lastContactAt = clock()
        away = null
    }

    /** A request from the other server, checked: its signature, time, nonce (each taken once), and opened body. */
    class Verified(val nonce: String, val body: ByteArray, internal val crypto: PeerCrypto) {
        fun answer(plain: ByteArray): ByteArray = crypto.seal(plain, PeerCrypto.answerAad(nonce))
    }

    fun verify(method: String, pathAndQuery: String, header: (String) -> String?, sealed: ByteArray): Verified {
        fun refuse(message: String, code: String): Nothing = throw ApiError(HttpStatusCode.Unauthorized, message, code)
        val pairId = local.pairId
        val theirs = header(PeerCrypto.PAIR)
        if (pairId == null || theirs == null || !secureEquals(theirs, pairId)) refuse("This server doesn't know that pairing", "unpaired")
        val time = header(PeerCrypto.TIME)?.toLongOrNull() ?: refuse("The request isn't signed", "bad_signature")
        if (abs(clock() - time) > PeerCrypto.MAX_SKEW_MS) refuse("The two servers' clocks are more than two minutes apart: set both to the right time (NTP)", "clock")
        val nonce = header(PeerCrypto.NONCE)?.takeIf { it.length in 16..64 } ?: refuse("The request isn't signed", "bad_signature")
        val signature = header(PeerCrypto.SIGNATURE) ?: refuse("The request isn't signed", "bad_signature")
        val crypto = crypto()
        if (!crypto.verify(method, pathAndQuery, time, nonce, sealed, signature)) refuse("The request's signature isn't right", "bad_signature")
        if (!nonces.first(nonce, clock())) refuse("That request was sent already", "replay")
        val body = if (sealed.isEmpty()) ByteArray(0) else try {
            crypto.open(sealed, PeerCrypto.requestAad(nonce))
        } catch (e: IOException) {
            refuse("The request didn't open with this pair's keys", "bad_signature")
        }
        heard()
        return Verified(nonce, body, crypto)
    }

    fun state(seq: Long = if (local.role == HaRole.MAIN) cachedLastSeq else local.applied): PeerState =
        PeerState(local.role, local.term, local.termId, local.termStart, seq, schemaVersion, local.role == HaRole.MAIN && handingOver)

    @Volatile private var cachedLastSeq = 0L

    private suspend fun stateNow(): PeerState {
        if (local.role == HaRole.MAIN) cachedLastSeq = db.tx { lastSeq() }
        return state()
    }

    private fun newer(p: PeerState) = p.term > local.term || (p.term == local.term && p.termId > local.termId)

    // ---- Pairing ----

    fun hello() = Hello(Backups.keyId(box), schemaVersion, com.health.server.Services.version, local.role, local.term)

    /** Admin, on the server to be the main: a code for the standby's admin to type, for 10 minutes, once. */
    suspend fun pairingCode(by: String, thisUrl: String): HaPairingCode {
        if (local.role == HaRole.STANDBY) throw ApiError.conflict("This server is a standby: make the code on the main")
        val url = checkUrl(local.thisUrl?.takeIf { local.role == HaRole.MAIN } ?: thisUrl, "This server's address")
        val alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        val raw = Random.bytes(10).take(10).joinToString("") { alphabet[(it.toInt() and 0xFF) % alphabet.length].toString() }
        val expiresAt = clock() + CODE_MS
        pending = PendingCode(sha256(raw).hex(), expiresAt, url, by)
        log.info("High availability: {} made a pairing code", by)
        return HaPairingCode("${raw.substring(0, 5)}-${raw.substring(5)}", expiresAt, url)
    }

    /** The main's side of pairing: the code, the same key, the same version. */
    suspend fun acceptPairing(offer: PairOffer): PairAnswer {
        val p = pending ?: throw ApiError(HttpStatusCode.Forbidden, "No pairing code is waiting on the main: make one in Admin › Server › High availability", "no_code")
        if (clock() > p.expiresAt) {
            pending = null
            throw ApiError(HttpStatusCode.Forbidden, "That pairing code ran out: make a new one on the main", "expired")
        }
        if (!secureEquals(sha256(PeerCrypto.normalize(offer.code)).hex(), p.hash)) {
            if (++p.failures >= 5) pending = null
            throw ApiError(HttpStatusCode.Forbidden, "That pairing code isn't right", "bad_code")
        }
        pending = null
        if (offer.schema != schemaVersion) throw ApiError(HttpStatusCode.Conflict, versionText(offer.schema, offer.version), "version")
        if (!secureEquals(offer.proof, PeerCrypto.pairingProof(box, offer.code))) throw ApiError(HttpStatusCode.Conflict, KEY_MISMATCH, "key_mismatch")
        val standbyUrl = checkUrl(offer.standbyUrl, "The standby's address")
        if (standbyUrl.equals(p.mainUrl, ignoreCase = true)) throw ApiError.badRequest("The standby's address is this server's own")
        val pairId = Random.token(18)
        val key = Random.bytes(32)
        val next = mutex.withLock {
            db.tx {
                val fresh = local.role != HaRole.MAIN
                val start = lastSeq() + 1
                ReplTables.install(this)
                saveLocal(
                    Local(
                        role = HaRole.MAIN,
                        term = if (fresh) local.term + 1 else local.term,
                        termId = if (fresh) Random.token(9) else local.termId,
                        termStart = if (fresh) start else local.termStart,
                        peerUrl = standbyUrl, thisUrl = p.mainUrl, pairId = pairId,
                        pairKey = box.seal(Base64.getEncoder().encodeToString(key), "ha.pairKey"), pairedAt = clock(),
                        failoverWaitMs = local.failoverWaitMs, autoFailover = local.autoFailover,
                    ),
                )
                local
            }
        }
        tableCache = null
        lastHeartbeat = 0
        event(HaEventKind.PAIRED, "Paired with the standby at $standbyUrl (this server is the main, term ${next.term})", p.by)
        return PairAnswer(pairId, PeerCrypto.wrapPairKey(box, offer.code, pairId, key), next.term, next.termId, next.termStart, next.failoverWaitMs, next.autoFailover)
    }

    /** Admin, on the server to be the standby: everything here is replaced by the main's copy. */
    suspend fun pairAsStandby(by: String, request: HaPairRequest, defaultUrl: String) {
        if (!request.confirm) throw ApiError.badRequest("Confirm first: everything on this server is replaced by the main's")
        if (local.role != HaRole.ALONE) throw ApiError.conflict("This server is paired already: unpair it first")
        val mainUrl = checkUrl(request.mainUrl, "The main's address")
        val thisUrl = checkUrl(request.thisUrl?.ifBlank { null } ?: defaultUrl.ifBlank { throw ApiError.badRequest("Enter this server's own address (how the main reaches it)") }, "This server's address")
        if (mainUrl.equals(thisUrl, ignoreCase = true)) throw ApiError.badRequest("That's this server's own address")
        val hello = try {
            val r = transport.send("GET", "$mainUrl/api/replication/hello", emptyMap(), null, 15_000)
            if (r.status != 200) throw IOException("HTTP ${r.status}")
            PeerJson.decodeFromString(Hello.serializer(), r.body.decodeToString())
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw ApiError.upstream("Couldn't reach a SuperAwesomeMagicalHealth server at $mainUrl (${e.message}). Check the address, and that it's on HTTPS.")
        }
        if (hello.keyId != Backups.keyId(box)) throw ApiError(HttpStatusCode.Conflict, KEY_MISMATCH, "key_mismatch")
        if (hello.schema != schemaVersion) throw ApiError(HttpStatusCode.Conflict, versionText(hello.schema, hello.version), "version")
        if (hello.role == HaRole.STANDBY) throw ApiError.conflict("The server at $mainUrl is a standby: pair with its main")
        val offer = PairOffer(request.code, thisUrl, PeerCrypto.pairingProof(box, request.code), schemaVersion, Services.version)
        val answer = try {
            val r = transport.send("POST", "$mainUrl/api/replication/pair", mapOf("Content-Type" to "application/json"), encode(PairOffer.serializer(), offer).toByteArray(), 30_000)
            if (r.status !in 200..299) {
                val error = runCatching { ApiJson.decodeFromString(ErrorBody.serializer(), r.body.decodeToString()) }.getOrNull()
                throw ApiError(HttpStatusCode.Conflict, error?.error ?: "The main refused (HTTP ${r.status})", error?.code)
            }
            PeerJson.decodeFromString(PairAnswer.serializer(), r.body.decodeToString())
        } catch (e: IOException) {
            throw ApiError.upstream("The main stopped answering while pairing: try again")
        }
        val key = PeerCrypto.unwrapPairKey(box, request.code, answer.pairId, answer.wrappedKey)
        mutex.withLock {
            db.tx {
                ReplTables.drop(this)
                execute("DELETE FROM repl_log")
                execute("DELETE FROM repl_files")
                saveLocal(
                    Local(
                        role = HaRole.STANDBY, term = answer.term, termId = answer.termId, termStart = answer.termStart,
                        peerUrl = mainUrl, thisUrl = thisUrl, pairId = answer.pairId,
                        pairKey = box.seal(Base64.getEncoder().encodeToString(key), "ha.pairKey"), pairedAt = clock(),
                        needsCopy = true, failoverWaitMs = answer.failoverWaitMs, autoFailover = answer.autoFailover,
                    ),
                )
            }
        }
        tableCache = null
        heard()
        event(HaEventKind.PAIRED, "Paired with the main at $mainUrl (this server is the standby, term ${answer.term}): copying everything now", by)
    }

    // ---- The main's side of copying ----

    /** `GET /api/replication/changes`: the changes after [after], waiting up to [waitMs] for one. */
    suspend fun changes(after: Long, waitMs: Long, theirSchema: Int?, version: String?): Changes {
        if (theirSchema != null && theirSchema != schemaVersion) throw ApiError(HttpStatusCode.Conflict, versionText(theirSchema, version), "version")
        if (local.role != HaRole.MAIN) throw ApiError(HttpStatusCode.Conflict, "This server isn't the main now", "not_main")
        standbyAck = after
        val s = local
        if (s.paused) return Changes(stateNow(), paused = true, failoverWaitMs = s.failoverWaitMs, autoFailover = s.autoFailover)
        val deadline = System.nanoTime() + waitMs.coerceIn(0, 25_000) * 1_000_000
        while (true) {
            var recopy = false
            val rows = db.tx {
                val last = lastSeq()
                cachedLastSeq = last
                if (last <= after) return@tx emptyList()
                var bytes = 0L
                val found = ArrayList<Change>()
                for (c in query("SELECT seq, tbl, pk, op, row, at FROM repl_log WHERE seq > ? ORDER BY seq LIMIT $BATCH", after) {
                    Change(it.long("seq"), it.string("tbl"), it.string("pk"), it.string("op"), it.stringOrNull("row"), it.long("at"))
                }) {
                    if (found.isNotEmpty() && bytes > BATCH_BYTES) break
                    found += c
                    bytes += (c.row?.length ?: 0) + c.pk.length + 64
                }
                // What comes next was trimmed: the standby needs a whole copy.
                if (found.isEmpty() || found.first().seq > after + 1) recopy = true
                found
            }
            if (recopy) return Changes(state(), recopy = true)
            if (rows.isNotEmpty() || System.nanoTime() >= deadline) {
                return Changes(state(), rows, failoverWaitMs = s.failoverWaitMs, autoFailover = s.autoFailover)
            }
            delay(POLL_MS)
        }
    }

    private fun copiesDir() = File(config.dataDir, "ha").also { it.mkdirs() }

    private fun copyKey() = box.derive(ServerKeys.DATABASE_KEY_PURPOSE)

    /** A whole copy, as of a change number: the same one again while it's fresh, else a new one. */
    suspend fun prepareCopy(): CopyInfo {
        if (local.role != HaRole.MAIN) throw ApiError(HttpStatusCode.Conflict, "This server isn't the main now", "not_main")
        val dir = copiesDir()
        val oldest = db.tx { one("SELECT MIN(seq) AS m FROM repl_log") { it.longOrNull("m") } }
        val existing = withContext(Dispatchers.IO) { dir.listFiles().orEmpty().filter { COPY_FILE.matches(it.name) } }
        existing.firstOrNull { f ->
            val seq = COPY_FILE.find(f.name)!!.groupValues[2].toLong()
            clock() - f.lastModified() < 30 * 60_000L && (oldest == null || oldest <= seq + 1)
        }?.let { f ->
            val m = COPY_FILE.find(f.name)!!
            return CopyInfo(m.groupValues[1], m.groupValues[2].toLong(), f.length(), schemaVersion)
        }
        existing.forEach { it.delete() }
        val needed = config.databaseFile.let { if (it.exists()) it.length() else 0L } + 32L * 1024 * 1024
        if (dir.usableSpace in 1 until needed) throw ApiError.conflict("There isn't room in the main's data folder for a copy: it needs about ${needed / (1024 * 1024)} MB free")
        val id = Random.token(9).replace('-', 'x').replace('_', 'y')
        val temp = File(dir, "copy-$id.tmp")
        try {
            withContext(Dispatchers.IO) { Shred.createPrivate(temp) }
            val seq = db.vacuumIntoAfter(DatabaseCipher.uri(temp, copyKey())) { lastSeq() }
            val file = File(dir, "copy-$id-$seq.db")
            withContext(Dispatchers.IO) { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            log.info("High availability: made a whole copy for the standby (as of change {}, {} MB)", seq, file.length() / (1024 * 1024))
            return CopyInfo(id, seq, file.length(), schemaVersion)
        } finally {
            temp.delete()
        }
    }

    suspend fun copyChunk(id: String, offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        val file = copiesDir().listFiles().orEmpty().firstOrNull { COPY_FILE.find(it.name)?.groupValues?.get(1) == id }
            ?: throw ApiError(HttpStatusCode.NotFound, "That copy is gone: start again", "copy_gone")
        RandomAccessFile(file, "r").use { f ->
            if (offset < 0 || offset > f.length()) throw ApiError.badRequest("Past the end of the copy")
            f.seek(offset)
            val buffer = ByteArray(minOf(length.toLong(), f.length() - offset, MAX_CHUNK.toLong()).toInt())
            f.readFully(buffer)
            buffer
        }
    }

    suspend fun copyDone(id: String) = withContext(Dispatchers.IO) {
        copiesDir().listFiles().orEmpty().filter { COPY_FILE.find(it.name)?.groupValues?.get(1) == id }.forEach { it.delete() }
    }

    private fun photosDir() = File(config.dataDir, "photos")

    /** The photo files (sealed) under [prefix], for the standby to compare with its own. */
    suspend fun fileList(prefix: String): FileList = withContext(Dispatchers.IO) {
        if (!prefix.startsWith("photos/") || ".." in prefix) throw ApiError.badRequest("Only photos are copied")
        val base = config.dataDir
        FileList(
            photosDir().walkTopDown().filter { it.isFile && it.name.endsWith(".sealed") }
                .map { it.relativeTo(base).invariantSeparatorsPath to it }
                .filter { (path, _) -> PHOTO.matches(path) && path.startsWith(prefix) }
                .map { (path, f) -> FileEntry(path, f.length(), f.lastModified()) }.toList(),
        )
    }

    /** One photo file, sealed as it is: its time (8 bytes) then its bytes. */
    suspend fun fileBytes(path: String): ByteArray = withContext(Dispatchers.IO) {
        val file = safeFile(path) ?: throw ApiError.badRequest("Only photos are copied")
        if (!file.isFile) throw ApiError(HttpStatusCode.NotFound, "No such file", "no_file")
        val bytes = file.readBytes()
        ByteBuffer.allocate(8 + bytes.size).putLong(file.lastModified()).put(bytes).array()
    }

    private fun safeFile(path: String): File? {
        if (!PHOTO.matches(path) || ".." in path) return null
        val file = File(config.dataDir, path)
        return file.takeIf { it.canonicalPath.startsWith(photosDir().canonicalPath + File.separator) }
    }

    // ---- The standby's side ----

    /** One round of the background work; true to go again at once. */
    suspend fun step(): Boolean = when (local.role) {
        HaRole.STANDBY -> standbyStep()
        HaRole.MAIN -> mainStep()
        HaRole.ALONE -> false
    }

    private suspend fun standbyStep(): Boolean {
        val s = local
        try {
            when {
                s.paused -> return false
                s.divergedAfter != null -> reconcileOut()
                s.needsCopy || !s.synced -> copyStep()
                else -> {
                    pullOnce(pollWaitMs)
                    retryFiles()
                    if (clock() - lastFileSync > FILE_SYNC_MS) syncFiles("photos/")
                }
            }
            return true
        } catch (e: PeerRefused) {
            when (e.code) {
                "unpaired" -> problem("unpaired", "The main doesn't know this pairing any more (it was unpaired or paired again). Unpair here, then pair again.")
                "version" -> versionProblem(e.message ?: "")
                else -> away = e.message
            }
            return false
        } catch (e: IOException) {
            away = e.message ?: "The main didn't answer"
            return false
        } finally {
            checkFailover()
        }
    }

    private suspend fun problem(code: String?, text: String?) {
        if (local.problemCode != code || local.problem != text) save { it.copy(problemCode = code, problem = text) }
    }

    private suspend fun versionProblem(text: String) {
        val first = local.problemCode != "version"
        problem("version", text)
        if (first) event(HaEventKind.VERSION_MISMATCH, "Copying waits: $text", null)
    }

    /** Pulls the next changes (waiting up to [waitMs] for some) and applies them. */
    suspend fun pullOnce(waitMs: Long = 0) {
        val s = local
        if (s.role != HaRole.STANDBY) return
        val answer = requestJson(
            "GET", "/api/replication/changes?after=${s.applied}&wait=$waitMs&schema=${schemaVersion}&version=${URLEncoder.encode(Services.version, Charsets.UTF_8)}",
            null, Changes.serializer(), timeoutMs = waitMs + 60_000,
        )
        if (local.problemCode != null) {
            if (local.problemCode == "version") event(HaEventKind.RESUMED, "Both servers run the same version again: copying goes on", null)
            problem(null, null)
        }
        val main = answer.state
        if (main.role != HaRole.MAIN) {
            away = "The other server isn't the main any more"
            return
        }
        if (answer.failoverWaitMs != null && (answer.failoverWaitMs != local.failoverWaitMs || answer.autoFailover != local.autoFailover)) {
            save { it.copy(failoverWaitMs = answer.failoverWaitMs, autoFailover = answer.autoFailover ?: it.autoFailover) }
        }
        if (main.term > local.term || (main.term == local.term && main.termId != local.termId)) {
            save { it.copy(term = main.term, termId = main.termId, termStart = main.termStart) }
        }
        if (answer.recopy) {
            log.warn("High availability: this standby is too far behind its main, so it takes a whole copy again")
            save { it.copy(needsCopy = true) }
            return
        }
        if (answer.changes.isNotEmpty()) apply(answer.changes)
        mainSeq = maxOf(main.seq, answer.changes.lastOrNull()?.seq ?: 0)
        if (local.applied >= mainSeq) caughtUpAt = clock()
    }

    /** Who a change was about, to refresh what's kept in memory once it's in. */
    private class Touched {
        val users = mutableMapOf<String, MutableSet<String>>()
        val tables = mutableSetOf<String>()
        val sessionsGone = mutableSetOf<String>()

        fun add(t: ReplTables.Table, op: String, pk: JsonArray, row: JsonObject?) {
            tables += t.name
            val user = (row?.get("user_id") as? JsonPrimitive)?.contentOrNull
                ?: if (t.name == "users" || t.name == "user_keys" || t.name == "profiles") (pk.firstOrNull() as? JsonPrimitive)?.contentOrNull else null
            if (user != null) {
                users.getOrPut(t.name) { mutableSetOf() } += user
                if (op == "D" && (t.name == "sessions" || t.name == "key_wraps")) sessionsGone += user
            }
        }
    }

    private suspend fun apply(changes: List<Change>) {
        val touched = Touched()
        val files = mutableListOf<String>()
        val tables = tables()
        mutex.withLock {
            if (local.role != HaRole.STANDBY) return
            db.tx {
                execute("PRAGMA defer_foreign_keys = ON")
                for (c in changes) {
                    if (c.seq <= local.applied) continue
                    val pk = Json.parseToJsonElement(c.pk) as JsonArray
                    if (c.t == ReplTables.FILES) {
                        files += pk.first().jsonPrimitive.content
                        continue
                    }
                    val t = tables[c.t] ?: error("The main sent a change to ${c.t}, which this server doesn't have")
                    val row = c.row?.let { Json.parseToJsonElement(it) as JsonObject }
                    when (c.op) {
                        "I", "U" -> ReplTables.upsert(this, t, row ?: error("A change without its row"))
                        "D" -> ReplTables.delete(this, t, pk)
                    }
                    touched.add(t, c.op, pk, row)
                }
                saveLocal(local.copy(applied = maxOf(local.applied, changes.last().seq)))
            }
        }
        afterChanges(touched)
        files.distinct().forEach { syncPath(it) }
    }

    /** What's kept in memory about rows that changed underneath (a standby applying, a main merging). */
    private suspend fun afterChanges(touched: Touched) {
        fun quietly(block: () -> Unit) = try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.warn("Refreshing after copied changes failed: {}", e.javaClass.simpleName) }
        if ("settings" in touched.tables) {
            quietly { services.settings.forget() }
            quietly { services.ai.store.forget() }
            quietly { services.medicalRecords.keys.forget() }
            quietly { services.medicalRecords.testKeys.forget() }
            quietly { services.platform.push.forgetKeys() }
        }
        touched.users["profiles"]?.forEach { services.profiles.forget(it) }
        touched.users["samples"]?.forEach { services.devices.samplesChanged(it) }
        touched.users["user_keys"]?.forEach { services.vault.reload(it) }
        touched.sessionsGone.forEach { services.vault.forget(it) }
        touched.users.filterKeys { it !in NOT_DAYS }.values.flatten().toSet().forEach { services.days.changedAll(it) }
    }

    private suspend fun afterWholeCopy() {
        services.settings.forget()
        services.ai.store.forget()
        services.medicalRecords.keys.forget()
        services.medicalRecords.testKeys.forget()
        services.platform.push.forgetKeys()
        services.profiles.forget(null)
        services.vault.reloadAll()
        services.vault.forgetAll()
        services.days.changedEveryone()
        services.users.list().forEach { services.devices.samplesChanged(it.id) }
    }

    /** Takes (or goes on taking) a whole copy from the main, then installs it. */
    private suspend fun copyStep() {
        var c = local.copy
        if (c == null) {
            val info = requestJson("POST", "/api/replication/copy?schema=${schemaVersion}", "{}", CopyInfo.serializer(), timeoutMs = 30 * 60_000L)
            if (info.schema != schemaVersion) {
                versionProblem(versionText(info.schema, null))
                return
            }
            c = Copy(info.id, info.seq, info.size)
            withContext(Dispatchers.IO) { incoming(c).delete() }
            save { it.copy(copy = c) }
        }
        val file = incoming(c)
        withContext(Dispatchers.IO) {
            if (!file.exists()) Shred.createPrivate(file)
            // Resumed: only what was surely written counts.
            if (file.length() != c.received) RandomAccessFile(file, "rw").use { it.setLength(minOf(file.length(), c.received)) }
        }
        var received = withContext(Dispatchers.IO) { file.length() }
        while (received < c.size) {
            val chunk = try {
                request("GET", "/api/replication/copy/${c.id}?offset=$received&length=$chunkBytes", timeoutMs = 10 * 60_000L)
            } catch (e: PeerRefused) {
                if (e.status == 404) {
                    save { it.copy(copy = null) }
                    return
                }
                throw e
            }
            if (chunk.isEmpty()) throw IOException("The main sent an empty part of the copy")
            withContext(Dispatchers.IO) { java.io.FileOutputStream(file, true).use { it.write(chunk); it.fd.sync() } }
            received += chunk.size
            val done = received
            save { it.copy(copy = it.copy?.copy(received = done)) }
        }
        installCopy(c, file)
    }

    private fun incoming(c: Copy) = File(copiesDir(), "incoming-${c.id}.db")

    private suspend fun installCopy(c: Copy, file: File) {
        val key = copyKey()
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                DatabaseCipher.connectChecked(file.path, key).use { copy ->
                    val check = copy.createStatement().use { s -> s.executeQuery("PRAGMA quick_check").use { r -> r.next(); r.getString(1) } }
                    val schema = copy.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { r -> r.next(); r.getInt(1) } }
                    check == "ok" && schema == Schema.version
                }
            }.getOrDefault(false)
        }
        if (!ok) {
            log.warn("High availability: the main's copy didn't check out, so it's fetched again")
            withContext(Dispatchers.IO) { file.delete() }
            save { it.copy(copy = null) }
            return
        }
        val rows = mutex.withLock {
            if (local.role != HaRole.STANDBY) return
            val tables = tables().values.toList()
            db.withAttached(DatabaseCipher.uri(file, key), "snap") {
                val n = ReplTables.copyFrom(this, "snap", tables)
                execute("DELETE FROM repl_files")
                saveLocal(local.copy(applied = c.seq, synced = true, needsCopy = false, copy = null))
                n
            }
        }
        withContext(Dispatchers.IO) { file.delete() }
        runCatching { request("POST", "/api/replication/copy/${c.id}/done", "{}".toByteArray()) }
        afterWholeCopy()
        mainSeq = maxOf(mainSeq, c.seq)
        caughtUpAt = clock()
        event(HaEventKind.COPIED, "Took a whole copy of the main ($rows rows, as of change ${c.seq}); fetching photos", null)
        syncFiles("photos/")
    }

    // ---- Photo files ----

    private suspend fun syncPath(path: String) = if (path.endsWith("/")) syncFiles(path) else syncFile(path)

    private suspend fun retryFiles() {
        filesPending.toList().forEach { syncFile(it) }
    }

    /** Fetches one file from the main, or removes it here if the main has none. */
    private suspend fun syncFile(path: String) {
        val file = safeFile(path) ?: return
        try {
            val bytes = request("GET", "/api/replication/file?path=${URLEncoder.encode(path, Charsets.UTF_8)}", timeoutMs = 120_000)
            val mtime = ByteBuffer.wrap(bytes, 0, 8).long
            withContext(Dispatchers.IO) {
                file.parentFile.mkdirs()
                val temp = File(file.parentFile, file.name + ".ha")
                temp.writeBytes(bytes.copyOfRange(8, bytes.size))
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            db.tx { update("INSERT OR REPLACE INTO repl_files (path, size, mtime) VALUES (?, ?, ?)", path, (bytes.size - 8).toLong(), mtime) }
            filesPending.remove(path)
        } catch (e: PeerRefused) {
            if (e.status == 404) {
                withContext(Dispatchers.IO) { file.delete() }
                db.tx { update("DELETE FROM repl_files WHERE path = ?", path) }
                filesPending.remove(path)
            } else {
                filesPending.add(path)
            }
        } catch (e: IOException) {
            filesPending.add(path)
        }
    }

    /** Brings the files under [prefix] in step with the main's: what's new or changed fetched, what's gone removed. */
    suspend fun syncFiles(prefix: String) {
        val theirs = try {
            requestJson("GET", "/api/replication/files?prefix=${URLEncoder.encode(prefix, Charsets.UTF_8)}", null, FileList.serializer(), timeoutMs = 120_000).files
        } catch (e: IOException) {
            return
        }
        val recorded = db.tx { query("SELECT path, size, mtime FROM repl_files") { it.string("path") to (it.long("size") to it.long("mtime")) } }.toMap()
        val mine = withContext(Dispatchers.IO) {
            photosDir().walkTopDown().filter { it.isFile && it.name.endsWith(".sealed") }
                .map { it.relativeTo(config.dataDir).invariantSeparatorsPath }.filter { it.startsWith(prefix) }.toSet()
        }
        for (f in theirs) {
            if (f.path !in mine || recorded[f.path] != (f.size to f.mtime)) syncFile(f.path)
        }
        val names = theirs.map { it.path }.toSet()
        for (gone in mine - names) {
            withContext(Dispatchers.IO) { safeFile(gone)?.delete() }
            db.tx { update("DELETE FROM repl_files WHERE path = ?", gone) }
        }
        if (prefix == "photos/") lastFileSync = clock()
    }

    // ---- Failover ----

    private suspend fun checkFailover() {
        val s = local
        if (s.role != HaRole.STANDBY || s.paused || !s.autoFailover || !s.synced || s.needsCopy || s.divergedAfter != null) return
        if (clock() - lastContactAt < s.failoverWaitMs) return
        try {
            promote(null, force = true, automatic = true)
        } catch (e: ApiError) {
            log.warn("High availability: couldn't take over: {}", e.message)
        }
    }

    /** When this standby takes over if the main stays silent, or null if it wouldn't. */
    private fun failoverAt(): Long? {
        val s = local
        if (s.role != HaRole.STANDBY || s.paused || !s.autoFailover || !s.synced || s.needsCopy) return null
        return lastContactAt + s.failoverWaitMs
    }

    /**
     * This standby becomes the main. By hand, the main is asked to hand over first (it stops taking
     * changes, this server copies the last of them), so nothing is left behind; if the main can't be
     * reached, only with [force]. By itself ([automatic]), the main has been silent for the wait.
     */
    suspend fun promote(by: String?, force: Boolean, automatic: Boolean = false) {
        val s = local
        if (s.role != HaRole.STANDBY) throw ApiError.conflict("This server isn't a standby")
        if (!s.synced || s.needsCopy || s.divergedAfter != null) throw ApiError.conflict("This standby hasn't finished copying the main, so it can't take over yet")
        var handedOver = false
        if (!automatic) {
            try {
                val ho = requestJson("POST", "/api/replication/handover", encode(Handover.serializer(), Handover(s.term + 1)), HandoverAnswer.serializer(), 15_000)
                val deadline = System.nanoTime() + 60_000_000_000L
                while (local.applied < ho.finalSeq) {
                    pullOnce(0)
                    if (local.role != HaRole.STANDBY) return
                    if (System.nanoTime() > deadline) throw IOException("Couldn't copy the main's last changes in time")
                }
                handedOver = true
            } catch (e: IOException) {
                if (!force) throw ApiError(HttpStatusCode.Conflict, MAIN_UNREACHABLE, "main_unreachable")
            }
        }
        val next = becomeMain(s.term + 1)
        val how = when {
            automatic -> "Took over as the main by itself: the main had been silent for ${s.failoverWaitMs / 60_000} minutes (term ${next.term})"
            handedOver -> "Became the main; the old main handed over and is the standby now (term ${next.term})"
            else -> "Became the main without the old main (it didn't answer); what it took meanwhile is merged when it's back (term ${next.term})"
        }
        event(if (automatic) HaEventKind.FAILOVER else HaEventKind.PROMOTED, how, by)
        // The old main hears of it now if it can; otherwise from its next heartbeat, or a phone.
        try {
            request("POST", "/api/replication/step-down", encode(StepDown.serializer(), StepDown(next.term, next.termId, next.termStart)).toByteArray(), 15_000)
        } catch (e: IOException) {
            // It'll find out.
        }
    }

    private suspend fun becomeMain(newTerm: Long): Local = mutex.withLock {
        db.tx {
            val start = local.applied + 1
            execute("DELETE FROM repl_log")
            update("DELETE FROM sqlite_sequence WHERE name = 'repl_log'")
            update("INSERT INTO sqlite_sequence (name, seq) VALUES ('repl_log', ?)", start - 1)
            ReplTables.install(this)
            saveLocal(local.copy(role = HaRole.MAIN, term = newTerm, termId = Random.token(9), termStart = start, paused = false, problemCode = null, problem = null, copy = null))
            local
        }.also {
            tableCache = null
            lastHeartbeat = 0
            cachedLastSeq = it.termStart - 1
        }
    }

    // ---- The main's background round ----

    private suspend fun mainStep(): Boolean {
        val now = clock()
        handingOverUntil?.let { if (now >= it) handingOverUntil = null }
        if (now - lastTrim > 60_000) {
            lastTrim = now
            val ack = standbyAck
            db.tx { update("DELETE FROM repl_log WHERE seq <= ? OR at < ?", ack, now - KEEP_MS) }
            withContext(Dispatchers.IO) {
                copiesDir().listFiles().orEmpty().filter { (COPY_FILE.matches(it.name) || it.name.endsWith(".tmp")) && now - it.lastModified() > 12 * 3_600_000L }.forEach { it.delete() }
            }
        }
        if (now - lastHeartbeat >= heartbeatMs) {
            lastHeartbeat = now
            heartbeat()
        }
        return false
    }

    /** A main asks its standby how it stands: a newer main there means this one steps down. */
    suspend fun heartbeat() {
        if (local.role != HaRole.MAIN || local.pairId == null) return
        val peer = try {
            requestJson("POST", "/api/replication/heartbeat", encode(PeerState.serializer(), stateNow()), PeerState.serializer(), 15_000)
        } catch (e: PeerRefused) {
            if (e.code == "unpaired") problem("unpaired", "The standby doesn't know this pairing any more (it was unpaired or paired again). Unpair here, then pair again.")
            return
        } catch (e: IOException) {
            return
        }
        if (local.problemCode == "unpaired") problem(null, null)
        if (peer.role == HaRole.MAIN && newer(peer)) stepDown(StepDown(peer.term, peer.termId, peer.termStart), null)
    }

    /** The other server's heartbeat; this server's own state back. */
    suspend fun heartbeatFrom(peer: PeerState): PeerState {
        when (local.role) {
            HaRole.STANDBY -> if (peer.role == HaRole.MAIN && peer.term >= local.term) heard()
            HaRole.MAIN -> if (peer.role == HaRole.MAIN && newer(peer)) scope.launch { stepDown(StepDown(peer.term, peer.termId, peer.termStart), null) }
            HaRole.ALONE -> {}
        }
        return stateNow()
    }

    /** A phone or browser says it saw [term]: if that's newer, it's checked with the other server (at most every few seconds). True if this server stepped down. */
    suspend fun heardOfTerm(term: Long): Boolean {
        if (local.role != HaRole.MAIN || term <= local.term) return false
        val now = clock()
        if (now - lastVerify < 5_000) return false
        lastVerify = now
        val peer = try {
            requestJson("POST", "/api/replication/heartbeat", encode(PeerState.serializer(), stateNow()), PeerState.serializer(), 5_000)
        } catch (e: IOException) {
            return false
        }
        if (peer.role == HaRole.MAIN && newer(peer)) {
            stepDown(StepDown(peer.term, peer.termId, peer.termStart), null)
            return true
        }
        return false
    }

    /** The standby asks this main to hand over: changes stop for up to a minute while it copies the last ones. */
    suspend fun handover(h: Handover): HandoverAnswer {
        if (local.role != HaRole.MAIN || h.term <= local.term) throw ApiError(HttpStatusCode.Conflict, "This server isn't the main for that", "not_main")
        handingOverUntil = clock() + 60_000
        return HandoverAnswer(db.tx { lastSeq() }.also { cachedLastSeq = it })
    }

    /**
     * A newer main exists: this one becomes its standby. Whatever it took after the new main's
     * term began is kept to send for merging (then it takes a fresh copy); if it took nothing,
     * it simply goes on from there.
     */
    suspend fun stepDown(sd: StepDown, by: String?) {
        val (before, diverged) = mutex.withLock {
            if (local.role != HaRole.MAIN) return
            if (!(sd.term > local.term || (sd.term == local.term && sd.termId > local.termId))) return
            val before = local.term
            val diverged = db.tx {
                val count = long("SELECT COUNT(*) FROM repl_log WHERE seq >= ?", sd.termStart)
                ReplTables.drop(this)
                if (count == 0L) execute("DELETE FROM repl_log")
                saveLocal(
                    local.copy(
                        role = HaRole.STANDBY, term = sd.term, termId = sd.termId, termStart = sd.termStart,
                        applied = sd.termStart - 1, synced = count == 0L, needsCopy = false, copy = null, paused = false,
                        divergedAfter = if (count > 0) sd.termStart - 1 else null, divergedTerm = if (count > 0) before else null,
                    ),
                )
                count
            }
            before to diverged
        }
        handingOverUntil = null
        tableCache = null
        heard()
        event(
            HaEventKind.DEMOTED,
            "Became the standby: the other server is the main now (term ${sd.term}, this was term $before)" +
                if (diverged > 0) ". $diverged changes made here meanwhile go to it to merge, then this server takes a fresh copy" else "",
            by,
        )
    }

    /** An old main: sends what it took while cut off to the new main, then takes a fresh copy. */
    private suspend fun reconcileOut() {
        val after = local.divergedAfter ?: return
        val fromTerm = local.divergedTerm ?: local.term
        val all = db.tx {
            query("SELECT seq, tbl, pk, op, row, at FROM repl_log WHERE seq > ? ORDER BY seq", after) {
                Change(it.long("seq"), it.string("tbl"), it.string("pk"), it.string("op"), it.stringOrNull("row"), it.long("at"))
            }
        }
        var changes = 0
        var conflicts = 0
        var sent = after
        for (chunk in all.chunked(BATCH)) {
            val report = requestJson("POST", "/api/replication/reconcile", encode(Reconcile.serializer(), Reconcile(fromTerm, sent, chunk)), HaReconcileReport.serializer(), 10 * 60_000L)
            changes += report.changes
            conflicts += report.conflicts
            sent = chunk.last().seq
            db.tx { update("DELETE FROM repl_log WHERE seq <= ?", sent) }
        }
        db.tx {
            execute("DELETE FROM repl_log")
            saveLocal(local.copy(divergedAfter = null, divergedTerm = null, needsCopy = true, synced = false, copy = null))
        }
        event(HaEventKind.RECONCILED, "Sent $changes changes made here while cut off to the main ($conflicts conflicts); taking a fresh copy", null)
    }

    /**
     * The new main merges what the old one took while they were cut off (its term [Reconcile.fromTerm]):
     * a row missing here goes in; a row only the old main changed takes its change; a row both
     * changed keeps the later change (last writer wins, by when each was made), and is reported.
     */
    suspend fun merge(batch: Reconcile): HaReconcileReport {
        if (local.role != HaRole.MAIN || batch.fromTerm >= local.term) throw ApiError(HttpStatusCode.Conflict, "This server isn't the newer main", "not_main")
        val tables = tables()
        val touched = Touched()
        val files = mutableListOf<String>()
        var inserted = 0
        var updated = 0
        var deleted = 0
        var unchanged = 0
        var skipped = 0
        val conflicts = mutableListOf<HaConflict>()
        // Ids of the old main's rows that are another id here (found by their natural key).
        val remap = HashMap<String, kotlinx.serialization.json.JsonElement>()
        fun remapped(e: JsonObject): JsonObject =
            if (remap.isEmpty()) e else JsonObject(e.mapValues { (_, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { remap[it.content] } ?: v })
        fun remapped(e: JsonArray): JsonArray =
            if (remap.isEmpty()) e else JsonArray(e.map { v -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { remap[it.content] } ?: v })
        // Each row's last change from the old main.
        val theirs = LinkedHashMap<String, Change>()
        for (c in batch.changes) {
            if (c.t == ReplTables.FILES) {
                files += (Json.parseToJsonElement(c.pk) as JsonArray).first().jsonPrimitive.content
                continue
            }
            theirs["${c.t}|${c.pk}"] = c
        }
        mutex.withLock {
            db.tx {
                // Each row this server changed since its term began, and when it last did.
                val ours = HashMap<String, Long>()
                query("SELECT tbl, pk, at FROM repl_log WHERE seq >= ? AND tbl != ?", local.termStart, ReplTables.FILES) { Triple(it.string("tbl"), it.string("pk"), it.long("at")) }
                    .forEach { (t, pk, at) -> ours.merge("$t|$pk", at, ::maxOf) }
                for (c in theirs.values) {
                    val t = tables[c.t]
                    if (t == null) {
                        skipped++
                        continue
                    }
                    val pk = remapped(Json.parseToJsonElement(c.pk) as JsonArray)
                    val pkText = pk.toString()
                    val row = c.row?.takeIf { c.op != "D" }?.let { remapped(Json.parseToJsonElement(it) as JsonObject) }
                    try {
                        // The row here: by its key; else, where it has one, by its natural key (a device both servers
                        // registered while cut off, under different ids; a reading SQLite numbered differently on each).
                        var ourPk: String? = null
                        var current: String? = null
                        if (!t.rowidPk) {
                            current = ReplTables.current(this, t, pk)
                            if (current != null) ourPk = pkText
                        }
                        if (current == null && row != null) {
                            ReplTables.byNatural(this, t, row)?.let { (k, r) ->
                                ourPk = k.toString()
                                current = r
                                // Their id stands for ours from here on (in the rows that point at it).
                                if (!t.rowidPk && t.pk.size == 1) (pk[0] as? JsonPrimitive)?.contentOrNull?.let { remap[it] = k[0] }
                            }
                        }
                        if (t.rowidPk && row == null) {
                            // A reading deleted there: known only by a number that means another row here. Left as it is.
                            skipped++
                            continue
                        }
                        val key = ourPk ?: pkText.takeIf { !t.rowidPk }
                        val oursAt = key?.let { ours["${t.name}|$it"] }
                        fun conflict(theirsWins: Boolean, change: String) {
                            conflicts += HaConflict(t.name, c.at, oursAt ?: 0, if (theirsWins) "theirs" else "ours", change)
                        }
                        val ourKey = Json.parseToJsonElement(ourPk ?: pkText) as JsonArray
                        val existing = current
                        fun put() {
                            when {
                                t.rowidPk && existing == null -> ReplTables.upsert(this, t, row!!, keepId = false, replace = false)
                                ourPk != null && ourPk != pkText -> ReplTables.upsert(this, t, JsonObject(row!! + t.pk.mapIndexed { i, c -> c to ourKey[i] }), replace = false)
                                else -> ReplTables.upsert(this, t, row!!, replace = false)
                            }
                        }
                        if (row != null) {
                            val change = if (existing == null) "insert" else "update"
                            when {
                                existing != null && same(t, existing, row, ignoreKey = ourPk != pkText) -> unchanged++
                                oursAt != null -> {
                                    val win = c.at > oursAt
                                    if (win) put()
                                    conflict(win, change)
                                }
                                existing == null -> { put(); inserted++ }
                                else -> { put(); updated++ }
                            }
                        } else {
                            when {
                                existing == null -> unchanged++
                                oursAt != null -> {
                                    val win = c.at > oursAt
                                    if (win) ReplTables.delete(this, t, ourKey)
                                    conflict(win, "delete")
                                }
                                else -> { ReplTables.delete(this, t, ourKey); deleted++ }
                            }
                        }
                        touched.add(t, if (row == null) "D" else "U", ourKey, row)
                    } catch (e: java.sql.SQLException) {
                        // Its account, device or the like was removed here meanwhile (or a unique key holds another row).
                        skipped++
                    }
                }
            }
        }
        afterChanges(touched)
        val report = HaReconcileReport(
            at = clock(), fromTerm = batch.fromTerm, changes = theirs.size, inserted = inserted, updated = updated, deleted = deleted,
            unchanged = unchanged, conflicts = conflicts.size, skipped = skipped, items = conflicts.take(200),
        )
        db.tx {
            val list = readList("ha.reports", HaReconcileReport.serializer())
            writeList("ha.reports", (listOf(report) + list).take(20), HaReconcileReport.serializer())
        }
        event(HaEventKind.RECONCILED, "Merged ${report.changes} changes the old main took while cut off (term ${batch.fromTerm}): ${report.conflicts} conflicts, ${report.skipped} skipped", null)
        // The photos it took meanwhile: fetched from it (it serves them as a standby too).
        if (files.isNotEmpty()) scope.launch { files.distinct().forEach { syncPathFrom(it) } }
        return report
    }

    private fun same(t: ReplTables.Table, current: String, row: JsonObject, ignoreKey: Boolean): Boolean {
        val mine = Json.parseToJsonElement(current) as JsonObject
        val skip = if (ignoreKey || t.rowidPk) t.pk.toSet() else emptySet()
        return t.columnNames.filter { it !in skip && it in row }.all { mine[it] == row[it] }
    }

    /** A main fetching a photo file its standby has (merged from an old main). */
    private suspend fun syncPathFrom(path: String) {
        val file = safeFile(path) ?: return
        try {
            val bytes = request("GET", "/api/replication/file?path=${URLEncoder.encode(path, Charsets.UTF_8)}", timeoutMs = 120_000)
            withContext(Dispatchers.IO) {
                file.parentFile.mkdirs()
                val temp = File(file.parentFile, file.name + ".ha")
                temp.writeBytes(bytes.copyOfRange(8, bytes.size))
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            fileChanged(listOf(path))
        } catch (e: IOException) {
            log.warn("High availability: a photo from the old main couldn't be fetched")
        }
    }

    // ---- Admin's controls ----

    /** On the main: "Make this the standby", by asking the standby to take over (it hands over cleanly). */
    suspend fun makeStandby(by: String) {
        if (local.role != HaRole.MAIN) throw ApiError.conflict("This server isn't the main")
        try {
            request("POST", "/api/replication/take-over", encode(TakeOver.serializer(), TakeOver(by)).toByteArray(), 180_000)
        } catch (e: PeerRefused) {
            throw ApiError.conflict("The standby couldn't take over: ${e.message}")
        } catch (e: IOException) {
            throw ApiError.conflict("The standby didn't answer, so it can't take over now. Check it's running and reachable.")
        }
        // Normally told already; if that was lost, asked.
        if (local.role == HaRole.MAIN) heartbeat()
    }

    /** The main's admin asked this standby to take over. */
    suspend fun takeOver(by: String) = promote("$by (on the main)", force = false)

    suspend fun setPaused(by: String, paused: Boolean) {
        if (local.role == HaRole.ALONE) throw ApiError.conflict("This server isn't paired")
        if (local.paused == paused) return
        save { it.copy(paused = paused) }
        lastContactAt = clock()
        event(if (paused) HaEventKind.PAUSED else HaEventKind.RESUMED, if (paused) "Paused copying (the standby won't take over while paused)" else "Copying goes on", by)
    }

    suspend fun setSettings(by: String, change: HaSettingsChange, tellPeer: Boolean = true) {
        val wait = change.failoverWaitMinutes?.let {
            if (it !in 2..1440) throw ApiError.badRequest("The failover wait is 2 minutes to a day")
            it * 60_000L
        }
        save { it.copy(failoverWaitMs = wait ?: it.failoverWaitMs, autoFailover = change.autoFailover ?: it.autoFailover) }
        lastContactAt = maxOf(lastContactAt, clock() - local.failoverWaitMs / 2)
        if (tellPeer && local.pairId != null) {
            runCatching { request("POST", "/api/replication/settings", encode(PeerSettings.serializer(), PeerSettings(local.failoverWaitMs, local.autoFailover)).toByteArray(), 10_000) }
        }
        event(HaEventKind.SETTINGS, "Failover: ${if (local.autoFailover) "after ${local.failoverWaitMs / 60_000} minutes without the main" else "only by hand"}", by)
    }

    suspend fun peerSettings(p: PeerSettings) {
        if (p.failoverWaitMs !in 120_000L..86_400_000L) throw ApiError.badRequest("Out of range")
        save { it.copy(failoverWaitMs = p.failoverWaitMs, autoFailover = p.autoFailover) }
    }

    /** Back to a server on its own (the other server is told, and does the same). Nothing is deleted. */
    suspend fun unpair(by: String?, tellPeer: Boolean = true) {
        if (local.role == HaRole.ALONE) throw ApiError.conflict("This server isn't paired")
        if (tellPeer) runCatching { request("POST", "/api/replication/unpaired", "{}".toByteArray(), 10_000) }
        val peer = local.peerUrl
        mutex.withLock {
            db.tx {
                ReplTables.drop(this)
                execute("DELETE FROM repl_log")
                execute("DELETE FROM repl_files")
                saveLocal(Local(term = local.term, failoverWaitMs = local.failoverWaitMs, autoFailover = local.autoFailover))
            }
        }
        handingOverUntil = null
        tableCache = null
        cryptoCache = null
        filesPending.clear()
        withContext(Dispatchers.IO) { copiesDir().listFiles().orEmpty().forEach { it.delete() } }
        event(HaEventKind.UNPAIRED, "Unpaired from $peer: this server is on its own now", by ?: if (!tellPeer) "the other server" else null)
    }

    suspend fun status(): HaStatus {
        val s = local
        val now = clock()
        val (last, logCount) = db.tx { lastSeq() to long("SELECT COUNT(*) FROM repl_log") }
        val (events, reports) = db.tx { readList("ha.events", HaEvent.serializer()) to readList("ha.reports", HaReconcileReport.serializer()) }
        val state = when (s.role) {
            HaRole.ALONE -> HaState.ALONE
            HaRole.MAIN -> when {
                handingOver -> HaState.HANDING_OVER
                s.problemCode == "unpaired" -> HaState.PAIRING_LOST
                s.paused -> HaState.PAUSED
                now - lastContactAt > 2 * 60_000L -> HaState.STANDBY_AWAY
                else -> HaState.MAIN
            }
            HaRole.STANDBY -> when {
                s.paused -> HaState.PAUSED
                s.problemCode == "version" -> HaState.VERSION_MISMATCH
                s.problemCode == "unpaired" -> HaState.PAIRING_LOST
                s.divergedAfter != null -> HaState.RECONCILING
                s.needsCopy || !s.synced -> HaState.COPYING
                away != null -> HaState.MAIN_AWAY
                s.applied < mainSeq -> HaState.CATCHING_UP
                else -> HaState.IN_SYNC
            }
        }
        val lastSeqShown = if (s.role == HaRole.MAIN) last else mainSeq
        val applied = if (s.role == HaRole.MAIN) standbyAck else s.applied
        val problem = s.problem ?: when (state) {
            HaState.MAIN_AWAY -> "The main hasn't answered since ${java.time.Instant.ofEpochMilli(lastContactAt)} (${away ?: ""})"
            HaState.STANDBY_AWAY -> "The standby hasn't been in touch since ${java.time.Instant.ofEpochMilli(lastContactAt)}"
            else -> null
        }
        return HaStatus(
            role = s.role, term = s.term, state = state, problem = problem,
            thisUrl = s.thisUrl, peerUrl = s.peerUrl, pairedAt = s.pairedAt,
            schema = schemaVersion, version = Services.version, keyId = Backups.keyId(box),
            lastSeq = lastSeqShown, appliedSeq = applied, lagChanges = (lastSeqShown - applied).coerceAtLeast(0),
            lagSeconds = if (s.role == HaRole.STANDBY && s.applied < mainSeq) ((now - (caughtUpAt ?: s.pairedAt ?: now)) / 1000).coerceAtLeast(0) else 0,
            lastContactAt = if (s.role == HaRole.ALONE) null else lastContactAt,
            logChanges = logCount, failoverWaitMinutes = (s.failoverWaitMs / 60_000).toInt(), autoFailover = s.autoFailover,
            failoverAt = failoverAt(), paused = s.paused,
            copy = s.copy?.let { HaCopyProgress(it.received, it.size) },
            filesPending = filesPending.size, allowHttp = config.allowHttp,
            reports = reports, events = events.take(50),
        )
    }

    // ---- Running ----

    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            while (isActive) {
                val again = try {
                    step()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("High availability round failed: {}", e.message ?: e.javaClass.simpleName)
                    false
                }
                delay(if (again) 50 else if (local.role == HaRole.MAIN) 5_000 else 3_000)
            }
        }
    }

    fun stop() = scope.cancel()

    companion object {
        const val DEFAULT_WAIT_MS = 10 * 60_000L
        const val CODE_MS = 10 * 60_000L

        /** Changes kept for a standby that hasn't asked for them, at most. */
        const val KEEP_MS = 7 * 24 * 3_600_000L
        const val BATCH = 2_000
        const val BATCH_BYTES = 8L * 1024 * 1024
        const val MAX_CHUNK = 16 * 1024 * 1024
        const val POLL_MS = 250L
        const val FILE_SYNC_MS = 3_600_000L

        /** Tables whose rows don't change how anyone's days are worked out. */
        val NOT_DAYS = setOf(
            "sessions", "key_wraps", "key_requests", "access_events", "password_resets", "record_pending", "webhook_deliveries",
            "ai_audit", "reminders_sent", "push_subscriptions", "webhooks", "digests", "health_alerts", "record_directory",
            "ai_insights",
        )

        private val COPY_FILE = Regex("""copy-([A-Za-z0-9]+)-(\d+)\.db""")
        private val PHOTO = Regex("photos/[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+")

        const val KEY_MISMATCH =
            "The two servers have different keys, so they can't be paired: both must use the same secret.key (or the same " +
                "secret.key.sealed and SAMH_KEY_FILE). On the standby: stop it, move its data folder aside, make a new empty one with a " +
                "copy of the main's secret.key in it (readable only by the server's user), start it, and pair again. The key itself is " +
                "never sent between the servers."

        const val MAIN_UNREACHABLE =
            "The main didn't answer, so it couldn't hand over. Promote anyway? Changes it took that haven't reached this server " +
                "yet are merged when it's back."

        fun versionText(theirs: Int, version: String?) =
            "The other server runs ${version?.let { "version $it, " } ?: ""}database schema $theirs; this one runs version ${Services.version}, " +
                "schema ${Schema.version}. Update both to the same version."
    }
}

@Serializable
data class TakeOver(val by: String)
