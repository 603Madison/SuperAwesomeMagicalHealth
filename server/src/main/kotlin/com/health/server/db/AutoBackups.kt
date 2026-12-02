package com.health.server.db

import com.health.api.ApiJson
import com.health.server.ApiError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** How often automatic backups are made: never (every new server's choice), each night, or once a week. */
@Serializable
enum class BackupEvery { OFF, DAILY, WEEKLY }

/** Admin › Security › Back up automatically (`PUT /api/admin/backups`). A blank [folder] is `<data>/backups`. */
@Serializable
data class BackupSchedule(
    val every: BackupEvery = BackupEvery.OFF,
    val keep: Int = 7,
    val folder: String = "",
)

/** `GET /api/admin/backups`: the schedule, and how the last one went (times in ms). Nothing in it is personal. */
@Serializable
data class BackupStatus(
    val schedule: BackupSchedule,
    /** Where they go: [BackupSchedule.folder], or the default under the data folder. */
    val folder: String,
    val defaultFolder: String,
    val running: Boolean = false,
    val lastAt: Long? = null,
    val lastFile: String? = null,
    val lastBytes: Long? = null,
    /** Why the last try didn't make a backup, in plain words; null once one works. */
    val lastError: String? = null,
    val lastErrorAt: Long? = null,
    /** When the next one is due (about), while they're on. */
    val nextAt: Long? = null,
    /** How many of its backups are in the folder now. */
    val kept: Int = 0,
)

/**
 * Automatic encrypted backups (Admin › Security), off until the admin turns them on: the same zip
 * as the download ([Backups]), made at a quiet hour each night or week into a folder (a mounted
 * volume, say), keeping the last [BackupSchedule.keep]. It checks there's room first, writes to a
 * hidden temporary file and renames it into place, and only ever removes its own files
 * (`samh-backup-*.zip`). One at a time; the scheduler asks each minute ([tick]).
 */
class AutoBackups(
    private val dataDir: File,
    private val db: Database,
    private val backups: Backups,
    private val version: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** Free space where the backups go (tests set it). */
    private val freeSpace: (File) -> Long = { it.usableSpace },
) {
    private val log = LoggerFactory.getLogger("samh.backups")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = Mutex()

    @Volatile
    private var job: Job? = null

    /** Kept in the settings table: the schedule and how the last one went. */
    @Serializable
    private data class Saved(
        val schedule: BackupSchedule = BackupSchedule(),
        val lastAt: Long? = null,
        val lastFile: String? = null,
        val lastBytes: Long? = null,
        val lastTriedAt: Long? = null,
        val lastError: String? = null,
        val lastErrorAt: Long? = null,
    )

    val defaultFolder: File get() = File(dataDir, "backups")

    private fun folderOf(schedule: BackupSchedule): File = schedule.folder.takeIf { it.isNotBlank() }?.let(::File) ?: defaultFolder

    suspend fun schedule(): BackupSchedule = saved().schedule

    suspend fun status(): BackupStatus {
        val saved = saved()
        val folder = folderOf(saved.schedule)
        return BackupStatus(
            schedule = saved.schedule,
            folder = folder.path,
            defaultFolder = defaultFolder.path,
            running = job?.isActive == true,
            lastAt = saved.lastAt,
            lastFile = saved.lastFile,
            lastBytes = saved.lastBytes,
            lastError = saved.lastError,
            lastErrorAt = saved.lastErrorAt,
            nextAt = nextAt(saved),
            kept = withContext(Dispatchers.IO) { ours(folder).size },
        )
    }

    /** Saves the admin's choice, once the folder is one the server can write to. */
    suspend fun setSchedule(next: BackupSchedule): BackupStatus {
        if (next.keep !in 1..MAX_KEEP) throw ApiError.badRequest("Keep between 1 and $MAX_KEEP backups")
        val folder = next.folder.trim()
        if (folder.isNotEmpty()) {
            if (folder.length > 1024 || folder.any { it.isISOControl() }) throw ApiError.badRequest("That folder's name isn't one the server can use")
            if (!File(folder).isAbsolute) throw ApiError.badRequest("Give the folder's full path, starting with /")
        }
        val schedule = next.copy(folder = folder)
        if (schedule.every != BackupEvery.OFF) {
            withContext(Dispatchers.IO) { writable(folderOf(schedule)) }?.let { throw ApiError.badRequest(it) }
        }
        save { it.copy(schedule = schedule) }
        log.info("Automatic backups: {}", if (schedule.every == BackupEvery.OFF) "off" else "${schedule.every.name.lowercase()}, keeping ${schedule.keep}")
        return status()
    }

    /** Called each minute by the scheduler: starts one in the background when it's due. Never throws. */
    suspend fun tick(now: Long): Boolean {
        val saved = try {
            saved()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Couldn't read the backup schedule: {}", e.message)
            return false
        }
        if (!due(saved, now)) return false
        return start()
    }

    /** Starts one now, in the background; false if one is under way already. */
    fun start(): Boolean {
        if (job?.isActive == true) return false
        job = scope.launch { runOnce() }
        return true
    }

    /** Waits for one under way (tests). */
    suspend fun await() {
        job?.join()
    }

    fun stop() = scope.cancel()

    /**
     * Makes one backup into the folder, then removes the oldest of its own beyond the number kept.
     * Never throws (but for cancelling): what went wrong is kept for Admin, in plain words.
     */
    suspend fun runOnce(): Boolean {
        if (!running.tryLock()) return false
        try {
            val now = clock()
            val schedule = saved().schedule
            val folder = folderOf(schedule)
            return try {
                val (file, bytes) = make(folder, now)
                save { it.copy(lastAt = now, lastFile = file.name, lastBytes = bytes, lastTriedAt = now, lastError = null, lastErrorAt = null) }
                val pruned = withContext(Dispatchers.IO) { prune(folder, schedule.keep) }
                log.info("Made an automatic backup ({} MB){}", bytes / 1_000_000, if (pruned > 0) ", and removed $pruned older" else "")
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val why = (e as? ApiError)?.message ?: (e as? Refusal)?.message
                    ?: "The backup didn't finish (${e.javaClass.simpleName}${e.message?.let { m -> ": ${m.take(160)}" } ?: ""})"
                log.warn("No automatic backup was made: {}", why)
                runCatching { save { it.copy(lastTriedAt = now, lastError = why, lastErrorAt = now) } }
                    .onFailure { log.warn("Couldn't note why the backup failed: {}", it.message) }
                false
            }
        } finally {
            running.unlock()
        }
    }

    private suspend fun make(folder: File, now: Long): Pair<File, Long> {
        withContext(Dispatchers.IO) {
            writable(folder)?.let { throw Refusal(it) }
            // A temporary file left by a backup that never finished (only one runs at a time).
            folder.listFiles { f -> f.isFile && TEMP.matches(f.name) }?.forEach { it.delete() }
            val needed = estimate() + MARGIN
            // On the same disk as the data folder, the database's copy (made first) needs room there too.
            val sameDisk = runCatching { Files.getFileStore(folder.toPath()) == Files.getFileStore(dataDir.toPath()) }.getOrDefault(false)
            val total = needed + if (sameDisk) databaseBytes() else 0
            val free = freeSpace(folder)
            if (free < total) throw Refusal("Not enough free space in ${folder.path}: a backup needs about ${mb(total)}, and ${mb(free)} is free")
        }
        val prepared = backups.prepare(version)
        val name = "samh-backup-${STAMP.format(Instant.ofEpochMilli(now))}.zip"
        val target = File(folder, name)
        val tmp = File(folder, ".$name.tmp")
        try {
            withContext(Dispatchers.IO) {
                tmp.delete()
                Shred.createPrivate(tmp)
                FileOutputStream(tmp).use { out ->
                    prepared.writeTo(out)
                    out.flush()
                    out.fd.sync()
                }
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                Shred.syncFolder(folder)
            }
        } finally {
            withContext(Dispatchers.IO) {
                prepared.delete()
                tmp.delete()
            }
        }
        return target to target.length()
    }

    /** About how big a backup will be: the database and the photos (the zip doesn't compress). */
    private fun estimate(): Long = databaseBytes() + File(dataDir, "photos").walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun databaseBytes(): Long = listOf("samh.db", "samh.db-wal").sumOf { File(dataDir, it).takeIf(File::isFile)?.length() ?: 0L }

    /** Null when the server can make files in [folder] (making it if need be); otherwise why not, in plain words. */
    private fun writable(folder: File): String? {
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return "The server can't make the folder ${folder.path}: check it exists and the server's user may write there"
        if (!Files.isWritable(folder.toPath())) return "The server can't write to ${folder.path}: check the server's user may write there"
        return null
    }

    /** Its own backups in [folder], newest first. */
    private fun ours(folder: File): List<File> =
        folder.listFiles { f -> f.isFile && OURS.matches(f.name) }.orEmpty().sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })

    /** Removes its own backups beyond the newest [keep]; returns how many. */
    private fun prune(folder: File, keep: Int): Int = ours(folder).drop(keep.coerceAtLeast(1)).count { it.delete() }

    private fun due(saved: Saved, now: Long): Boolean {
        val every = saved.schedule.every
        if (every == BackupEvery.OFF || job?.isActive == true) return false
        val at = Instant.ofEpochMilli(now).atZone(zone)
        if (at.hour != QUIET_HOUR) return false
        // Once a night at most, even when it failed (it tries again the next night).
        if (saved.lastTriedAt != null && now - saved.lastTriedAt < 20 * HOUR_MS) return false
        val last = saved.lastAt ?: return true
        return now - last >= period(every) - 2 * HOUR_MS
    }

    /** About when the next one is due: the quiet hour after a period has gone by. */
    private fun nextAt(saved: Saved): Long? {
        val every = saved.schedule.every
        if (every == BackupEvery.OFF) return null
        val now = clock()
        val earliest = maxOf(
            now,
            (saved.lastAt ?: 0L) + period(every) - 2 * HOUR_MS,
            (saved.lastTriedAt ?: 0L) + 20 * HOUR_MS,
        )
        val day = Instant.ofEpochMilli(earliest).atZone(zone).toLocalDate()
        var quiet = day.atTime(QUIET_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        // Its hour that day has gone by: the next night's.
        if (quiet + HOUR_MS <= earliest) quiet = day.plusDays(1).atTime(QUIET_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        return maxOf(quiet, earliest)
    }

    private suspend fun saved(): Saved = db.tx {
        one("SELECT value FROM settings WHERE key = ?", KEY) { it.string("value") }
    }?.let { runCatching { ApiJson.decodeFromString(Saved.serializer(), it) }.getOrNull() } ?: Saved()

    private suspend fun save(change: (Saved) -> Saved) {
        val next = change(saved())
        db.tx { update("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)", KEY, ApiJson.encodeToString(Saved.serializer(), next)) }
    }

    /** A reason meant for the admin as it is. */
    private class Refusal(message: String) : Exception(message)

    companion object {
        private const val KEY = "backups.auto"
        const val MAX_KEEP = 365

        /** Backups start in this hour of the server's day (3 to 4 in the morning). */
        const val QUIET_HOUR = 3
        private const val HOUR_MS = 3_600_000L
        private const val MARGIN = 64L * 1024 * 1024

        /** Its own files: only these are ever removed. */
        val OURS = Regex("""samh-backup-[0-9A-Za-z-]+\.zip""")
        private val TEMP = Regex("""\.samh-backup-[0-9A-Za-z-]+\.zip\.tmp""")
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss").withZone(ZoneOffset.UTC)

        fun period(every: BackupEvery): Long = when (every) {
            BackupEvery.OFF -> Long.MAX_VALUE
            BackupEvery.DAILY -> 24 * HOUR_MS
            BackupEvery.WEEKLY -> 7 * 24 * HOUR_MS
        }

        private fun mb(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${bytes / 1_000_000} MB"
    }
}
