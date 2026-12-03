package com.health.app.devices.vitals

import android.util.Log
import com.health.api.ApiJson
import com.health.api.BloodPressure
import com.health.api.DeviceInfo
import com.health.api.GlucoseContext
import com.health.api.GlucoseReading
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Sample
import com.health.api.Units
import com.health.app.attempt
import kotlinx.serialization.Serializable
import java.io.File
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/**
 * One reading from a standard health device, ready for the server: a blood pressure, a glucose,
 * or samples (a weight with its body composition, a temperature, a blood oxygen with its pulse).
 */
@Serializable
data class MonitorReading(
    val at: Long,
    /** What tells a re-sent reading from a new one: the device's own time for it (where it knows it) and its values. */
    val key: String,
    val bloodPressure: BloodPressure? = null,
    val glucose: GlucoseReading? = null,
    val samples: List<Sample> = emptyList(),
    /** What the device noticed about it, in plain words ("you moved", "irregular pulse"). */
    val notes: List<String> = emptyList(),
    /** The device didn't say when it was taken: [at] is when it arrived, so a resend is told apart by its values alone. */
    val untimed: Boolean = false,
    /** Set by [MonitorReadings]: the order it arrived in (the conduit's sync cursor), and its device. */
    val seq: Long = 0,
    val address: String = "",
)

/** Readings as each profile's fields become the app's: pure, so it's tested without a device. */
object MonitorMapping {
    private fun round(v: Double, places: Int): Double {
        val f = Math.pow(10.0, places.toDouble())
        return Math.round(v * f) / f
    }

    private fun key(prefix: String, time: Any?, vararg values: Any?) = "$prefix|${time ?: "?"}|" + values.joinToString(",") { it?.toString() ?: "" }

    fun bloodPressure(r: VitalsProtocol.BpReading, zone: ZoneId, now: Long): MonitorReading {
        val at = VitalsProtocol.epoch(r.time, zone, now)
        val irregular = r.status?.irregularPulse
        return MonitorReading(
            at, key("bp", r.time, r.systolic, r.diastolic, r.pulse),
            bloodPressure = BloodPressure(at, r.systolic, r.diastolic, r.pulse, irregularPulse = irregular),
            notes = listOfNotNull("irregular pulse".takeIf { irregular == true }) + r.status?.notes().orEmpty(),
            untimed = r.time == null,
        )
    }

    /** Null for what isn't the person's glucose: a control solution test, a fault, or no value. */
    fun glucose(r: VitalsProtocol.GlucoseRecord, context: VitalsProtocol.GlucoseContextInfo?, zone: ZoneId, now: Long): MonitorReading? {
        if (r.controlSolution || r.faulty) return null
        val mmol = r.mmolL ?: return null
        val at = VitalsProtocol.epoch(r.time, zone, now)
        val beyond = if (r.beyondRange) (if (mmol >= 10) "higher than the meter can read" else "lower than the meter can read") else null
        val note = listOfNotNull(context?.note(), beyond).joinToString("; ").ifEmpty { null }
        return MonitorReading(
            at, key("glucose", r.time, r.sequence, round(mmol, 2)),
            glucose = GlucoseReading(at, round(mmol, 2), context?.meal ?: GlucoseContext.OTHER, note = note),
            notes = listOfNotNull(beyond, VitalsProtocol.sampleSite(r.location)?.let { "from the $it" }.takeIf { r.location != 1 }),
            untimed = r.time == null,
        )
    }

    /**
     * A weighing, with what a body composition scale measured with it ([composition], sent apart
     * on the same scale): weight, body fat, muscle and water as a share of weight.
     */
    fun weighing(w: VitalsProtocol.WeightReading?, composition: VitalsProtocol.BodyComposition?, zone: ZoneId, now: Long): MonitorReading? {
        val kg = w?.kg ?: composition?.weightKg ?: return null
        val time = w?.time ?: composition?.time
        val at = VitalsProtocol.epoch(time, zone, now)
        val samples = listOfNotNull(
            Sample(Metric.WEIGHT, at, value = round(kg, 2)),
            composition?.fatPercent?.let { Sample(Metric.BODY_FAT, at, value = round(it, 1)) },
            composition?.muscleKg?.let { Sample(Metric.MUSCLE_MASS, at, value = round(it, 2)) },
            composition?.waterPercent(kg)?.takeIf { it in 20.0..85.0 }?.let { Sample(Metric.BODY_WATER, at, value = round(it, 1)) },
        )
        return MonitorReading(at, key("weight", time, round(kg, 2), composition?.fatPercent), samples = samples, untimed = time == null)
    }

