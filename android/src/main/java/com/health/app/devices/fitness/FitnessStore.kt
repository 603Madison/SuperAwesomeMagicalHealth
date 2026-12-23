package com.health.app.devices.fitness

import android.content.Context
import android.util.Log
import com.health.api.ApiJson
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.Sample
import com.health.api.WorkoutType
import com.health.app.attempt
import com.health.app.sync.Collected
import com.health.app.sync.Conduit
import com.health.app.sync.Outbox
import com.health.app.sync.SyncStore
import com.health.app.sync.chunked
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.io.File

/** A fitness sensor or machine paired with this phone; a bike sensor's wheel size in millimetres. */
@Serializable
data class PairedSensor(
    val address: String,
    val name: String,
    val kind: SensorKind,
    val battery: Int? = null,
    val wheelMm: Int = CscMath.DEFAULT_WHEEL_MM,
) {
    val deviceKind: DeviceKind get() = if (kind == SensorKind.MACHINE) DeviceKind.FITNESS_MACHINE else DeviceKind.FITNESS_SENSOR
    fun info(): DeviceInfo = DeviceInfo(deviceKind, address, name, model = kind.label, battery = battery)
}

/** A workout being recorded: from which sensor, and what it has so far. */
@Serializable
data class FitnessRecording(val address: String, val session: FitnessSessionState)

/** What's waiting for the server, each numbered ([seq] is the sync cursor). */
@Serializable
data class PendingFitness(val seq: Long, val batch: IngestBatch)

@Serializable
data class FitnessKept(
    val sensors: List<PairedSensor> = emptyList(),
    val recording: FitnessRecording? = null,
    val nextSeq: Long = 1,
    val pending: List<PendingFitness> = emptyList(),
    /** Finished minutes of the recording under way, sent with its workout when it ends. */
    val minutes: List<Sample> = emptyList(),
)

/**
 * The fitness sensors paired with this phone, the workout being recorded, and finished workouts
 * waiting for the server: in one file, written whole each time, so a recording survives the app
 * being closed.
 */
class FitnessStore(context: Context, private val file: File = File(context.filesDir, "fitness-sensors.json")) {
    private var kept: FitnessKept = read()
    private val _sensors = MutableStateFlow(kept.sensors)
    val sensors: StateFlow<List<PairedSensor>> = _sensors.asStateFlow()
    private val _recording = MutableStateFlow(kept.recording)
    val recording: StateFlow<FitnessRecording?> = _recording.asStateFlow()

    fun sensor(address: String): PairedSensor? = kept.sensors.firstOrNull { it.address == address }

    @Synchronized
    fun pair(sensor: PairedSensor) = change { it.copy(sensors = it.sensors.filterNot { s -> s.address == sensor.address } + sensor) }

    @Synchronized
    fun forget(address: String) = change { it.copy(sensors = it.sensors.filterNot { s -> s.address == address }) }

    @Synchronized
    fun update(address: String, f: (PairedSensor) -> PairedSensor) = change { it.copy(sensors = it.sensors.map { s -> if (s.address == address) f(s) else s }) }

    /** Starts a [type] workout with [address] at [now]; one already under way carries on. */
    @Synchronized
    fun start(address: String, type: WorkoutType, now: Long): FitnessRecording? {
        kept.recording?.let { return it }
        val sensor = sensor(address) ?: return null
        val recording = FitnessRecording(address, FitnessSession.start(now, type, sensor.wheelMm))
        change { it.copy(recording = recording, minutes = emptyList()) }
        return recording
    }

    /** A reading at [at] from the sensor being recorded. Saved now and then, not on every one (a sensor sends each second). */
    @Synchronized
    fun record(r: FitnessReading, at: Long) {
        val recording = kept.recording ?: return
        val (session, minutes) = FitnessSession.add(recording.session, r, at)
        val next = kept.copy(recording = recording.copy(session = session), minutes = kept.minutes + minutes)
        kept = next
        _recording.value = next.recording
        if (minutes.isNotEmpty()) save()
    }

    /** Stops the workout at [now]: it waits for the server with its distance line. Returns whether there was one worth keeping. */
    @Synchronized
    fun stop(now: Long): Boolean {
        val recording = kept.recording ?: return false
        val sensor = sensor(recording.address)
        val (_, last) = FitnessSession.minutes(recording.session, now + 60_000)
        val workout = FitnessSession.workout(recording.session, now, deviceId = recording.address)
        val device = sensor?.info() ?: DeviceInfo(DeviceKind.FITNESS_SENSOR, recording.address, "Fitness sensor")
        change { k ->
            if (workout == null) {
                k.copy(recording = null, minutes = emptyList())
            } else {
                val batch = IngestBatch(device, samples = k.minutes + last, workouts = listOf(workout))
                k.copy(recording = null, minutes = emptyList(), nextSeq = k.nextSeq + 1, pending = (k.pending + PendingFitness(k.nextSeq, batch)).takeLast(200))
            }
        }
        return workout != null
    }

    /** What's waiting after [sent]; those up to it are let go. */
    @Synchronized
    fun waiting(sent: Long?): List<PendingFitness> {
        if (sent != null && kept.pending.any { it.seq <= sent }) change { it.copy(pending = it.pending.filter { p -> p.seq > sent }) }
        return kept.pending
    }

    /** Signing out: the sensors, any recording and what's waiting all go. */
    @Synchronized
    fun clear() = change { FitnessKept(nextSeq = it.nextSeq) }

    private fun change(f: (FitnessKept) -> FitnessKept) {
        kept = f(kept)
        _sensors.value = kept.sensors
        _recording.value = kept.recording
        save()
    }

    private fun save() {
        attempt {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(ApiJson.encodeToString(FitnessKept.serializer(), kept))
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        }.onFailure { Log.w(TAG, "Couldn't keep the fitness sensors' workouts", it) }
    }

    private fun read(): FitnessKept =
        attempt { file.takeIf { it.exists() }?.readText()?.let { ApiJson.decodeFromString(FitnessKept.serializer(), it) } }.getOrNull() ?: FitnessKept()

    private companion object {
        const val TAG = "FitnessStore"
    }
}

/** Workouts recorded from fitness sensors on their way to the server. */
class FitnessConduit(private val store: FitnessStore, private val syncStore: SyncStore) : Conduit {
    override val id = ID
    override val title = "Bike, running and fitness machine sensors"

    override suspend fun ready(): Boolean = store.waiting(syncStore.cursor(ID)).isNotEmpty()

    override suspend fun collect(since: Long?): Collected {
        val waiting = store.waiting(since)
        if (waiting.isEmpty()) return Collected(emptyList(), since)
        return Collected(waiting.map { it.batch }, waiting.maxOf { it.seq })
    }

    /** Signing out: what's waiting stays with [account] (its outbox) when [keep], else it goes. */
    fun signedOut(account: String?, keep: Boolean, outbox: Outbox) {
        val waiting = store.waiting(syncStore.cursor(ID))
        if (keep && account != null) waiting.flatMap { it.batch.chunked() }.forEach { outbox.add(account, it) }
        store.clear()
    }

    companion object {
        const val ID = "fitness_sensors"
    }
}
