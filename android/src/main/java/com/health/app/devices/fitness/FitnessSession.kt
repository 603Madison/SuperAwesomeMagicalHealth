package com.health.app.devices.fitness

import com.health.api.Metric
import com.health.api.Sample
import com.health.api.Workout
import com.health.api.WorkoutType
import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A workout being recorded from a fitness sensor, kept as it goes (so it survives the app being
 * closed): distance, speed, cadence, power, heart rate and calories where the sensor tells them.
 */
@Serializable
data class FitnessSessionState(
    val since: Long,
    val type: WorkoutType,
    val wheelMm: Int = CscMath.DEFAULT_WHEEL_MM,
    val lastAt: Long? = null,
    val distanceM: Double = 0.0,
    val steps: Double = 0.0,
    val kcal: Double = 0.0,
    val movingMs: Long = 0,
    val maxSpeedMs: Double = 0.0,
    val cadenceSum: Double = 0.0,
    val cadenceCount: Int = 0,
    val powerSum: Double = 0.0,
    val powerCount: Int = 0,
    val heartSum: Double = 0.0,
    val heartCount: Int = 0,
    val heartMax: Int = 0,
    val wheelRevs: Long? = null,
    val wheelTime: Int? = null,
    val crankRevs: Int? = null,
    val crankTime: Int? = null,
    val deviceDistance: Double? = null,
    val deviceKcal: Double? = null,
    /** The minute being counted for the distance line, and the distance when it began. */
    val minuteStart: Long? = null,
    val minuteDistance: Double = 0.0,
    /** What it shows live: the latest speed and cadence. */
    val speedMs: Double? = null,
    val cadence: Double? = null,
    val powerW: Double? = null,
    val heartRate: Int? = null,
)

/** Pure: each reading folds into the state; finished minutes come out as distance samples. */
object FitnessSession {
    private const val MINUTE = 60_000L

    /** Readings further apart than this (a dropped connection) aren't joined up by time. */
    private const val GAP_MS = 10_000L

    /** Faster than this (m/s, about 108 km/h) is a misreading, not a ride. */
    private const val MAX_SPEED = 30.0

    fun start(since: Long, type: WorkoutType, wheelMm: Int = CscMath.DEFAULT_WHEEL_MM) = FitnessSessionState(since, type, wheelMm)

    /** [s] with reading [r] at [at]; and the distance of each minute that finished on the way. */
    fun add(s: FitnessSessionState, r: FitnessReading, at: Long): Pair<FitnessSessionState, List<Sample>> {
        val dt = s.lastAt?.let { at - it }?.takeIf { it in 1..GAP_MS }
        var next = s.copy(lastAt = at)
        var speed: Double? = r.speedMs
        var cadence: Double? = r.cadence
        var addDistance = 0.0

        // A CSC sensor: counters into distance, speed and cadence.
        if (r.wheelRevs != null && r.wheelTime != null) {
            val before = s.wheelRevs
            val beforeTime = s.wheelTime
            if (before != null && beforeTime != null) {
                val revs = CscMath.wheelDelta(before, r.wheelRevs)
                val ticks = CscMath.delta16(beforeTime, r.wheelTime)
                val v = CscMath.speed(revs, ticks, s.wheelMm)
                if (v != null && v <= MAX_SPEED) {
                    speed = v
                    addDistance += revs * s.wheelMm / 1000.0
                } else if (revs == 0L) {
                    speed = 0.0
                }
            }
            next = next.copy(wheelRevs = r.wheelRevs, wheelTime = r.wheelTime)
        }
        if (r.crankRevs != null && r.crankTime != null) {
            val before = s.crankRevs
            val beforeTime = s.crankTime
            if (before != null && beforeTime != null) {
                val revs = CscMath.delta16(before, r.crankRevs)
                val ticks = CscMath.delta16(beforeTime, r.crankTime)
                cadence = CscMath.cadence(revs, ticks)?.takeIf { it <= 250 } ?: if (revs == 0) 0.0 else null
            }
            next = next.copy(crankRevs = r.crankRevs, crankTime = r.crankTime)
        }

        // A device's own distance count: what it added since the last (a reset or a misreading adds nothing).
        if (r.distanceM != null) {
            val prev = s.deviceDistance
            if (prev != null && r.distanceM >= prev && r.distanceM - prev < 1000) addDistance += r.distanceM - prev
            next = next.copy(deviceDistance = r.distanceM)
        } else if (r.wheelRevs == null && speed != null && dt != null && speed <= MAX_SPEED) {
            addDistance += speed * dt / 1000.0
        }
        if (r.kcal != null) {
            val prev = s.deviceKcal
            if (prev != null && r.kcal >= prev && r.kcal - prev < 200) next = next.copy(kcal = next.kcal + (r.kcal - prev))
            next = next.copy(deviceKcal = r.kcal)
        }
        // Steps from a running sensor's or a cross trainer's cadence (steps a minute).
        if (dt != null && cadence != null && (s.type == WorkoutType.RUN || s.type == WorkoutType.WALK || s.type == WorkoutType.ELLIPTICAL)) {
            next = next.copy(steps = next.steps + cadence * dt / MINUTE)
        }
        val moving = (speed ?: 0.0) > 0.3 || (cadence ?: 0.0) > 5
        next = next.copy(
            distanceM = next.distanceM + addDistance,
            movingMs = next.movingMs + if (moving && dt != null) dt else 0,
            maxSpeedMs = max(next.maxSpeedMs, speed?.takeIf { it <= MAX_SPEED } ?: 0.0),
            cadenceSum = next.cadenceSum + if (moving && cadence != null) cadence else 0.0,
            cadenceCount = next.cadenceCount + if (moving && cadence != null) 1 else 0,
            powerSum = next.powerSum + (r.powerW?.takeIf { it > 0 } ?: 0.0),
            powerCount = next.powerCount + if ((r.powerW ?: 0.0) > 0) 1 else 0,
            heartSum = next.heartSum + (r.heartRate ?: 0),
            heartCount = next.heartCount + if (r.heartRate != null) 1 else 0,
            heartMax = max(next.heartMax, r.heartRate ?: 0),
            speedMs = speed ?: next.speedMs,
            cadence = cadence ?: next.cadence,
            powerW = r.powerW ?: next.powerW,
            heartRate = r.heartRate ?: next.heartRate,
        )
        return minutes(next, at)
    }