    fun temperature(t: VitalsProtocol.TemperatureReading, zone: ZoneId, now: Long): MonitorReading {
        val at = VitalsProtocol.epoch(t.time, zone, now)
        return MonitorReading(
            at, key("temperature", t.time, round(t.celsius, 2)),
            samples = listOf(Sample(Metric.BODY_TEMPERATURE, at, value = round(t.celsius, 2))),
            notes = listOfNotNull(t.site?.let { "taken: ${it.label}" }),
            untimed = t.time == null,
        )
    }

    fun oximeter(r: VitalsProtocol.PlxReading, zone: ZoneId, now: Long): MonitorReading {
        val at = VitalsProtocol.epoch(r.time, zone, now)
        return MonitorReading(
            at, key("spo2", r.time, round(r.spo2, 1), r.pulse?.roundToInt()),
            samples = listOfNotNull(Sample(Metric.SPO2, at, value = round(r.spo2, 1)), r.pulse?.let { Sample(Metric.HEART_RATE, at, value = it.roundToInt().toDouble()) }),
            untimed = r.time == null,
        )
    }

    /**
     * A pulse oximeter's continuous readings (about one a second, each at [Pair.first]) as one a
     * minute: the minute's average, where at least three readings were good.
     */
    fun oximeterMinutes(readings: List<Pair<Long, VitalsProtocol.PlxReading>>): List<MonitorReading> =
        readings.groupBy { it.first / 60_000 }.toSortedMap().mapNotNull { (minute, list) ->
            if (list.size < 3) return@mapNotNull null
            val at = minute * 60_000
            val spo2 = round(list.map { it.second.spo2 }.average(), 1)
            val pulse = list.mapNotNull { it.second.pulse }.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
            MonitorReading(
                at, key("spo2-minute", at, spo2, pulse),
                samples = listOfNotNull(Sample(Metric.SPO2, at, value = spo2), pulse?.let { Sample(Metric.HEART_RATE, at, value = it.toDouble()) }),
            )
        }

    /** A scale's weighings and body compositions, paired: by time where they have one (within a minute), else in the order they came. */
    fun weighings(
        weights: List<VitalsProtocol.WeightReading>,
        compositions: List<VitalsProtocol.BodyComposition>,
        zone: ZoneId,
        now: Long,
    ): List<MonitorReading> {
        val left = compositions.toMutableList()
        val out = weights.map { w ->
            val match = left.firstOrNull { c ->
                if (w.time != null && c.time != null) kotlin.math.abs(java.time.Duration.between(w.time, c.time).seconds) <= 60 else w.time == null || c.time == null
            }
            match?.let { left.remove(it) }
            weighing(w, match, zone, now)
        }
        // A body composition sent without a weighing of its own carries its weight, or isn't kept.
        return (out + left.map { weighing(null, it, zone, now) }).filterNotNull()
    }

    /** What the server is sent: one batch for the device. */
    fun batch(device: DeviceInfo, readings: List<MonitorReading>): IngestBatch = IngestBatch(
        device,
        samples = readings.flatMap { it.samples },
        bloodPressure = readings.mapNotNull { it.bloodPressure },
        glucose = readings.mapNotNull { it.glucose },
    )
}

/** A reading in a line, for the device page: "128/82 mmHg, pulse 66", "37.9 °C", "96% · 64 bpm". */
object MonitorText {
    fun value(r: MonitorReading, units: Units, glucoseMgDl: Boolean = false): String {
        r.bloodPressure?.let { bp -> return "${bp.systolic}/${bp.diastolic} mmHg" + (bp.pulse?.let { ", pulse $it" } ?: "") }
        r.glucose?.let { g ->
            return if (glucoseMgDl) "${(g.mmolL * VitalsProtocol.MG_PER_MMOL).roundToInt()} mg/dL" else String.format(Locale.getDefault(), "%.1f mmol/L", g.mmolL)
        }
        fun of(m: Metric) = r.samples.firstOrNull { it.metric == m }?.value
        of(Metric.BODY_TEMPERATURE)?.let { c ->
            return if (units == Units.IMPERIAL) String.format(Locale.getDefault(), "%.1f °F", c * 1.8 + 32) else String.format(Locale.getDefault(), "%.1f °C", c)
        }
        of(Metric.WEIGHT)?.let { kg ->
            val weight = if (units == Units.IMPERIAL) String.format(Locale.getDefault(), "%.1f lb", kg / VitalsProtocol.KG_PER_LB) else String.format(Locale.getDefault(), "%.1f kg", kg)
            return weight + (of(Metric.BODY_FAT)?.let { String.format(Locale.getDefault(), ", body fat %.1f%%", it) } ?: "")
        }
        of(Metric.SPO2)?.let { s -> return "${s.roundToInt()}% blood oxygen" + (of(Metric.HEART_RATE)?.let { ", pulse ${it.roundToInt()}" } ?: "") }
        return "A reading"
    }
}

