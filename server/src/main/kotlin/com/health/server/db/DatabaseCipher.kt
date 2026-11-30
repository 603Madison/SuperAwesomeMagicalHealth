package com.health.server.db

import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException
import org.sqlite.mc.SQLiteMCSqlCipherConfig
import java.io.File
import java.sql.Connection

/**
 * How the database is encrypted on disk: SQLite3 Multiple Ciphers (in Willena's sqlite-jdbc-crypt)
 * writing SQLCipher 4's format, so the sqlcipher command and DB Browser for SQLite (SQLCipher) can
 * open a copy too, given the key. Each 4 KB page is encrypted with AES-256 and checked with
 * HMAC-SHA512, the WAL with it; the 32-byte key is used as it is (raw, no passphrase stretching).
 */
object DatabaseCipher {
    /** For Admin › Security. */
    const val NAME = "SQLCipher 4 (AES-256, HMAC-SHA512)"

    private val PLAIN_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1)

    enum class Format {
        /** No file, or an empty one with nothing waiting in its WAL: a new database. */
        NONE,
        /** An ordinary SQLite file, readable by anyone with the file. */
        PLAIN,
        /** Not a plain SQLite file: encrypted (or not a database at all, which opening tells). */
        ENCRYPTED,
    }

    /** What [file] holds, from its first 16 bytes (a plain SQLite file always starts the same way). */
    fun format(file: File): Format {
        if (!file.exists() || file.length() == 0L) {
            val wal = File(file.path + "-wal")
            if (wal.exists() && wal.length() > 0) {
                throw StartupError(
                    "${file.name} is empty but ${wal.name} beside it holds data. Nothing was changed: " +
                        "look at the data folder (or restore it from a backup) before starting the server again.",
                )
            }
            return Format.NONE
        }
        val header = ByteArray(16)
        val read = file.inputStream().use { it.readNBytes(header, 0, 16) }
        return if (read == 16 && header.contentEquals(PLAIN_HEADER)) Format.PLAIN else Format.ENCRYPTED
    }

    /** A connection to [path] encrypted with [key]; a new file is made encrypted. */
    fun connect(path: String, key: ByteArray): Connection {
        require(key.size == 32) { "The database key must be 32 bytes" }
        val config = SQLiteMCSqlCipherConfig.getV4Defaults().withRawUnsaltedKey(key).build()
        return try {
            config.createConnection("jdbc:sqlite:$path")
        } catch (e: SQLiteException) {
            throw if (e.resultCode == SQLiteErrorCode.SQLITE_NOTADB) WrongKey(path) else e
        }
    }

    /** A connection to an encrypted [path] that's checked to open with [key] (a [WrongKey] if not). */
    fun connectChecked(path: String, key: ByteArray): Connection {
        val connection = connect(path, key)
        try {
            connection.createStatement().use { it.executeQuery("SELECT count(*) FROM sqlite_master").use { rows -> rows.next() } }
        } catch (e: SQLiteException) {
            connection.close()
            throw if (e.resultCode == SQLiteErrorCode.SQLITE_NOTADB) WrongKey(path) else e
        } catch (e: Exception) {
            connection.close()
            throw e
        }
        return connection
    }

    /**
     * An SQLite URI for [file] encrypted with [key], for `VACUUM INTO`. It holds the key: it's only
     * ever passed to SQLite, never logged (SQLite's errors don't repeat the statement).
     */
    fun uri(file: File, key: ByteArray): String {
        require(key.size == 32) { "The database key must be 32 bytes" }
        val path = buildString {
            for (byte in file.absolutePath.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xFF
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in "/._-~")) append(c.toChar()) else append("%%%02X".format(c))
            }
        }
        val hex = key.joinToString("") { "%02x".format(it) }
        return "file:$path?cipher=sqlcipher&legacy=4&key=x%27$hex%27"
    }

    /** The database didn't open with this server's key (or isn't a database). */
    class WrongKey(path: String) : StartupError(
        "${File(path).name} doesn't open with this server's key. Nothing was changed. Check that secret.key " +
            "(or SAMH_KEY_FILE / SAMH_KEY) is the one this database was made with.",
    )
}

/** Something at start-up the admin has to sort out: said plainly, and the server doesn't start. */
open class StartupError(message: String) : RuntimeException(message)