    /** Lets out the minutes finished by [now] as distance samples (one per minute with any). */
    fun minutes(s: FitnessSessionState, now: Long): Pair<FitnessSessionState, List<Sample>> {
        val start = s.minuteStart ?: return s.copy(minuteStart = now - now % MINUTE, minuteDistance = s.distanceM) to emptyList()
        if (now < start + MINUTE) return s to emptyList()
        val moved = s.distanceM - s.minuteDistance
        val out = if (moved >= 1) listOf(Sample(Metric.DISTANCE, start, start + MINUTE, value = (moved * 10).roundToInt() / 10.0)) else emptyList()
        return s.copy(minuteStart = now - now % MINUTE, minuteDistance = s.distanceM) to out
    }

    /** The workout, ended at [end]; null when nothing was recorded (no distance and under a minute). */
    fun workout(s: FitnessSessionState, end: Long, name: String? = null, deviceId: String? = null): Workout? {
        if (s.distanceM < 1 && end - s.since < MINUTE) return null
        return Workout(
            type = s.type,
            start = s.since,
            end = end,
            name = name,
            distanceM = s.distanceM.takeIf { it >= 1 }?.let { (it * 10).roundToInt() / 10.0 },
            activeCalories = s.kcal.takeIf { it > 0 },
            avgHeartRate = s.heartCount.takeIf { it > 0 }?.let { (s.heartSum / it * 10).roundToInt() / 10.0 },
            maxHeartRate = s.heartMax.takeIf { it > 0 }?.toDouble(),
            steps = s.steps.roundToInt().takeIf { it > 0 },
            deviceId = deviceId,
            source = "sensor",
        )
    }

    /** Average speed while moving, m/s; null before it has moved. */
    fun averageSpeed(s: FitnessSessionState): Double? = if (s.movingMs > 0) s.distanceM / (s.movingMs / 1000.0) else null

    fun averageCadence(s: FitnessSessionState): Double? = if (s.cadenceCount > 0) s.cadenceSum / s.cadenceCount else null

    fun averagePower(s: FitnessSessionState): Double? = if (s.powerCount > 0) s.powerSum / s.powerCount else null
}

/** What the card and notification say, in words. */
object FitnessText {
    fun distance(m: Double, imperial: Boolean): String =
        if (imperial) "%.2f mi".format(java.util.Locale.ROOT, m / 1609.344) else if (m < 1000) "${m.roundToInt()} m" else "%.2f km".format(java.util.Locale.ROOT, m / 1000)

    fun speed(ms: Double, imperial: Boolean): String =
        if (imperial) "%.1f mph".format(java.util.Locale.ROOT, ms * 2.236936) else "%.1f km/h".format(java.util.Locale.ROOT, ms * 3.6)

    /** A running pace: "5:32 /km" (or per mile); null when not moving. */
    fun pace(ms: Double, imperial: Boolean): String? {
        if (ms < 0.3) return null
        val seconds = ((if (imperial) 1609.344 else 1000.0) / ms).roundToInt()
        return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} /${if (imperial) "mi" else "km"}"
    }

    /** "12.4 km/h · 82 rpm · 140 W" (or a pace and steps a minute for running). */
    fun live(s: FitnessSessionState, imperial: Boolean): String {
        val running = s.type == WorkoutType.RUN || s.type == WorkoutType.WALK
        return listOfNotNull(
            s.speedMs?.let { if (running) pace(it, imperial) else speed(it, imperial) },
            s.cadence?.takeIf { it > 0 }?.let { "${it.roundToInt()} ${if (running || s.type == WorkoutType.ELLIPTICAL) "steps/min" else if (s.type == WorkoutType.ROW) "strokes/min" else "rpm"}" },
            s.powerW?.takeIf { it > 0 }?.let { "${it.roundToInt()} W" },
            s.heartRate?.let { "$it bpm" },
        ).joinToString(" · ").ifEmpty { "Waiting for the sensor…" }
    }
}