/** What waits on the phone for the server, and what each device has sent before. */
@Serializable
data class MonitorPending(
    val nextSeq: Long = 1,
    val readings: List<MonitorReading> = emptyList(),
    /** Each device's readings' keys, with when each arrived: a resend of one of these isn't kept again. */
    val seen: Map<String, Map<String, Long>> = emptyMap(),
    val devices: Map<String, DeviceInfo> = emptyMap(),
)

/**
 * Readings from standard health devices, kept in a file until the server (or the outbox) has
 * them, as the strap's are. A device often sends its whole memory each time it connects: what it
 * sent before (the same time and values) isn't kept again. One that doesn't know the time is told
 * apart by its values alone, for [UNTIMED_MS].
 */
class MonitorReadings(private val file: File) {
    private var pending: MonitorPending = read()

    /** Keeps what's new among [readings] from [device]; returns the ones kept. */
    @Synchronized
    fun add(device: DeviceInfo, readings: List<MonitorReading>, now: Long): List<MonitorReading> {
        val address = device.identifier
        val seen = (pending.seen[address] ?: emptyMap()).filterValues { it > now - KEEP_SEEN_MS }.toMutableMap()
        var seq = pending.nextSeq
        val kept = ArrayList<MonitorReading>()
        for (r in readings.sortedBy { it.at }) {
            val earlier = seen[r.key]
            if (earlier != null && (!r.untimed || now - earlier < UNTIMED_MS)) continue
            seen[r.key] = now
            kept += r.copy(seq = seq++, address = address)
        }
        val trimmed = if (seen.size > MAX_SEEN) seen.entries.sortedByDescending { it.value }.take(MAX_SEEN).associate { it.key to it.value } else seen
        pending = pending.copy(
            nextSeq = seq,
            readings = (pending.readings + kept).takeLast(MAX_WAITING),
            seen = pending.seen + (address to trimmed),
            devices = pending.devices + (address to device),
        )
        save()
        return kept
    }

    /** The readings waiting after [sent] (the conduit's sync cursor), oldest first; those up to it are let go. */
    @Synchronized
    fun waiting(sent: Long?): List<MonitorReading> {
        if (sent != null && pending.readings.any { it.seq <= sent }) {
            pending = pending.copy(readings = pending.readings.filter { it.seq > sent })
            save()
        }
        return pending.readings
    }

    /** The device [address] as the server was told about it when its readings came. */
    @Synchronized
    fun device(address: String): DeviceInfo? = pending.devices[address]

    /** Forgets what [address] sent before (pairing it again starts afresh); its waiting readings still go. */
    @Synchronized
    fun forget(address: String) {
        pending = pending.copy(seen = pending.seen - address)
        save()
    }

    /** Everything goes (signing out). */
    @Synchronized
    fun clear() {
        pending = MonitorPending(nextSeq = pending.nextSeq)
        save()
    }

    private fun save() {
        attempt {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(ApiJson.encodeToString(MonitorPending.serializer(), pending))
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        }.onFailure { Log.w(TAG, "Couldn't keep the devices' readings", it) }
    }

    private fun read(): MonitorPending =
        attempt { file.takeIf { it.exists() }?.readText()?.let { ApiJson.decodeFromString(MonitorPending.serializer(), it) } }.getOrNull() ?: MonitorPending()

    companion object {
        private const val TAG = "MonitorReadings"
        /** A reading without a time, with the same values as one this long ago, is the same one sent again. */
        const val UNTIMED_MS = 12 * 3_600_000L
        /** What a device sent is remembered for about a year and a half (a meter's memory reaches back that far). */
        private const val KEEP_SEEN_MS = 550L * 24 * 3_600_000
        private const val MAX_SEEN = 3_000
        private const val MAX_WAITING = 10_000
    }
}
