package com.health.server.health

import com.health.api.ApiJson
import com.health.api.Device
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.Metric
import com.health.api.Sample
import com.health.api.SleepSession
import com.health.api.StageSpan
import com.health.api.Workout
import com.health.api.WorkoutType
import com.health.server.ApiError
import com.health.server.db.Database
import com.health.server.db.Row
import com.health.server.db.Tx
import com.health.server.insights.DeviceRef
import com.health.server.util.Random
import kotlinx.serialization.builtins.ListSerializer

/** What a device is called when it first sends something. */
object DeviceNames {
    /** Health Connect's own count of the phone's steps: its source has an id where a name would be. */
    private const val PHONE = "com.android.healthconnect.phone"

    /** A name that's only an id: a letter or two, then a long run of hex digits. */
    private val MACHINE = Regex("[a-z]{0,2}[0-9a-f]{16,}", RegexOption.IGNORE_CASE)

    fun machineMade(name: String): Boolean = MACHINE.matches(name.trim())

    /** The name sent, unless it's empty or only an id: then "Phone" for the phone's own steps, or the kind of device. */
    fun of(info: DeviceInfo, identifier: String = info.identifier.trim()): String {
        val given = info.name.trim().take(120)
        return when {
            given.isNotEmpty() && !machineMade(given) -> given
            identifier.startsWith(PHONE) -> "Phone"
            else -> info.kind.label
        }
    }
}

