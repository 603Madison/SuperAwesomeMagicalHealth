package com.health.server.db

import com.health.server.ApiError
import com.health.server.ServerConfig
import com.health.server.util.Random
import com.health.server.util.SecretBox
import com.health.server.util.hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** What's in a backup, beside it in `backup.json` (nothing in it is personal). */
@Serializable
data class BackupManifest(
    val format: String = FORMAT,
    val version: Int = 1,
    val server: String = "",
    val createdAt: Long = 0,
    /** The database's schema version (its user_version). */
    val schema: Long = 0,
    val cipher: String = DatabaseCipher.NAME,
    /** Which key opens it: a short value derived from the key, which tells nothing about the key itself. */
    val keyId: String = "",
    val photos: Int = 0,
) {
    companion object {
        const val FORMAT = "samh-backup"
    }
}

/**
 * Admin › Security › Download an encrypted backup: one zip of the whole server's data, which only
 * this server's key opens, and the key isn't in it. Inside: `samh.db` (a consistent copy of the
 * database, encrypted like the one in use, even if that one isn't yet), `photos/` (the sealed photo
 * files as they are) and `backup.json`. Left out: the key (`secret.key`, kept apart), and
 * `usda-foods.db` (USDA's public list, downloaded again).
 *
 * Restoring is `samh-server restore-backup <file>` into a data folder that has only the key.
 */
