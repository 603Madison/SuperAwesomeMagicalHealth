package com.health.server.keys

import com.health.api.OwnKeyProgress
import com.health.api.OwnKeyState
import com.health.server.Services
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Re-seals one person's sealed rows and photo files from the server's key to their own (turning
 * it on), or back (turning it off), in the background, with their key in hand:
 *
 * - a batch of rows at a time, each in one transaction;
 * - each value re-sealed, then opened again and compared with what it was before it's written;
 * - written only if the row still holds what was read (a change made meanwhile is already sealed
 *   the new way, by [PersonalBox]);
 * - nothing is deleted or overwritten before its new form is checked; a photo's file is written
 *   beside it, checked, then moved over it in one step;
 * - each value says which key it's under, so a run stopped anywhere (a crash, a restart, the key
 *   leaving memory) goes on where it was the next time, and the progress is a count.
 */
class KeyMigration(private val services: Services) {
    private val log = LoggerFactory.getLogger("samh.keys")
    private val db get() = services.db

    /** Rows per transaction. */
    var batchSize = 200

    /** Tests: fails (as a crash would) once this many batches have been written. */
    @Volatile var failAfterBatches: Int? = null

    private val locks = ConcurrentHashMap<String, Mutex>()

    /** A sealed column of a person's rows, and what each value is bound to. */
    class Spec(
        val table: String,
        val column: String,
        /** The columns that find the row (with user_id). */
        val keys: List<String>,
        /** More of the WHERE clause (" AND …"). */
        val extra: String = "",
        val context: (userId: String, keys: List<String>) -> String,
    )

    companion object {
        /** Everything sealed per person, and how each is bound (as each store seals it). */
        val SPECS: List<Spec> = listOf(
            Spec("entries", "data", listOf("id")) { u, k -> "entry:$u:${k[0]}" },
            Spec("medications", "data", listOf("id")) { u, k -> "medication:$u:${k[0]}" },
            Spec("supplies", "data", listOf("id")) { u, k -> "supply:$u:${k[0]}" },
            Spec("user_settings", "data", listOf("key"), " AND " + UserSettingsKeys.PERSONAL_SQL) { u, k ->
                if (k[0] == UserSettingsKeys.AI_CONSENT) "user:$u:ai.consent" else "settings:$u:${k[0]}"
            },
            Spec("record_connections", "data", listOf("id")) { u, k -> "record-connection:$u:${k[0]}" },
            Spec("record_items", "data", listOf("id")) { u, k -> "record-item:$u:${k[0]}" },
            Spec("record_claims", "data", listOf("id")) { u, k -> "record-claim:$u:${k[0]}" },
            Spec("health_alerts", "data", listOf("id")) { u, k -> "alert:$u:${k[0]}" },
            Spec("access_events", "data", listOf("id")) { u, k -> "access:$u:${k[0]}" },
            Spec("digests", "data", listOf("week")) { u, k -> "digest:$u:${k[0]}" },
            Spec("webhooks", "secret", listOf("id")) { u, k -> "webhook:$u:${k[0]}" },
            Spec("ai_audit", "data", listOf("id")) { u, _ -> "ai_audit:$u" },
            Spec("ai_insights", "data", listOf("id")) { u, k -> "ai_insight:$u:${k[0]}" },
            Spec("sessions", "meta", listOf("id")) { _, k -> "session:${k[0]}" },
            // A photo's files are re-sealed before its details (see [photos]).
            Spec("photos", "data", listOf("id")) { u, k -> "photo:$u:${k[0]}:meta" },
        )

        private fun personalSql(column: String) = "($column LIKE 'u1:%' OR $column LIKE 'p1:%')"
    }

