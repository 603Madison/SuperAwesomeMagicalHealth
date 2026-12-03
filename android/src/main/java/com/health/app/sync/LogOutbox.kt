package com.health.app.sync

import com.health.api.TimelineKind
import com.health.app.attempt
import com.health.app.data.Sealer
import com.health.app.net.LockedException
import com.health.app.net.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * One thing the person logged, waiting to be sent: the request itself ([method] [path] with
 * [body]), the key it goes with ([id], made on the phone when it was logged: the server's
 * Idempotency-Key, so sending it again never makes it twice), and what Today shows of it meanwhile.
 */
@Serializable
data class QueuedLog(
    val id: String = newId(),
    val method: String,
    val path: String,
    val body: String? = null,
    /** How Today's day shows it while it waits. */
    val kind: TimelineKind = TimelineKind.OTHER,
    val title: String,
    val detail: String? = null,
    /** When it happened. */
    val at: Long,
    /** The person's day it's on ("2026-11-20"). */
    val date: String,
    val queuedAt: Long = at,
) {
    companion object {
        /** A key the server takes (16–100 letters, digits, - or _): a random UUID's 32 hex digits. */
        fun newId(): String = UUID.randomUUID().toString().replace("-", "")
    }
}

/** How a flush went: how many were sent, how many still wait, and why it stopped (null: nothing left). */
data class LogFlush(val sent: Int, val waiting: Int, val stopped: LogOutbox.Stop?)

/**
 * What the person logged with no connection (or before it was sent), kept on the phone in the
 * order it was logged, under its account (one account's never goes to another), and sent in that
 * order once the server can be reached, through the app's client (the HA router sends changes to
 * the main). It extends the device batches' and doses' outboxes:
 *
 * - each is sent with its own key, so a retry after a timeout never makes it twice;
 * - it stops at the first that can't go now and keeps the rest in order: offline, the server down,
 *   a standby (409) the router couldn't send on to a main, one "still being saved", or this sign-in
 *   locked with the person's own key (423): what's logged waits until it's unlocked;
 * - one the server itself refuses as wrong (its own 400, 404 or 422) is dropped so it can't hold up
 *   the rest, and the person is told.
 *
 * Kept sealed with the phone's keystore where it can be ([sealer]); where it can't, kept as the
 * other outboxes are (in the app's private storage), so nothing logged is ever lost.
 */
class LogOutbox(
    private val dir: File,
    private val sealer: Sealer? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val folders = AccountFolders(dir)
    private val json = Json { ignoreUnknownKeys = true }
    private val sending = Mutex()

    private val _pending = MutableStateFlow<List<QueuedLog>>(emptyList())

    /** What the account last looked at ([refresh]) has waiting, oldest first: Today shows them as "waiting to send". */
    val pending: StateFlow<List<QueuedLog>> = _pending.asStateFlow()

    /** Why a flush stopped. */
    enum class Stop { UNREACHABLE, STANDBY, LOCKED }

    init {
        dir.mkdirs()
    }

    private fun name(stamp: Long, n: Int, sealed: Boolean) = String.format(java.util.Locale.ROOT, "%013d-%04d.%s", stamp, n, if (sealed) "sealed" else "json")

    private fun filesOf(account: String): List<File> =
        folders.of(account).listFiles { f -> f.isFile && (f.name.endsWith(".json") || f.name.endsWith(".sealed")) }.orEmpty().sortedBy { it.name }

    /** Keeps [item] for [account], after everything already waiting. */
    @Synchronized
    fun add(account: String, item: QueuedLog) {
        val folder = folders.of(account).apply { mkdirs() }
        val text = json.encodeToString(QueuedLog.serializer(), item)
        val sealed = sealer?.seal(text.toByteArray(Charsets.UTF_8))
        // After the newest kept: the clock may have gone back, and the order is the order logged.
        val stamp = maxOf(clock(), filesOf(account).lastOrNull()?.name?.substringBefore('-')?.toLongOrNull() ?: 0L)
        var n = 0
        while (File(folder, name(stamp, n, true)).exists() || File(folder, name(stamp, n, false)).exists()) n++
        val file = File(folder, name(stamp, n, sealed != null))
        val temp = File(folder, file.name + ".tmp")
        if (sealed != null) temp.writeBytes(sealed) else temp.writeText(text)
        if (!temp.renameTo(file)) {
            temp.delete()
            error("Couldn't keep that on the phone")
        }
        refresh(account)
    }

    private fun read(file: File): QueuedLog? = attempt {
        val text = if (file.name.endsWith(".sealed")) {
            String(sealer?.open(file.readBytes()) ?: error("Can't open"), Charsets.UTF_8)
        } else file.readText()
        json.decodeFromString(QueuedLog.serializer(), text)
    }.getOrNull()

    /** [account]'s waiting items, oldest first. */
    @Synchronized
    fun items(account: String): List<QueuedLog> = filesOf(account).mapNotNull(::read)

    fun size(account: String?): Int = account?.let { filesOf(it).size } ?: 0

    /** [pending] follows [account]'s (null: signed out, nothing). */
    @Synchronized
    fun refresh(account: String?) {
        _pending.value = account?.let(::items).orEmpty()
    }

    /**
     * Sends [account]'s waiting items with [send], oldest first, one at a time (a second flush
     * meanwhile waits for this one). [dropped] is told of one the server refused as wrong.
     */
    suspend fun flush(account: String, send: suspend (QueuedLog) -> Unit, dropped: (QueuedLog, String) -> Unit = { _, _ -> }): LogFlush = sending.withLock {
        var sent = 0
        var stopped: Stop? = null
        for (file in synchronized(this) { filesOf(account) }) {
            val item = read(file)
            if (item == null) {
                // A file that can't be read (its key gone with a reset phone): nothing can be sent of it.
                file.delete()
                continue
            }
            try {
                send(item)
                file.delete()
                sent++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val why = stopOf(e)
                if (why != null) {
                    stopped = why
                    break
                }
                file.delete()
                dropped(item, e.message ?: "The server didn't take it")
            }
        }
        refresh(account)
        LogFlush(sent, size(account), stopped)
    }

    /** Forgets what [account] has waiting (signing out when the person asks). */
    @Synchronized
    fun clear(account: String) {
        folders.clear(account)
        refresh(null)
    }

    companion object {
        /** The server's own answers that mean an item itself is wrong: only these drop one. */
        val REFUSED = setOf(400, 404, 422)

        /** Why sending stops at [e] and keeps the rest (null: the server refused this one as wrong, so it's dropped). */
        fun stopOf(e: Exception): Stop? = when {
            e is LockedException -> Stop.LOCKED
            e is ServerException && e.fromServer && e.code == 409 -> Stop.STANDBY
            e is ServerException && e.fromServer && e.code in REFUSED -> null
            else -> Stop.UNREACHABLE
        }
    }
}