class Backups(
    private val dataDir: File,
    private val db: Database,
    private val box: SecretBox,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A copy made and checked, ready to stream. Delete it once sent. */
    class Prepared(val file: File, val manifest: BackupManifest, val name: String, private val photos: List<File>, private val dataDir: File) {
        fun writeTo(out: OutputStream) {
            ZipOutputStream(out.buffered(1 shl 16)).apply {
                // Everything in it is encrypted already: compressing would only cost time.
                setLevel(Deflater.NO_COMPRESSION)
                putNextEntry(ZipEntry(MANIFEST))
                write(json.encodeToString(BackupManifest.serializer(), manifest).toByteArray())
                closeEntry()
                putNextEntry(ZipEntry(DATABASE))
                file.inputStream().use { it.copyTo(this, 1 shl 16) }
                closeEntry()
                photos.forEach { photo ->
                    if (!photo.isFile) return@forEach
                    putNextEntry(ZipEntry(photo.relativeTo(dataDir).invariantSeparatorsPath))
                    photo.inputStream().use { it.copyTo(this, 1 shl 16) }
                    closeEntry()
                }
                finish()
                flush()
            }
        }

        fun delete() {
            file.delete()
            File(file.path + "-journal").delete()
        }
    }

    /** Makes the encrypted copy of the database (in the data folder) and lists the photos. */
    suspend fun prepare(version: String): Prepared {
        val dbFile = File(dataDir, "samh.db")
        val needed = (if (dbFile.exists()) dbFile.length() else 0L) + 32L * 1024 * 1024
        if (dataDir.usableSpace in 1 until needed) throw ApiError.conflict("There isn't room in the data folder for a backup: it needs about ${needed / (1024 * 1024)} MB free")
        val file = File(dataDir, "backup-${Random.token(9)}.db.tmp")
        val key = box.derive(ServerKeys.DATABASE_KEY_PURPOSE)
        try {
            withContext(Dispatchers.IO) { Shred.createPrivate(file) }
            db.vacuumInto(DatabaseCipher.uri(file, key))
            val schema = withContext(Dispatchers.IO) {
                DatabaseCipher.connectChecked(file.path, key).use { copy ->
                    // A pairing (high availability) belongs to the running server, not to a backup: a restored
                    // copy starts on its own, and is paired again by hand if wanted.
                    copy.createStatement().use { s ->
                        val triggers = s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'repl\\_%' ESCAPE '\\'").use { r ->
                            buildList { while (r.next()) add(r.getString(1)) }
                        }
                        triggers.forEach { s.execute("DROP TRIGGER IF EXISTS \"${it.replace("\"", "\"\"")}\"") }
                        for (table in listOf("repl_log", "repl_state", "repl_files")) {
                            if (s.executeQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$table'").use { it.next() }) s.execute("DELETE FROM $table")
                        }
                    }
                    val check = copy.createStatement().use { s -> s.executeQuery("PRAGMA quick_check").use { r -> r.next(); r.getString(1) } }
                    if (check != "ok") throw ApiError.conflict("The database's copy didn't pass SQLite's check, so no backup was made")
                    copy.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { r -> r.next(); r.getLong(1) } }
                }
            }
            val photos = withContext(Dispatchers.IO) { File(dataDir, "photos").walkTopDown().filter { it.isFile && it.name.endsWith(".sealed") }.toList() }
            val now = clock()
            val manifest = BackupManifest(server = version, createdAt = now, schema = schema, keyId = keyId(box), photos = photos.size)
            val day = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate()
            return Prepared(file, manifest, "samh-backup-$day.zip", photos, dataDir)
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger("samh")
        private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        const val MANIFEST = "backup.json"
        const val DATABASE = "samh.db"
        private val PHOTO = Regex("photos/[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+")

        /** What a restore leaves free in the data folder, at least. */
        private const val SPARE_BYTES = 64L * 1024 * 1024

        /** A sealed photo is a picture of at most 20 MB: far more than that isn't one. */
        private const val MAX_PHOTO_BYTES = 64L * 1024 * 1024
        private const val MAX_PHOTOS = 1_000_000

        /** Which key a backup needs, without telling anything about the key. */
        fun keyId(box: SecretBox): String = box.derive("samh backup key id").copyOf(8).hex()

        /**
         * `samh-server restore-backup <file>`: puts a backup in place, in a data folder that has
         * this server's key and no database yet (nothing is ever overwritten). The database is
         * checked to open with the key, and to pass SQLite's integrity check, before it's moved in.
         */
        fun restore(config: ServerConfig, zip: File): String {
            val dataDir = config.dataDir
            val files = DatabaseFiles(dataDir)
            if (!zip.isFile) throw StartupError("There's no file at ${zip.path}.")
            if (DatabaseCipher.format(files.db) != DatabaseCipher.Format.NONE || files.unencrypted.exists()) {
                throw StartupError(
                    "${dataDir.path} already has a database (samh.db). Restore into a data folder that has only this server's key " +
                        "(secret.key, or secret.key.sealed), so nothing is overwritten. Nothing was changed.",
                )
            }
            val photosDir = File(dataDir, "photos")
            if (photosDir.walkTopDown().any { it.isFile }) throw StartupError("${photosDir.path} already has files in it. Nothing was changed.")
            val keys = Keys.load(dataDir, config.externalKey, databaseEncrypted = true)
            ZipFile(zip).use { z ->
                val manifest = z.getEntry(MANIFEST)?.let { entry -> z.getInputStream(entry).use { runCatching { json.decodeFromString(BackupManifest.serializer(), it.readBytes().decodeToString()) }.getOrNull() } }
                if (manifest == null || manifest.format != BackupManifest.FORMAT) throw StartupError("${zip.name} isn't a SuperAwesomeMagicalHealth backup.")
                if (manifest.keyId != keyId(keys.box)) {
                    throw StartupError("${zip.name} was made with a different key: put that server's secret.key (or secret.key.sealed and its SAMH_KEY_FILE) in the data folder. Nothing was changed.")
                }
                val entry = z.getEntry(DATABASE) ?: throw StartupError("${zip.name} has no database in it.")
                val photoEntries = z.entries().asSequence().filter { it.name.startsWith("photos/") && !it.isDirectory }.toList()
                photoEntries.firstOrNull { !PHOTO.matches(it.name) || ".." in it.name }?.let {
                    throw StartupError("${zip.name} has an unexpected file in it (${it.name}). Nothing was changed.")
                }
                if (photoEntries.size > MAX_PHOTOS) throw StartupError("${zip.name} has more files in it than a backup would. Nothing was changed.")
                // However big the zip says its files are: what's written is counted, so a crafted one
                // can't fill the disk (what was written is taken away again).
                var room = dataDir.usableSpace - SPARE_BYTES
                fun copy(from: java.util.zip.ZipEntry, to: File, max: Long) {
                    z.getInputStream(from).use { input ->
                        to.outputStream().use { out ->
                            val buffer = ByteArray(1 shl 16)
                            var written = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                written += n
                                room -= n
                                if (room < 0) throw StartupError("${zip.name} holds more than there's room for in ${dataDir.path} (${from.name}). Nothing was changed.")
                                if (written > max) throw StartupError("${zip.name} holds more than a backup would (${from.name}). Nothing was changed.")
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                }
                val restoring = File(dataDir, "samh.db.restoring")
                val restored = mutableListOf<File>()
                var done = false
                restoring.delete()
                Shred.createPrivate(restoring)
                try {
                    copy(entry, restoring, Long.MAX_VALUE)
                    Shred.sync(restoring)
                    DatabaseCipher.connectChecked(restoring.path, keys.databaseKey).use { copy ->
                        val check = copy.createStatement().use { s -> s.executeQuery("PRAGMA integrity_check").use { r -> r.next(); r.getString(1) } }
                        if (check != "ok") throw StartupError("The backup's database didn't pass SQLite's integrity check. Nothing was changed.")
                    }
                    // The photo files are sealed already: they go back as they are.
                    photoEntries.forEach { photo ->
                        val target = File(dataDir, photo.name)
                        // Only ever inside the data folder's photos/ (the names were checked above, too).
                        if (!target.canonicalPath.startsWith(photosDir.canonicalPath + File.separator)) {
                            throw StartupError("${zip.name} has an unexpected file in it (${photo.name}). Nothing was changed.")
                        }
                        target.parentFile.mkdirs()
                        restored += target
                        copy(photo, target, MAX_PHOTO_BYTES)
                    }
                    val photos = photoEntries.size
                    for (sidecar in files.sidecars(restoring)) sidecar.delete()
                    Files.move(restoring.toPath(), files.db.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    Shred.syncFolder(dataDir)
                    log.info("Restored a backup from {} ({} photos)", Instant.ofEpochMilli(manifest.createdAt), photos)
                    done = true
                    return "Restored the backup from ${Instant.ofEpochMilli(manifest.createdAt)} (made by server ${manifest.server}, with $photos photos) into ${dataDir.path}. Start the server."
                } finally {
                    restoring.delete()
                    if (!done) restored.forEach { it.delete() }
                }
            }
        }
    }
}
