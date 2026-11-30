package com.health.server.db

import com.health.server.ServerConfig
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.Timer
import kotlin.concurrent.timer

/** Admin › Security: how the data is kept on disk. */
@Serializable
data class SecurityStatus(
    val databaseEncrypted: Boolean,
    /** How, when it is. */
    val cipher: String? = null,
    /** Where the key is: "data-folder", "key-file" or "environment"; null for a test database in memory. */
    val keySource: String? = null,
    /** The line Admin shows: "Database encrypted · key from …", or what's wrong. */
    val line: String,
    /** Why the database isn't encrypted yet, and anything else to know. */
    val warnings: List<String> = emptyList(),
    /** The unencrypted copy kept from before encryption, if it's still there: shredded after this time. */
    val unencryptedCopyUntil: Long? = null,
    /** Photos are sealed files under the data folder (always). */
    val photosSealed: Boolean = true,
)

/**
 * The database's files in the data folder, and how a plain database becomes an encrypted one.
 *
 * `samh.db` is the database (encrypted); `-wal` and `-shm` beside it are SQLite's (the WAL's pages
 * are encrypted too; the shm file is an index of it). While a plain database is encrypted, the copy
 * goes to `samh.db.encrypting`; once it's checked, the plain file becomes `samh.db.unencrypted`
 * (kept [KEEP_UNENCRYPTED_MS], then shredded) and the copy becomes `samh.db`.
 */
class DatabaseFiles(val dataDir: File) {
    val db = File(dataDir, "samh.db")
    val encrypting = File(dataDir, "samh.db.encrypting")
    val unencrypted = File(dataDir, "samh.db.unencrypted")
    val lock = File(dataDir, "samh.lock")

    fun sidecars(file: File) = listOf("-wal", "-shm", "-journal").map { File(file.path + it) }
}

/**
 * Encryption at rest: opens the database encrypted, encrypting a plain one from before (only once
 * a copy is made and checked), keeps the plain file a short while, then shreds it.
 */