    /** Re-seals [userId]'s data the way their key's state says, until none is left; then finishes turning it on or off. */
    suspend fun run(userId: String) = locks.computeIfAbsent(userId) { Mutex() }.withLock {
        var batches = 0
        while (true) {
            val state = services.vault.state(userId)
            val toPersonal = when (state) {
                OwnKeyState.TURNING_ON -> true
                OwnKeyState.TURNING_OFF -> false
                else -> return@withLock
            }
            var changed = 0
            var stuck = 0
            if (state == OwnKeyState.TURNING_OFF || state == OwnKeyState.TURNING_ON) {
                photos(userId, toPersonal) { batches++; checkFail(batches) }.let { (c, s) -> changed += c; stuck += s }
            }
            for (spec in SPECS) {
                val (c, s) = pass(userId, spec, toPersonal) { batches++; checkFail(batches) }
                changed += c
                stuck += s
                // Turned the other way meanwhile: start again that way.
                if (services.vault.state(userId) != state) break
            }
            if (services.vault.state(userId) != state) continue
            if (stuck > 0) {
                log.warn("Re-sealing left {} sealed values that couldn't be opened", stuck)
                if (!toPersonal) return@withLock // never drop the key while anything is still under it
            }
            if (toPersonal) services.keys.finishOn(userId)
            else if (remaining(userId, toPersonal = false) == 0) services.keys.finishOff(userId)
            return@withLock
        }
    }

    private fun checkFail(batches: Int) {
        failAfterBatches?.let { if (batches >= it) throw IllegalStateException("Stopped for a test after $batches batches") }
    }

    private fun needs(column: String, toPersonal: Boolean) = if (toPersonal) "NOT ${personalSql(column)}" else personalSql(column)

    /** One column's rows, re-sealed a batch at a time. Returns how many changed, and how many couldn't be opened. */
    private suspend fun pass(userId: String, spec: Spec, toPersonal: Boolean, afterBatch: () -> Unit): Pair<Int, Int> {
        val personal = services.personal
        val server = personal.server
        var after = Long.MIN_VALUE
        var changed = 0
        var stuck = 0
        while (true) {
            val dek = if (toPersonal) (Keys.dek(userId) ?: throw KeyLocked(userId)) else null
            val cols = spec.keys.joinToString(", ")
            val count = db.tx {
                val rows = query(
                    "SELECT rowid AS r, $cols, ${spec.column} AS v FROM ${spec.table} WHERE user_id = ? AND ${spec.column} IS NOT NULL " +
                        "AND ${needs(spec.column, toPersonal)}${spec.extra} AND rowid > ? ORDER BY rowid LIMIT ?",
                    userId, after, batchSize,
                ) { row -> Triple(row.long("r"), spec.keys.map { row.string(it) }, row.string("v")) }
                for ((rowid, keys, value) in rows) {
                    after = rowid
                    val context = spec.context(userId, keys)
                    val plain = try {
                        personal.open(userId, value, context).toByteArray()
                    } catch (e: KeyLocked) {
                        throw e
                    } catch (e: Exception) {
                        stuck++
                        continue
                    }
                    val next = if (toPersonal) PersonalBox.sealPersonal(dek!!, plain, context) else server.seal(String(plain), context)
                    // Checked before it's written: opened again, it must be exactly what was there.
                    val back = if (toPersonal) personal.open(userId, next, context).toByteArray() else server.open(next, context).toByteArray()
                    check(KeyCrypto.same(plain, back)) { "A re-sealed value didn't open to what it was" }
                    KeyCrypto.wipe(plain, back)
                    val where = spec.keys.joinToString(" AND ") { "$it = ?" }
                    changed += update(
                        "UPDATE ${spec.table} SET ${spec.column} = ? WHERE user_id = ? AND $where AND ${spec.column} = ?",
                        next, userId, *keys.toTypedArray(), value,
                    )
                }
                rows.size
            }
            if (count == 0) break
            afterBatch()
            if (count < batchSize) break
        }
        return changed to stuck
    }

    /** The person's photo files (picture and thumbnail): re-sealed beside each, checked, then moved over it. */
    private suspend fun photos(userId: String, toPersonal: Boolean, afterBatch: () -> Unit): Pair<Int, Int> {
        val personal = services.personal
        val rows = db.tx {
            query("SELECT id, file, thumb FROM photos WHERE user_id = ? AND ${needs("data", toPersonal)} ORDER BY rowid", userId) {
                Triple(it.string("id"), it.string("file"), it.string("thumb"))
            }
        }
        val folder = services.photos.folderOf(userId)
        var changed = 0
        var stuck = 0
        rows.chunked(batchSize.coerceAtMost(50)).forEach { chunk ->
            for ((id, file, thumb) in chunk) {
                for ((name, part) in listOf(file to "image", thumb to "thumb")) {
                    val target = File(folder, name)
                    val result = withContext(Dispatchers.IO) { resealFile(userId, target, "photo:$userId:$id:$part", toPersonal, personal) }
                    if (result == null) stuck++ else if (result) {
                        changed++
                        services.ha.fileChanged(listOf(services.photos.pathOf(userId, name)))
                    }
                }
            }
            afterBatch()
        }
        return changed to stuck
    }