/** The devices each person's data came from. Entries made by hand belong to a "device" of their own. */
class DeviceStore(private val db: Database, private val clock: () -> Long = System::currentTimeMillis) {
    /** The device's id, adding it the first time it sends anything; refreshes its name and battery. */
    fun upsert(tx: Tx, userId: String, info: DeviceInfo, synced: Boolean): String = with(tx) {
        val identifier = info.identifier.trim().take(200).ifBlank { throw ApiError.badRequest("A device needs an identifier") }
        val name = DeviceNames.of(info, identifier)
        val existing = one("SELECT id, name FROM devices WHERE user_id = ? AND kind = ? AND identifier = ?", userId, info.kind, identifier) { it.string("id") to it.string("name") }
        if (existing != null) {
            val (existingId, existingName) = existing
            // A name that was only an id (as older apps sent) gives way to a real one; a name the person chose stays.
            val rename = DeviceNames.machineMade(existingName) && !DeviceNames.machineMade(name)
            update(
                """UPDATE devices SET name = CASE WHEN ? THEN ? ELSE name END, model = COALESCE(?, model), firmware = COALESCE(?, firmware),
                   battery = COALESCE(?, battery), last_sync_at = CASE WHEN ? THEN ? ELSE last_sync_at END WHERE id = ?""",
                rename, name, info.model?.take(120), info.firmware?.take(60), info.battery?.coerceIn(0, 100), synced, clock(), existingId,
            )
            return existingId
        }
        val id = Random.id()
        update(
            """INSERT INTO devices (id, user_id, kind, identifier, name, model, firmware, battery, last_sync_at, created_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            id, userId, info.kind, identifier, name, info.model?.take(120), info.firmware?.take(60), info.battery?.coerceIn(0, 100),
            if (synced) clock() else null, clock(),
        )
        id
    }

    /** The "device" for what the person enters by hand. */
    fun manual(tx: Tx, userId: String): String = upsert(tx, userId, DeviceInfo(DeviceKind.MANUAL, "manual", "Entered by hand"), synced = false)

    /**
     * Each person's count of readings by device, with the [sampleVersions] it was counted at: counting
     * reads every reading they have (a second or so of decrypting pages for a ring's two years), and
     * Body, the devices and the last 24 hours all show the devices, so it's kept until one of their
     * readings is added or removed ([samplesChanged], from [Records]).
     */
    private val sampleCounts = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Map<String, Long>>>()
    private val sampleVersions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Some of [userId]'s readings were added, changed or removed: their devices' counts are counted again. */
    fun samplesChanged(userId: String) {
        sampleVersions.merge(userId, 1L, Long::plus)
    }

    suspend fun list(userId: String): List<Device> {
        // Read before counting: a change while counting makes the next list count again.
        val version = sampleVersions[userId] ?: 0L
        val kept = sampleCounts[userId]?.takeIf { it.first == version }?.second
        return db.tx {
            val counts = kept ?: query(
                "SELECT device_id, COUNT(*) AS n FROM samples WHERE device_id IN (SELECT id FROM devices WHERE user_id = ?) GROUP BY device_id",
                userId,
            ) { it.string("device_id") to it.long("n") }.toMap().also { sampleCounts[userId] = version to it }
            query("SELECT * FROM devices d WHERE d.user_id = ? ORDER BY COALESCE(d.last_sync_at, d.created_at) DESC", userId) { row ->
                Device(
                    id = row.string("id"),
                    kind = runCatching { DeviceKind.valueOf(row.string("kind")) }.getOrDefault(DeviceKind.OTHER),
                    identifier = row.string("identifier"),
                    name = row.string("name"),
                    model = row.stringOrNull("model"),
                    firmware = row.stringOrNull("firmware"),
                    battery = row.intOrNull("battery"),
                    lastSyncAt = row.longOrNull("last_sync_at"),
                    createdAt = row.long("created_at"),
                    samples = counts[row.string("id")] ?: 0L,
                )
            }
        }
    }

    suspend fun rename(userId: String, id: String, name: String): Device {
        val clean = name.trim().take(120).ifBlank { throw ApiError.badRequest("Give it a name") }
        if (db.tx { update("UPDATE devices SET name = ? WHERE id = ? AND user_id = ?", clean, id, userId) } == 0) throw ApiError.notFound("No such device")
        return list(userId).first { it.id == id }
    }

    /** Forgets a device and everything it recorded. */
    suspend fun delete(userId: String, id: String) {
        if (db.tx { update("DELETE FROM devices WHERE id = ? AND user_id = ?", id, userId) } == 0) throw ApiError.notFound("No such device")
    }
}

/** Readings, nights and workouts. */
class Records(
    private val db: Database,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Someone's readings were added or removed ([DeviceStore.samplesChanged]: their devices' counts). */
    private val samplesChanged: (userId: String) -> Unit = {},
) {
    /** Each of the person's devices, by id: its name and kind, for combining their readings. */
    suspend fun deviceRefs(userId: String): Map<String, DeviceRef> = db.tx {
        query("SELECT id, name, kind FROM devices WHERE user_id = ?", userId) { row ->
            DeviceRef(row.string("id"), row.string("name"), runCatching { DeviceKind.valueOf(row.string("kind")) }.getOrNull())
        }
    }.associateBy { it.id }

    // ---- Samples ----

    fun putSamples(tx: Tx, userId: String, deviceId: String, samples: List<Sample>): Int = tx.batch(
        """INSERT INTO samples (user_id, device_id, metric, start, end, value) VALUES (?, ?, ?, ?, ?, ?)
           ON CONFLICT (user_id, device_id, metric, start) DO UPDATE SET end = excluded.end, value = excluded.value""",
        samples.map { arrayOf<Any?>(userId, deviceId, it.metric, it.start, it.end, it.value) },
    ).let { if (samples.isNotEmpty()) samplesChanged(userId); samples.size }

    /**
     * [metric]'s readings that start in [from, to), oldest first, as times and values only: what a
     * chart needs, without the devices (a year of minute-by-minute heart rate is half a million).
     */
    suspend fun points(userId: String, metric: Metric, from: Long, to: Long): List<com.health.api.Point> = db.tx {
        query(
            "SELECT start, value FROM samples WHERE user_id = ? AND metric = ? AND start >= ? AND start < ? ORDER BY start",
            userId, metric, from, to,
        ) { row -> com.health.api.Point(row.long(1), row.double(2)) }
    }

    /** Whether [userId] has any [metric] reading since [from]. */
    suspend fun has(userId: String, metric: Metric, from: Long): Boolean = db.tx {
        one("SELECT 1 FROM samples WHERE user_id = ? AND metric = ? AND start >= ? LIMIT 1", userId, metric, from) { true } ?: false
    }

    /** Every reading that starts in [from, to), oldest first. */
    suspend fun samples(userId: String, from: Long, to: Long, metrics: Collection<Metric>? = null): List<StoredSample> = db.tx {
        val some = metrics?.takeIf { it.isNotEmpty() }
        val read = SampleReader()
        if (some == null) query("$SAMPLE_COLUMNS WHERE s.user_id = ? AND s.start >= ? AND s.start < ? ORDER BY s.start", userId, from, to, map = read::row).filterNotNull()
        else query("$SAMPLE_COLUMNS_BY_METRIC WHERE s.user_id = ? AND s.metric IN (${metricList(some)}) AND s.start >= ? AND s.start < ? ORDER BY s.start, s.id", userId, from, to, map = read::row).filterNotNull()
    }

    private fun metricList(metrics: Collection<Metric>) = metrics.joinToString(",") { "'${it.name}'" }

    /**
     * For each of [spans] (both ends included), the readings of [metrics] that start in it, oldest
     * first: each night's own, say, rather than every reading over the weeks between them.
     */
    suspend fun samplesDuring(userId: String, spans: List<LongRange>, metrics: Collection<Metric>): List<List<StoredSample>> = db.tx {
        val read = SampleReader()
        spans.map { span ->
            if (span.isEmpty() || metrics.isEmpty()) emptyList()
            else query("$SAMPLE_COLUMNS_BY_METRIC WHERE s.user_id = ? AND s.metric IN (${metricList(metrics)}) AND s.start >= ? AND s.start <= ? ORDER BY s.start, s.id", userId, span.first, span.last, map = read::row).filterNotNull()
        }
    }

    /** [metric]'s readings that start at exactly one of [starts] (a blood pressure reading's pulse, say), oldest first. */
    suspend fun samplesAt(userId: String, metric: Metric, starts: Collection<Long>): List<StoredSample> {
        if (starts.isEmpty()) return emptyList()
        return db.tx {
            val read = SampleReader()
            starts.distinct().sorted().chunked(500).flatMap { chunk ->
                query(
                    "$SAMPLE_COLUMNS WHERE s.user_id = ? AND s.metric = ? AND s.start IN (${chunk.joinToString(",") { "?" }}) ORDER BY s.start",
                    userId, metric, *chunk.toTypedArray(), map = read::row,
                ).filterNotNull()
            }
        }
    }

    /**
     * Rows of [SAMPLE_COLUMNS] as readings, by position: a day's work-out reads thousands, so each
     * device's id and name are read once and shared, and the metric is looked up, not parsed each time.
     */
    private class SampleReader {
        private val devices = HashMap<String, Pair<String, Boolean>>()
        private val ids = HashMap<String, String>()

        fun row(row: Row): StoredSample? {
            val metric = METRICS[row.string(3)] ?: return null
            val deviceId = row.string(2).let { ids.getOrPut(it) { it } }
            val (name, manual) = devices.getOrPut(deviceId) { row.string(7) to (row.string(8) == DeviceKind.MANUAL.name) }
            return StoredSample(row.long(1), deviceId, name, manual, metric, row.long(4), row.longOrNull(5), row.double(6))
        }
    }

    /** The latest reading of [metric] before [before]. */
    suspend fun latest(userId: String, metric: Metric, before: Long): StoredSample? =
        samplesBefore(userId, metric, before, 1).firstOrNull()

    suspend fun samplesBefore(userId: String, metric: Metric, before: Long, limit: Int): List<StoredSample> = db.tx {
        val read = SampleReader()
        query("$SAMPLE_COLUMNS WHERE s.user_id = ? AND s.metric = ? AND s.start < ? ORDER BY s.start DESC LIMIT ?", userId, metric, before, limit, map = read::row)
            .filterNotNull()
    }

    /** Deletes a reading the person entered (not one a device recorded). Returns when it was. */
    suspend fun deleteManualSample(userId: String, id: Long): Long = db.tx {
        val start = one(
            """SELECT s.start FROM samples s JOIN devices d ON d.id = s.device_id
               WHERE s.id = ? AND s.user_id = ? AND d.kind = 'MANUAL'""",
            id, userId,
        ) { it.long("start") } ?: throw ApiError.notFound("No such entry (only ones entered by hand can be deleted)")
        update("DELETE FROM samples WHERE id = ?", id)
        samplesChanged(userId)
        start
    }

    // ---- Sleep ----

    fun putSleep(tx: Tx, userId: String, deviceId: String, sessions: List<SleepSession>, manual: Boolean): List<String> = sessions.map { session ->
        val id = tx.one("SELECT id FROM sleep_sessions WHERE user_id = ? AND device_id = ? AND start = ?", userId, deviceId, session.start) { it.string("id") }
            ?: Random.id()
        tx.update(
            """INSERT INTO sleep_sessions (id, user_id, device_id, start, end, stages, manual, note) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (user_id, device_id, start) DO UPDATE SET end = excluded.end, stages = excluded.stages, note = excluded.note""",
            id, userId, deviceId, session.start, session.end, ApiJson.encodeToString(StagesSerializer, session.stages), manual, session.note?.take(1000),
        )
        id
    }

    /** Sessions that end in [from, to). */
    suspend fun sleep(userId: String, from: Long, to: Long): List<SleepSession> = db.tx {
        query(
            """SELECT s.*, d.name AS device_name FROM sleep_sessions s JOIN devices d ON d.id = s.device_id
               WHERE s.user_id = ? AND s.end >= ? AND s.end < ? ORDER BY s.end""",
            userId, from, to, map = ::toSleep,
        )
    }

    suspend fun deleteSleep(userId: String, id: String): SleepSession = db.tx {
        val session = one(
            "SELECT s.*, d.name AS device_name FROM sleep_sessions s JOIN devices d ON d.id = s.device_id WHERE s.id = ? AND s.user_id = ?",
            id, userId, map = ::toSleep,
        ) ?: throw ApiError.notFound("No such night")
        update("DELETE FROM sleep_sessions WHERE id = ?", id)
        session
    }

    private fun toSleep(row: Row) = SleepSession(
        start = row.long("start"),
        end = row.long("end"),
        stages = runCatching { ApiJson.decodeFromString(StagesSerializer, row.string("stages")) }.getOrDefault(emptyList()),
        id = row.string("id"),
        deviceId = row.string("device_id"),
        source = row.string("device_name"),
        manual = row.bool("manual"),
        note = row.stringOrNull("note"),
    )

    // ---- Workouts ----

    fun putWorkouts(tx: Tx, userId: String, deviceId: String, workouts: List<Workout>, manual: Boolean): List<String> = workouts.map { w ->
        val id = w.id?.takeIf { manual }
            ?: tx.one("SELECT id FROM workouts WHERE user_id = ? AND device_id = ? AND start = ?", userId, deviceId, w.start) { it.string("id") }
            ?: Random.id()
        tx.update(
            """INSERT INTO workouts (id, user_id, device_id, type, start, end, name, distance_m, active_calories, avg_hr, max_hr, steps, effort, note, manual)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (id) DO UPDATE SET type = excluded.type, start = excluded.start, end = excluded.end, name = excluded.name,
                 distance_m = excluded.distance_m, active_calories = excluded.active_calories, avg_hr = excluded.avg_hr, max_hr = excluded.max_hr,
                 steps = excluded.steps, effort = excluded.effort, note = excluded.note
               ON CONFLICT (user_id, device_id, start) DO UPDATE SET type = excluded.type, end = excluded.end, name = excluded.name,
                 distance_m = excluded.distance_m, active_calories = excluded.active_calories, avg_hr = excluded.avg_hr, max_hr = excluded.max_hr,
                 steps = excluded.steps, effort = excluded.effort, note = excluded.note""",
            id, userId, deviceId, w.type, w.start, w.end, w.name?.take(120), w.distanceM, w.activeCalories, w.avgHeartRate, w.maxHeartRate,
            w.steps, w.effort, w.note?.take(2000), manual,
        )
        id
    }

    /** The id of the device's workout starting at [start], if there is one. */
    fun workoutAt(tx: Tx, userId: String, deviceId: String, start: Long): String? =
        tx.one("SELECT id FROM workouts WHERE user_id = ? AND device_id = ? AND start = ?", userId, deviceId, start) { it.string("id") }

    /** Workouts that start in [from, to), newest first. */
    suspend fun workouts(userId: String, from: Long, to: Long): List<Workout> = db.tx {
        query(
            """SELECT w.*, d.name AS device_name FROM workouts w JOIN devices d ON d.id = w.device_id
               WHERE w.user_id = ? AND w.start >= ? AND w.start < ? ORDER BY w.start DESC""",
            userId, from, to, map = ::toWorkout,
        )
    }

    suspend fun workout(userId: String, id: String): Workout? = db.tx {
        one("SELECT w.*, d.name AS device_name FROM workouts w JOIN devices d ON d.id = w.device_id WHERE w.id = ? AND w.user_id = ?", id, userId, map = ::toWorkout)
    }

    suspend fun deleteWorkout(userId: String, id: String): Workout = db.tx {
        val workout = one(
            "SELECT w.*, d.name AS device_name FROM workouts w JOIN devices d ON d.id = w.device_id WHERE w.id = ? AND w.user_id = ?",
            id, userId, map = ::toWorkout,
        ) ?: throw ApiError.notFound("No such workout")
        update("DELETE FROM workouts WHERE id = ?", id)
        workout
    }

    private fun toWorkout(row: Row) = Workout(
        type = runCatching { WorkoutType.valueOf(row.string("type")) }.getOrDefault(WorkoutType.OTHER),
        start = row.long("start"),
        end = row.long("end"),
        name = row.stringOrNull("name"),
        distanceM = row.doubleOrNull("distance_m"),
        activeCalories = row.doubleOrNull("active_calories"),
        avgHeartRate = row.doubleOrNull("avg_hr"),
        maxHeartRate = row.doubleOrNull("max_hr"),
        steps = row.intOrNull("steps"),
        effort = row.intOrNull("effort"),
        note = row.stringOrNull("note"),
        id = row.string("id"),
        deviceId = row.string("device_id"),
        source = row.string("device_name"),
        manual = row.bool("manual"),
    )

    companion object {
        val StagesSerializer = ListSerializer(StageSpan.serializer())

        /** A reading and its device, in the order [SampleReader] reads them. */
        private const val SAMPLE_COLUMNS = """SELECT s.id, s.device_id, s.metric, s.start, s.end, s.value, d.name AS device_name, d.kind AS device_kind
               FROM samples s JOIN devices d ON d.id = s.device_id"""

        /**
         * [SAMPLE_COLUMNS] for some metrics only, by `samples(user_id, metric, start)`. With two or
         * more metrics SQLite would otherwise take `samples(user_id, start)` to save sorting, and read
         * every reading in the span (a year's blood pressure read half a million heart rates).
         * Ordered by `start, s.id` as the other index gives them, so the order is the same.
         */
        private const val SAMPLE_COLUMNS_BY_METRIC = """SELECT s.id, s.device_id, s.metric, s.start, s.end, s.value, d.name AS device_name, d.kind AS device_kind
               FROM samples s INDEXED BY samples_metric JOIN devices d ON d.id = s.device_id"""

        /** Each metric by its stored name; one no longer known isn't here (and its readings are left out). */
        private val METRICS: Map<String, Metric> = Metric.entries.associateBy { it.name }
    }
}

/** A reading as stored, with where it came from. */
data class StoredSample(
    val id: Long,
    val deviceId: String,
    val deviceName: String,
    val manual: Boolean,
    val metric: Metric,
    val start: Long,
    val end: Long?,
    val value: Double,
) {
    fun toApi() = Sample(metric, start, end, value, id, deviceName)
}
