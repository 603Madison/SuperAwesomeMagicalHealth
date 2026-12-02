package com.health.server.ha

import com.health.server.db.Tx
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Which tables are copied to the standby, and how: every table is, unless it's listed in [LOCAL]
 * (each server's own). On a main, an AFTER INSERT/UPDATE/DELETE trigger on each one writes the
 * change into `repl_log` in the same transaction as the change itself, so every write path is
 * caught (bulk ingest included) and nothing is caught that didn't commit. The triggers are made
 * again at every start (after migrations) and on every change of role, from the tables as they
 * are then: a new table or column is copied without anything else to do.
 */
object ReplTables {
    /** Each server's own: the replication's own tables, and the days worked out from the data (each server works them out). */
    val LOCAL = setOf("repl_log", "repl_state", "repl_files", "day_cache")

    /** Rows of `settings` that describe this server itself (its copy of USDA's list, plain HTTP it saw): never copied. */
    val LOCAL_SETTINGS = listOf("usda.local", "transport.plainHttp")

    /** The change log's name for a photo file (or a person's photo folder, ending in /) to fetch again. */
    const val FILES = "_file"

    private const val TRIGGER_PREFIX = "repl_"

    /** Milliseconds since 1970, in SQL: the moment the change was made (for last-writer-wins). */
    const val NOW_MS = "CAST((julianday('now') - 2440587.5) * 86400000.0 AS INTEGER)"

    data class Column(val name: String, val type: String) {
        val blob: Boolean get() = type.uppercase().contains("BLOB")
    }

    data class Table(
        val name: String,
        val columns: List<Column>,
        /** The primary key's columns, in order. */
        val pk: List<String>,
        /** An `INTEGER PRIMARY KEY` (SQLite's own row numbers): the same number can mean different rows on two servers. */
        val rowidPk: Boolean,
        /** The first UNIQUE constraint's columns, other than the primary key: how a row is known across servers when [rowidPk]. */
        val natural: List<String>?,
    ) {
        val columnNames: List<String> = columns.map { it.name }
        val hasUserId: Boolean get() = "user_id" in columnNames
        fun column(name: String): Column? = columns.firstOrNull { it.name == name }

        /** Which rows are copied ([alias]: NEW, OLD, or a table name), or null for all. */
        fun filter(alias: String?): String? = if (name == "settings") {
            "${alias?.let { "$it." } ?: ""}key NOT IN (${LOCAL_SETTINGS.joinToString { "'$it'" }})"
        } else null
    }

    fun q(id: String) = "\"" + id.replace("\"", "\"\"") + "\""

    /** Every replicated table, as it is now in [schema] ("main", or an attached copy). */
    fun read(tx: Tx, schema: String = "main"): List<Table> {
        val names = tx.query("SELECT name FROM $schema.sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name") { it.string("name") }
            .filter { it !in LOCAL }
        return names.map { name ->
            val info = tx.query("PRAGMA $schema.table_info(${q(name)})") { r ->
                Triple(Column(r.string("name"), r.stringOrNull("type").orEmpty()), r.int("pk"), r.stringOrNull("type").orEmpty())
            }
            val columns = info.map { it.first }
            val pk = info.filter { it.second > 0 }.sortedBy { it.second }.map { it.first.name }
            require(pk.isNotEmpty()) { "Table $name has no primary key, so it can't be replicated" }
            require(columns.size <= 60) { "Table $name has more columns than a change can carry" }
            val rowidPk = pk.size == 1 && info.first { it.first.name == pk[0] }.third.equals("INTEGER", ignoreCase = true)
            val natural = tx.query("PRAGMA $schema.index_list(${q(name)})") { r ->
                Triple(r.string("name"), r.int("unique") == 1, r.int("partial") == 1) to r.string("origin")
            }.filter { (i, origin) -> i.second && !i.third && origin != "pk" }
                .map { (i, _) -> tx.query("PRAGMA $schema.index_info(${q(i.first)})") { it.string("name") } }
                .firstOrNull { it.isNotEmpty() && it != pk }
            Table(name, columns, pk, rowidPk, natural)
        }
    }

    private fun value(alias: String, c: Column) = if (c.blob) "hex($alias.${q(c.name)})" else "$alias.${q(c.name)}"

    fun rowJson(alias: String, t: Table) = "json_object(" + t.columns.joinToString(", ") { "'${it.name}', ${value(alias, it)}" } + ")"

    fun pkJson(alias: String, t: Table) = "json_array(" + t.pk.joinToString(", ") { "$alias.${q(it)}" } + ")"

    /** The triggers that log [t]'s changes. A delete keeps only whose row it was (for the standby to refresh what it keeps in memory). */
    fun triggers(t: Table): List<String> {
        val name = t.name
        fun whenClause(alias: String) = t.filter(alias)?.let { " WHEN $it" } ?: ""
        val log = "INSERT INTO repl_log (tbl, pk, op, row, at)"
        val deleted = if (t.hasUserId) "json_object('user_id', OLD.user_id)" else "NULL"
        val pkChanged = t.pk.joinToString(" OR ") { "OLD.${q(it)} IS NOT NEW.${q(it)}" }
        return listOf(
            "CREATE TRIGGER ${q("${TRIGGER_PREFIX}${name}_ins")} AFTER INSERT ON ${q(name)}${whenClause("NEW")} BEGIN " +
                "$log VALUES ('$name', ${pkJson("NEW", t)}, 'I', ${rowJson("NEW", t)}, $NOW_MS); END",
            // A row whose key changed is gone under its old key: logged as a delete first, in one trigger so the order holds.
            "CREATE TRIGGER ${q("${TRIGGER_PREFIX}${name}_upd")} AFTER UPDATE ON ${q(name)}${whenClause("NEW")} BEGIN " +
                "$log SELECT '$name', ${pkJson("OLD", t)}, 'D', $deleted, $NOW_MS WHERE $pkChanged; " +
                "$log VALUES ('$name', ${pkJson("NEW", t)}, 'U', ${rowJson("NEW", t)}, $NOW_MS); END",
            "CREATE TRIGGER ${q("${TRIGGER_PREFIX}${name}_del")} AFTER DELETE ON ${q(name)}${whenClause("OLD")} BEGIN " +
                "$log VALUES ('$name', ${pkJson("OLD", t)}, 'D', $deleted, $NOW_MS); END",
        )
    }

    /** Makes the triggers for every replicated table (dropping any from before first). */
    fun install(tx: Tx): Int {
        drop(tx)
        // A row that INSERT OR REPLACE pushes out is logged as deleted too (SQLite only fires delete triggers for it with this on).
        tx.execute("PRAGMA recursive_triggers = ON")
        val tables = read(tx)
        tables.forEach { t -> triggers(t).forEach(tx::execute) }
        return tables.size
    }

    fun drop(tx: Tx) {
        tx.query("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'repl\\_%' ESCAPE '\\'") { it.string("name") }
            .forEach { tx.execute("DROP TRIGGER IF EXISTS ${q(it)}") }
    }

    fun installed(tx: Tx): Int = tx.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'repl\\_%' ESCAPE '\\'").toInt()

    // ---- Applying changes (a standby, or a main merging an old main's) ----

    /** A JSON value from the log, as SQLite takes it. */
    fun bindable(e: JsonElement?, c: Column?): Any? = when {
        e == null || e is JsonNull -> null
        e is JsonPrimitive && e.isString -> if (c?.blob == true) hexBytes(e.content) else e.content
        e is JsonPrimitive -> e.longOrNull ?: e.doubleOrNull ?: e.content
        else -> e.toString()
    }

    private fun hexBytes(hex: String) = ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }

    /** Inserts [row] into [t], or updates the row with its key. */
    fun upsert(tx: Tx, t: Table, row: JsonObject, keepId: Boolean = true, replace: Boolean = true) {
        val cols = t.columnNames.filter { it in row && (keepId || !(t.rowidPk && it == t.pk[0])) }
        val args = cols.map { bindable(row[it], t.column(it)) }.toTypedArray()
        val names = cols.joinToString(", ") { q(it) }
        val marks = cols.joinToString(", ") { "?" }
        val rest = cols.filter { it !in t.pk }
        if (!keepId) {
            tx.update("INSERT INTO ${q(t.name)} ($names) VALUES ($marks)", *args)
            return
        }
        val onConflict = if (rest.isEmpty()) "DO NOTHING" else "DO UPDATE SET " + rest.joinToString(", ") { "${q(it)} = excluded.${q(it)}" }
        try {
            tx.update("INSERT INTO ${q(t.name)} ($names) VALUES ($marks) ON CONFLICT (${t.pk.joinToString(", ") { q(it) }}) $onConflict", *args)
        } catch (e: java.sql.SQLException) {
            if (!replace || e.message?.contains("UNIQUE", ignoreCase = true) != true) throw e
            // Another unique key holds a row the main has replaced: as the main did, it goes.
            tx.update("INSERT OR REPLACE INTO ${q(t.name)} ($names) VALUES ($marks)", *args)
        }
    }

    fun delete(tx: Tx, t: Table, pk: JsonArray): Int =
        tx.update("DELETE FROM ${q(t.name)} WHERE " + t.pk.joinToString(" AND ") { "${q(it)} = ?" }, *pk.mapIndexed { i, e -> bindable(e, t.column(t.pk[i])) }.toTypedArray())

    /** The row with [pk] as the log would carry it, or null. */
    fun current(tx: Tx, t: Table, pk: JsonArray): String? = tx.one(
        "SELECT ${rowJson(q(t.name), t)} AS r FROM ${q(t.name)} WHERE " + t.pk.joinToString(" AND ") { "${q(it)} = ?" },
        *pk.mapIndexed { i, e -> bindable(e, t.column(t.pk[i])) }.toTypedArray(),
    ) { it.string("r") }

    /** The row with the same [Table.natural] key as [row] (for tables whose key is a row number), or null. */
    fun byNatural(tx: Tx, t: Table, row: JsonObject): Pair<JsonArray, String>? {
        val natural = t.natural ?: return null
        // NULLs never clash in a UNIQUE key, so a row with one has no natural twin.
        if (natural.any { row[it] == null || row[it] is JsonNull }) return null
        return tx.one(
            "SELECT ${pkJson(q(t.name), t)} AS k, ${rowJson(q(t.name), t)} AS r FROM ${q(t.name)} WHERE " + natural.joinToString(" AND ") { "${q(it)} = ?" },
            *natural.map { bindable(row[it], t.column(it)) }.toTypedArray(),
        ) { kotlinx.serialization.json.Json.parseToJsonElement(it.string("k")) as JsonArray to it.string("r") }
    }

    /**
     * Replaces every replicated table's rows with those of the copy attached as [alias] (one
     * transaction: all or nothing), and empties `day_cache`. [tables]: as read from this database.
     */
    fun copyFrom(tx: Tx, alias: String, tables: List<Table>): Long {
        tx.execute("PRAGMA defer_foreign_keys = ON")
        val there = tx.query("SELECT name FROM $alias.sqlite_master WHERE type = 'table'") { it.string("name") }.toSet()
        for (t in tables) tx.update("DELETE FROM main.${q(t.name)}" + (t.filter(null)?.let { " WHERE $it" } ?: ""))
        tx.update("DELETE FROM main.day_cache")
        var rows = 0L
        for (t in tables) {
            if (t.name !in there) continue
            val theirs = tx.query("PRAGMA $alias.table_info(${q(t.name)})") { it.string("name") }.toSet()
            val cols = t.columnNames.filter { it in theirs }.joinToString(", ") { q(it) }
            rows += tx.update("INSERT INTO main.${q(t.name)} ($cols) SELECT $cols FROM $alias.${q(t.name)}" + (t.filter(null)?.let { " WHERE $it" } ?: ""))
        }
        return rows
    }
}