class AtRest internal constructor(
    private val files: DatabaseFiles?,
    val encrypted: Boolean,
    val keySource: KeySource?,
    private val warnings: List<String>,
    private val clock: () -> Long,
    private val lock: FileLock? = null,
) : AutoCloseable {
    private var shredTimer: Timer? = null

    fun status(): SecurityStatus {
        val until = unencryptedCopyUntil()
        val notes = warnings + listOfNotNull(
            until?.let { "The unencrypted copy from before (samh.db.unencrypted) is kept in case anything's wrong, and shredded after ${java.time.Instant.ofEpochMilli(it)}." },
        )
        return when {
            files == null -> SecurityStatus(false, line = "Database in memory (a test server)", warnings = notes)
            encrypted -> SecurityStatus(
                databaseEncrypted = true,
                cipher = DatabaseCipher.NAME,
                keySource = keySource?.id,
                line = "Database encrypted · key from ${keySource?.label ?: "the data folder"}",
                warnings = notes,
                unencryptedCopyUntil = until,
            )
            else -> SecurityStatus(
                databaseEncrypted = false,
                keySource = keySource?.id,
                line = "Database not encrypted: " + (warnings.firstOrNull() ?: "see the server's log"),
                warnings = notes,
            )
        }
    }

    /** When the unencrypted copy from before is due to be shredded; null when there's none (or nothing should be). */
    fun unencryptedCopyUntil(): Long? {
        val f = files ?: return null
        if (!encrypted || !f.unencrypted.exists()) return null
        return f.unencrypted.lastModified() + KEEP_UNENCRYPTED_MS
    }

    /**
     * Shreds the unencrypted copy from before encryption, once it's due (or now, with [now]), and
     * only while the database in use is the encrypted one and the copy is really a separate plain file.
     */
    @Synchronized
    fun shredUnencryptedCopy(now: Boolean = false): Boolean {
        val f = files ?: return false
        if (!encrypted || !f.unencrypted.exists()) return false
        val due = unencryptedCopyUntil() ?: return false
        if (!now && clock() < due) return false
        if (DatabaseCipher.format(f.db) != DatabaseCipher.Format.ENCRYPTED) return false
        if (runCatching { Files.isSameFile(f.db.toPath(), f.unencrypted.toPath()) }.getOrDefault(true)) return false
        if (DatabaseCipher.format(f.unencrypted) != DatabaseCipher.Format.PLAIN) {
            log.warn("samh.db.unencrypted isn't a plain SQLite file, so it was left alone: remove it yourself if it isn't needed")
            return false
        }
        (f.sidecars(f.unencrypted) + f.unencrypted).forEach(Shred::file)
        Shred.syncFolder(f.dataDir)
        log.info("Shredded the unencrypted copy of the database from before it was encrypted")
        return !f.unencrypted.exists()
    }

    /** Looks for an unencrypted copy that's due to go now, then every few hours. */
    fun start() {
        if (files == null || !encrypted) return
        shredTimer = timer("samh-shred", daemon = true, initialDelay = 0, period = 6 * 60 * 60 * 1000L) {
            runCatching { shredUnencryptedCopy() }.onFailure { log.warn("Couldn't shred the unencrypted copy of the database: {}", it.message) }
        }
    }

    fun stop() {
        shredTimer?.cancel()
        shredTimer = null
    }

    override fun close() {
        stop()
        runCatching { lock?.release() }
        runCatching { lock?.channel()?.close() }
    }

    /** A step of encrypting a plain database, for tests to stop it at. */
    enum class Step { COPIED, VERIFIED, MOVED_ASIDE }

    /** Ways for tests to make encrypting fail, or the disk look full. */
    class Hooks(
        val freeSpace: ((File) -> Long)? = null,
        val at: (Step) -> Unit = {},
    )

    /** What [open] opened. */
    class Opened(val db: Database, val keys: ServerKeys, val atRest: AtRest)

    companion object {
        private val log = LoggerFactory.getLogger("samh")

        /** How long the plain database from before encryption is kept, in case anything's wrong. */
        const val KEEP_UNENCRYPTED_MS = 7L * 24 * 60 * 60 * 1000

        /** For a test database in memory. */
        fun memory(clock: () -> Long = System::currentTimeMillis) = AtRest(null, encrypted = false, keySource = null, warnings = emptyList(), clock = clock)

        /**
         * Opens the data folder's database and key. [encryptExisting]: this is the server starting
         * (not a command-line tool), so a plain database from before is encrypted now, if that works.
         * Anything that would risk the data stops with a [StartupError] and changes nothing.
         */
        fun open(config: ServerConfig, encryptExisting: Boolean, clock: () -> Long = System::currentTimeMillis, hooks: Hooks = Hooks()): Opened {
            val files = DatabaseFiles(config.dataDir)
            val lock = if (encryptExisting) tryLock(files) else null
            try {
                recover(files)
                val format = DatabaseCipher.format(files.db)
                val keys = Keys.load(config.dataDir, config.externalKey, databaseEncrypted = format == DatabaseCipher.Format.ENCRYPTED)
                val key = keys.databaseKey
                val path = files.db.path
                val warnings = mutableListOf<String>()
                val (db, encrypted) = when (format) {
                    DatabaseCipher.Format.NONE ->
                        if (config.encryptDatabase) {
                            Database.encrypted(path, key) to true
                        } else {
                            warnings += OFF
                            Database.file(path) to false
                        }
                    DatabaseCipher.Format.ENCRYPTED -> {
                        if (!config.encryptDatabase) log.warn("SAMH_ENCRYPT_DATABASE is off, but the database is already encrypted: it stays encrypted")
                        Database.encrypted(path, key) to true
                    }
                    DatabaseCipher.Format.PLAIN -> when {
                        !config.encryptDatabase -> {
                            warnings += OFF
                            Database.file(path) to false
                        }
                        !encryptExisting -> Database.file(path) to false
                        lock == null -> {
                            warnings += "Another server seems to be using this data folder, so the database wasn't encrypted: it will be when this server starts on its own."
                            Database.file(path) to false
                        }
                        else -> {
                            val failed: String? = try {
                                encryptPlain(files, key, clock, hooks)
                                null
                            } catch (e: StartupError) {
                                throw e
                            } catch (e: Exception) {
                                (e as? NotEncrypted)?.message ?: "encrypting it failed (${e.javaClass.simpleName})"
                            }
                            val opened = if (failed == null) {
                                try {
                                    Database.encrypted(path, key)
                                } catch (e: Exception) {
                                    // Checked a moment ago, so this shouldn't happen: put the plain database back all the same.
                                    undoSwap(files)
                                    null
                                }
                            } else {
                                null
                            }
                            if (opened != null) {
                                opened to true
                            } else {
                                val why = failed ?: "the encrypted copy didn't open after it was put in place"
                                warnings += "$why. Nothing was lost: it's still in use unencrypted, as before, and it's tried again at the next start."
                                // Only ever the plain database it was: never a new, empty one in its place.
                                if (DatabaseCipher.format(files.db) != DatabaseCipher.Format.PLAIN) {
                                    throw StartupError("The database isn't where it should be after encrypting it stopped. Nothing was removed: look for samh.db.unencrypted in the data folder.")
                                }
                                Database.file(path) to false
                            }
                        }
                    }
                }
                if (encrypted) {
                    restrict(files.db)
                    log.info("Database encrypted ({}), key from {}", DatabaseCipher.NAME, keys.source.label)
                } else if (encryptExisting) {
                    log.warn("The database is NOT encrypted on disk: {}", warnings.firstOrNull() ?: "it's encrypted when the server next starts")
                }
                return Opened(db, keys, AtRest(files, encrypted, keys.source, warnings, clock, lock))
            } catch (e: Throwable) {
                runCatching { lock?.release(); lock?.channel()?.close() }
                throw e
            }
        }

        private const val OFF = "encryption is turned off by SAMH_ENCRYPT_DATABASE"

        /** Encrypting stopped safely: the plain database is untouched and still in use. */
        class NotEncrypted(message: String) : Exception(message)

        private fun tryLock(files: DatabaseFiles): FileLock? {
            if (!files.lock.exists()) runCatching { Shred.createPrivate(files.lock) }
            val channel = FileChannel.open(files.lock.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = try {
                channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                null
            } catch (e: java.io.IOException) {
                null
            }
            if (lock == null) channel.close()
            return lock
        }

        /** Puts things right after a start that stopped part way through encrypting. */
        private fun recover(files: DatabaseFiles) {
            val dbGone = !files.db.exists() || (files.db.length() == 0L && files.sidecars(files.db).none { it.exists() && it.length() > 0 })
            if (dbGone && files.unencrypted.exists() && DatabaseCipher.format(files.unencrypted) == DatabaseCipher.Format.PLAIN) {
                // Stopped between moving the plain database aside and moving the encrypted copy in: put the plain one back.
                files.sidecars(files.db).forEach { it.delete() }
                files.db.delete()
                Files.move(files.unencrypted.toPath(), files.db.toPath(), StandardCopyOption.ATOMIC_MOVE)
                Shred.syncFolder(files.dataDir)
                log.warn("Encrypting the database stopped part way last time: the unencrypted database is back in place, and it's tried again now")
            }
            if (files.encrypting.exists()) {
                // A copy that was never put in place (it's encrypted, so it's simply removed).
                (files.sidecars(files.encrypting) + files.encrypting).forEach { it.delete() }
                log.info("Removed an unfinished encrypted copy of the database from an earlier start")
            }
            // A backup's copy (encrypted) left by a download that never finished.
            val hourAgo = System.currentTimeMillis() - 60 * 60 * 1000L
            files.dataDir.listFiles { f -> f.isFile && f.name.startsWith("backup-") && f.name.endsWith(".db.tmp") && f.lastModified() < hourAgo }?.forEach { it.delete() }
        }

        /**
         * Encrypts the plain database: copies it (`VACUUM INTO`) to an encrypted file beside it,
         * checks the copy (integrity, and every table's rows and their contents equal), then swaps
         * the copy in. Until the swap nothing about the plain database changes, and anything that
         * fails before it leaves it in place ([NotEncrypted]).
         */
        private fun encryptPlain(files: DatabaseFiles, key: ByteArray, clock: () -> Long, hooks: Hooks) {
            val started = System.nanoTime()
            // Never over a copy kept from before: that could be someone's only copy of something.
            if (files.unencrypted.exists()) {
                throw NotEncrypted("samh.db.unencrypted is already in the data folder, and it's never overwritten: move it somewhere safe (or remove it if it isn't needed)")
            }
            val wal = File(files.db.path + "-wal")
            val size = files.db.length() + (if (wal.exists()) wal.length() else 0)
            val needed = size + size / 4 + 64L * 1024 * 1024
            val free = hooks.freeSpace?.invoke(files.dataDir) ?: files.dataDir.usableSpace
            if (free < needed) {
                throw NotEncrypted("there isn't room to encrypt the database: it needs about ${needed.mb()} free in the data folder, and ${free.mb()} is free")
            }
            val before = try {
                Shred.createPrivate(files.encrypting)
                val snapshot = plainConnection(files.db).use { plain ->
                    // Everything waiting in the WAL goes into the file first (nothing about the data changes).
                    plain.createStatement().use { it.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { rows -> rows.next() } }
                    snapshot(plain).also {
                        plain.createStatement().use { it.execute("VACUUM INTO '${DatabaseCipher.uri(files.encrypting, key).replace("'", "''")}'") }
                    }
                }
                hooks.at(Step.COPIED)
                if (DatabaseCipher.format(files.encrypting) != DatabaseCipher.Format.ENCRYPTED) throw NotEncrypted("the copy wasn't encrypted")
                val after = DatabaseCipher.connectChecked(files.encrypting.path, key).use { copy ->
                    val integrity = copy.createStatement().use { s -> s.executeQuery("PRAGMA integrity_check").use { r -> buildList { while (r.next()) add(r.getString(1)) } } }
                    if (integrity != listOf("ok")) throw NotEncrypted("the encrypted copy didn't pass SQLite's integrity check")
                    snapshot(copy)
                }
                if (after != snapshot) throw NotEncrypted("the encrypted copy didn't match the database (${snapshot.difference(after)})")
                files.sidecars(files.encrypting).forEach { it.delete() }
                Shred.sync(files.encrypting)
                hooks.at(Step.VERIFIED)
                // The plain database is closed: its WAL (or journal) must be empty now, or changes would be left behind.
                files.sidecars(files.db).firstOrNull { it.exists() && it.length() > 0 && !it.name.endsWith("-shm") }?.let {
                    throw NotEncrypted("${it.name} still holds changes after closing the database")
                }
                snapshot
            } catch (e: Exception) {
                (files.sidecars(files.encrypting) + files.encrypting).forEach { it.delete() }
                throw e
            }
            // The swap: plain aside, encrypted in. A stop between the two moves is put right by [recover].
            files.sidecars(files.db).forEach { it.delete() }
            Files.move(files.db.toPath(), files.unencrypted.toPath(), StandardCopyOption.ATOMIC_MOVE)
            try {
                hooks.at(Step.MOVED_ASIDE)
                Files.move(files.encrypting.toPath(), files.db.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                try {
                    Files.move(files.unencrypted.toPath(), files.db.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (back: Exception) {
                    // Never carry on with no database: the next start puts it back ([recover]).
                    throw StartupError("Encrypting the database stopped part way, and putting it back failed (${back.javaClass.simpleName}). Your data is in samh.db.unencrypted: start the server again to put it back.")
                }
                (files.sidecars(files.encrypting) + files.encrypting).forEach { it.delete() }
                throw e
            }
            Shred.syncFolder(files.dataDir)
            // The kept copy's clock starts now (it's shredded [KEEP_UNENCRYPTED_MS] after this).
            files.unencrypted.setLastModified(clock())
            restrict(files.unencrypted)
            log.info(
                "Encrypted the database ({} tables, {} rows, checked) in {} ms. The unencrypted copy is kept as samh.db.unencrypted for 7 days, then shredded.",
                before.tables.size, before.tables.values.sumOf { it.rows }, (System.nanoTime() - started) / 1_000_000,
            )
        }

        /** Puts the plain database back in place of the encrypted copy (whose own files go). */
        private fun undoSwap(files: DatabaseFiles) {
            runCatching {
                files.sidecars(files.db).forEach { it.delete() }
                Files.move(files.db.toPath(), files.encrypting.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                Files.move(files.unencrypted.toPath(), files.db.toPath(), StandardCopyOption.ATOMIC_MOVE)
                files.encrypting.delete()
                Shred.syncFolder(files.dataDir)
            }.onFailure { throw StartupError("The encrypted database didn't open, and putting the unencrypted one back failed (${it.message}). samh.db.unencrypted holds your data: move it to samh.db.") }
        }

        private fun plainConnection(file: File): Connection = DriverManager.getConnection("jdbc:sqlite:${file.path}").apply {
            createStatement().use { it.execute("PRAGMA busy_timeout = 5000") }
        }

        private fun restrict(file: File) {
            runCatching { Files.setPosixFilePermissions(file.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        }

        private fun Long.mb() = "${(this + 1024 * 1024 - 1) / (1024 * 1024)} MB"

        /** What's in a database, to check a copy against: its schema, and each table's rows and their contents. */
        internal data class Snapshot(val userVersion: Long, val schema: List<String>, val tables: Map<String, Table>) {
            data class Table(val rows: Long, val digest: Long)

            fun difference(other: Snapshot): String = when {
                userVersion != other.userVersion -> "schema version"
                schema != other.schema -> "schema"
                tables.keys != other.tables.keys -> "tables"
                else -> tables.entries.first { (name, table) -> other.tables[name] != table }.let { (name, table) ->
                    val copy = other.tables.getValue(name)
                    if (table.rows != copy.rows) "$name: ${table.rows} rows, the copy ${copy.rows}" else "$name: the rows' contents"
                }
            }
        }

        /** Each table's row count and an order-free digest of its rows (every value, with its type). */
        internal fun snapshot(connection: Connection): Snapshot {
            val userVersion = connection.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { r -> r.next(); r.getLong(1) } }
            val schema = connection.createStatement().use { s ->
                s.executeQuery("SELECT type, name, tbl_name, sql FROM sqlite_master ORDER BY type, name").use { r ->
                    buildList { while (r.next()) add(listOf(r.getString(1), r.getString(2), r.getString(3), r.getString(4)).joinToString("|")) }
                }
            }
            val names = connection.createStatement().use { s ->
                s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").use { r -> buildList { while (r.next()) add(r.getString(1)) } }
            }
            val sha = MessageDigest.getInstance("SHA-256")
            val tables = names.associateWith { name ->
                var rows = 0L
                var digest = 0L
                connection.createStatement().use { s ->
                    s.executeQuery("SELECT * FROM \"${name.replace("\"", "\"\"")}\"").use { r ->
                        val columns = r.metaData.columnCount
                        while (r.next()) {
                            rows++
                            sha.reset()
                            for (i in 1..columns) {
                                when (val value = r.getObject(i)) {
                                    null -> sha.update(0)
                                    is ByteArray -> { sha.update(1); sha.update(value.size.toString().toByteArray()); sha.update(value) }
                                    is Double, is Float -> { sha.update(2); sha.update(value.toString().toByteArray()) }
                                    is Number -> { sha.update(3); sha.update(value.toLong().toString().toByteArray()) }
                                    else -> { sha.update(4); val text = value.toString().toByteArray(); sha.update(text.size.toString().toByteArray()); sha.update(text) }
                                }
                                sha.update(0x1F)
                            }
                            val hash = sha.digest()
                            digest += hash.take(8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
                        }
                    }
                }
                Snapshot.Table(rows, digest)
            }
            return Snapshot(userVersion, schema, tables)
        }
    }
}
