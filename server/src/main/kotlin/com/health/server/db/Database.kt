package com.health.server.db

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/**
 * The server's SQLite database. One connection, used by one coroutine at a time: a homelab
 * server has a handful of users, SQLite answers in microseconds, and a single writer can't hit
 * SQLite's lock errors. On disk it's encrypted whole ([encrypted], see [AtRest]).
 */
class Database private constructor(private val connection: Connection, onDisk: Boolean) : AutoCloseable {
    constructor(url: String) : this(DriverManager.getConnection(url), !url.contains(":memory:"))

    init {
        try {
            // A read first: a wrong key (or a file that isn't a database) fails here, before anything is written.
            connection.createStatement().use { it.executeQuery("SELECT count(*) FROM sqlite_master").use { rows -> rows.next() } }
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA foreign_keys = ON")
                statement.execute("PRAGMA busy_timeout = 5000")
                // Sorting and big queries' scratch space stays in memory, never in plain temporary files.
                statement.execute("PRAGMA temp_store = MEMORY")
                if (onDisk) {
                    statement.execute("PRAGMA journal_mode = WAL")
                    statement.execute("PRAGMA synchronous = NORMAL")
                    // 16 MB of pages kept in memory (SQLite's default is 2 MB): each page read from the
                    // encrypted file is decrypted, so reads then cost about what they did unencrypted.
                    statement.execute("PRAGMA cache_size = -16000")
                }
            }
        } catch (e: Exception) {
            connection.close()
            throw e
        }
    }

    /** How many statements have run, for the benchmark (server/src/test/.../Benchmark.kt) to count a request's queries. */
    val statements = java.util.concurrent.atomic.AtomicLong()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)

    /** Runs [block] in a transaction: everything in it is saved, or nothing is. */
    suspend fun <T> tx(block: Tx.() -> T): T = withContext(dispatcher) { blockingTx(block) }

    /** [tx] for start-up and command-line tools, before anything else uses the database. */
    fun <T> blockingTx(block: Tx.() -> T): T = synchronized(connection) {
        connection.autoCommit = false
        try {
            Tx(connection, statements).block().also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    /**
     * A consistent copy of the whole database in [target] (`VACUUM INTO`), outside any transaction:
     * for backups, given an encrypted target by [DatabaseCipher.uri].
     */
    suspend fun vacuumInto(target: String) = withContext(dispatcher) {
        synchronized(connection) {
            connection.createStatement().use { it.execute("VACUUM INTO '${target.replace("'", "''")}'") }
        }
    }

    /**
     * [vacuumInto], with [before] read in the same turn on the connection: nothing can be written
     * between them, so what it reads (the change log's last number) matches the copy exactly.
     */
    suspend fun <T> vacuumIntoAfter(target: String, before: Tx.() -> T): T = withContext(dispatcher) {
        synchronized(connection) {
            val read = blockingTx(before)
            connection.createStatement().use { it.execute("VACUUM INTO '${target.replace("'", "''")}'") }
            read
        }
    }

    /**
     * Runs [block] in a transaction with the database at [uri] attached as [alias] (attaching can't
     * happen inside a transaction), detached again afterwards: for a standby taking its main's copy.
     */
    suspend fun <T> withAttached(uri: String, alias: String, block: Tx.() -> T): T = withContext(dispatcher) {
        synchronized(connection) {
            connection.prepareStatement("ATTACH DATABASE ? AS $alias").use { it.setString(1, uri); it.execute() }
            try {
                blockingTx(block)
            } finally {
                connection.createStatement().use { it.execute("DETACH DATABASE $alias") }
            }
        }
    }

    override fun close() = connection.close()

    companion object {
        /** An unencrypted database file: only while [AtRest] hasn't encrypted it yet, or it was told not to. */
        fun file(path: String) = Database("jdbc:sqlite:$path")
        fun inMemory() = Database("jdbc:sqlite::memory:")

        /** The database file encrypted with [key] (made encrypted if it's new); a wrong key fails before anything is written. */
        fun encrypted(path: String, key: ByteArray) = Database(DatabaseCipher.connectChecked(path, key), onDisk = true)
    }
}

/** Statements inside a transaction. Arguments bind to `?` in order. */
class Tx(private val connection: Connection, private val statements: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong()) {
    fun execute(sql: String) {
        statements.incrementAndGet()
        connection.createStatement().use { it.execute(sql) }
    }

    fun update(sql: String, vararg args: Any?): Int = prepare(sql, args).use { it.executeUpdate() }

    /** Runs [sql] once for each of [rows] in one batch: far faster than one by one for big uploads. */
    fun batch(sql: String, rows: List<Array<out Any?>>): Int {
        if (rows.isEmpty()) return 0
        statements.incrementAndGet()
        return connection.prepareStatement(sql).use { statement ->
            rows.forEach { row ->
                bind(statement, row)
                statement.addBatch()
            }
            statement.executeBatch().sumOf { if (it > 0) it else 0 }
        }
    }

    fun <T> query(sql: String, vararg args: Any?, map: (Row) -> T): List<T> = prepare(sql, args).use { statement ->
        statement.executeQuery().use { results ->
            val row = Row(results)
            buildList { while (results.next()) add(map(row)) }
        }
    }

    fun <T> one(sql: String, vararg args: Any?, map: (Row) -> T): T? = query(sql, *args, map = map).firstOrNull()

    fun long(sql: String, vararg args: Any?): Long = one(sql, *args) { it.long(1) } ?: 0

    private fun prepare(sql: String, args: Array<out Any?>): PreparedStatement {
        statements.incrementAndGet()
        return connection.prepareStatement(sql).apply { bind(this, args) }
    }

    private fun bind(statement: PreparedStatement, args: Array<out Any?>) = statement.apply {
        args.forEachIndexed { index, value ->
            val position = index + 1
            when (value) {
                null -> setNull(position, Types.NULL)
                is String -> setString(position, value)
                is Int -> setInt(position, value)
                is Long -> setLong(position, value)
                is Boolean -> setInt(position, if (value) 1 else 0)
                is Double -> setDouble(position, value)
                is ByteArray -> setBytes(position, value)
                is Enum<*> -> setString(position, value.name)
                else -> throw IllegalArgumentException("Can't store a ${value.javaClass.simpleName}")
            }
        }
    }
}

/** The current row of a query, read by column name or position. */
class Row(private val results: ResultSet) {
    fun string(column: String): String = results.getString(column)
    fun stringOrNull(column: String): String? = results.getString(column)
    fun long(column: String): Long = results.getLong(column)
    fun long(position: Int): Long = results.getLong(position)
    fun longOrNull(column: String): Long? = results.getLong(column).takeUnless { results.wasNull() }
    fun int(column: String): Int = results.getInt(column)
    fun intOrNull(column: String): Int? = results.getInt(column).takeUnless { results.wasNull() }
    fun bool(column: String): Boolean = results.getInt(column) != 0
    fun double(column: String): Double = results.getDouble(column)
    fun doubleOrNull(column: String): Double? = results.getDouble(column).takeUnless { results.wasNull() }

    // By position (1 is the first column): for queries that read many rows, where finding each column by name adds up.
    fun string(position: Int): String = results.getString(position)
    fun longOrNull(position: Int): Long? = results.getLong(position).takeUnless { results.wasNull() }
    fun double(position: Int): Double = results.getDouble(position)
}