    /** True: re-sealed; false: already as wanted (or no file); null: couldn't be opened. */
    private fun resealFile(userId: String, file: File, context: String, toPersonal: Boolean, personal: PersonalBox): Boolean? {
        if (!file.isFile) return false
        val sealed = file.readBytes()
        if (PersonalBox.isPersonalBytes(sealed) == toPersonal) return false
        val plain = try {
            personal.openBytes(userId, sealed, context)
        } catch (e: KeyLocked) {
            throw e
        } catch (e: Exception) {
            return null
        }
        val next = if (toPersonal) PersonalBox.MAGIC + KeyCrypto.seal(Keys.dek(userId) ?: throw KeyLocked(userId), plain, context)
        else personal.server.sealBytes(plain, context)
        // Not "*.sealed": a backup made meanwhile never picks up a half-written copy.
        val temp = File(file.parentFile, file.name + ".rekey")
        try {
            temp.writeBytes(next)
            FileChannel.open(temp.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
            val written = temp.readBytes()
            val back = personal.openBytes(userId, written, context)
            check(KeyCrypto.same(plain, back)) { "A re-sealed photo didn't open to what it was" }
            KeyCrypto.wipe(back)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
            KeyCrypto.wipe(plain)
        }
        return true
    }

    /** Values still to re-seal for [userId] the way [toPersonal] says (photo files counted with their details). */
    suspend fun remaining(userId: String, toPersonal: Boolean): Int = db.tx {
        SPECS.sumOf { spec ->
            long("SELECT COUNT(*) FROM ${spec.table} WHERE user_id = ? AND ${spec.column} IS NOT NULL AND ${needs(spec.column, toPersonal)}${spec.extra}", userId).toInt()
        }
    }

    suspend fun progress(userId: String, state: OwnKeyState): OwnKeyProgress {
        val toPersonal = state != OwnKeyState.TURNING_OFF
        val total = db.tx {
            SPECS.sumOf { spec -> long("SELECT COUNT(*) FROM ${spec.table} WHERE user_id = ? AND ${spec.column} IS NOT NULL${spec.extra}", userId).toInt() }
        }
        val left = remaining(userId, toPersonal)
        return OwnKeyProgress(total - left, total)
    }
}

/** Which of a person's settings are theirs alone (under their own key) and which the server needs without it. */
object UserSettingsKeys {
    /** AI consent, kept in user_settings by ai/AiStore.kt with its own binding. */
    const val AI_CONSENT = "ai.consent"

    /**
     * Kept with the server's key even for someone with their own key, because the server needs
     * them before or without it: Security's (two-factor, automatic sign-out, the first-run notice;
     * read at sign-in), the ways out they paused (checked before anything leaves, fail-closed),
     * which device to use for a reading (it decides the days kept in day_cache, which aren't sealed
     * yet), how the screens are arranged (so a locked sign-in still lays them out), and whether
     * they turned on the assistant's insights and data checks ([AI_INSIGHTS]: three switches, read
     * by the scheduler to know whose turn it is; what's noticed is sealed under their key).
     */
    fun server(key: String): Boolean = key.startsWith("security.") || key.startsWith("privacy.") || key == "devices.choices" || key == "layout" || key == AI_INSIGHTS

    /** The insights' switches (ai/Insights.kt). */
    const val AI_INSIGHTS = "ai.insights"

    /** [server]'s opposite as SQL, for re-sealing. */
    const val PERSONAL_SQL = "key NOT LIKE 'security.%' AND key NOT LIKE 'privacy.%' AND key NOT IN ('devices.choices', 'layout', 'ai.insights')"
}
