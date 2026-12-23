package com.health.app.devices.fitness

import com.health.api.WorkoutType
import java.util.UUID

/*
 * Bluetooth's standard fitness sensors, read by the app itself: Cycling Speed and Cadence (CSC,
 * 0x1816), Running Speed and Cadence (RSC, 0x1814) and Fitness Machines (FTMS, 0x1826: indoor
 * bikes, treadmills, rowers and cross trainers). Pure, so it can be tested without a device:
 * each notification's bytes become a [FitnessReading].
 */

/** The kind of sensor, by the profile it offers, and the workout it usually records. */
enum class SensorKind(val label: String, val service: UUID, val workout: WorkoutType) {
    CYCLING("Bike speed and cadence sensor", FitnessProtocol.uuid16(0x1816), WorkoutType.CYCLE),
    RUNNING("Running sensor", FitnessProtocol.uuid16(0x1814), WorkoutType.RUN),
    MACHINE("Fitness machine", FitnessProtocol.uuid16(0x1826), WorkoutType.CYCLE),
    ;

    companion object {
        fun of(services: Collection<UUID>): SensorKind? = entries.firstOrNull { it.service in services }
    }
}

/**
 * One notification, decoded. Totals ([distanceM], [kcal], [elapsedS]) are the device's own running
 * counts where it gives them; [wheelRevs]/[wheelTime] and [crankRevs]/[crankTime] are a CSC
 * sensor's raw counters (worked into speed and cadence by [CscMath]).
 */
data class FitnessReading(
    val speedMs: Double? = null,
    val cadence: Double? = null,
    val distanceM: Double? = null,
    val powerW: Double? = null,
    val heartRate: Int? = null,
    val kcal: Double? = null,
    val elapsedS: Int? = null,
    val running: Boolean? = null,
    val machine: WorkoutType? = null,
    val wheelRevs: Long? = null,
    val wheelTime: Int? = null,
    val crankRevs: Int? = null,
    val crankTime: Int? = null,
)

object FitnessProtocol {
    fun uuid16(short: Int): UUID = UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", short))

    val CSC_MEASUREMENT: UUID = uuid16(0x2A5B)
    val RSC_MEASUREMENT: UUID = uuid16(0x2A53)
    val TREADMILL_DATA: UUID = uuid16(0x2ACD)
    val CROSS_TRAINER_DATA: UUID = uuid16(0x2ACE)
    val ROWER_DATA: UUID = uuid16(0x2AD1)
    val INDOOR_BIKE_DATA: UUID = uuid16(0x2AD2)
    val BATTERY_SERVICE: UUID = uuid16(0x180F)
    val BATTERY_LEVEL: UUID = uuid16(0x2A19)

    /** The characteristics to listen to for a [kind]: FTMS machines offer one of their four. */
    fun measurements(kind: SensorKind): List<UUID> = when (kind) {
        SensorKind.CYCLING -> listOf(CSC_MEASUREMENT)
        SensorKind.RUNNING -> listOf(RSC_MEASUREMENT)
        SensorKind.MACHINE -> listOf(INDOOR_BIKE_DATA, TREADMILL_DATA, ROWER_DATA, CROSS_TRAINER_DATA)
    }

    /** A notification from [characteristic], decoded; null when it isn't one of these or is too short. */
    fun decode(characteristic: UUID, bytes: ByteArray): FitnessReading? = try {
        when (characteristic) {
            CSC_MEASUREMENT -> csc(bytes)
            RSC_MEASUREMENT -> rsc(bytes)
            INDOOR_BIKE_DATA -> indoorBike(bytes)
            TREADMILL_DATA -> treadmill(bytes)
            ROWER_DATA -> rower(bytes)
            CROSS_TRAINER_DATA -> crossTrainer(bytes)
            else -> null
        }
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    /** A small reader of little-endian fields, as Bluetooth sends them. */
    private class Bytes(val b: ByteArray) {
        var i = 0
        fun u8(): Int = (b[i++].toInt() and 0xFF)
        fun u16(): Int = u8() or (u8() shl 8)
        fun s16(): Int = u16().let { if (it >= 0x8000) it - 0x10000 else it }
        fun u24(): Int = u16() or (u8() shl 16)
        fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
        fun skip(n: Int) { i += n; if (i > b.size) throw IndexOutOfBoundsException() }
    }

    private fun Int.bit(n: Int) = (this shr n) and 1 == 1

    fun csc(bytes: ByteArray): FitnessReading {
        val r = Bytes(bytes)
        val flags = r.u8()
        var reading = FitnessReading()
        if (flags.bit(0)) reading = reading.copy(wheelRevs = r.u32(), wheelTime = r.u16())
        if (flags.bit(1)) reading = reading.copy(crankRevs = r.u16(), crankTime = r.u16())
        return reading
    }

    fun rsc(bytes: ByteArray): FitnessReading {
        val r = Bytes(bytes)
        val flags = r.u8()
        val speed = r.u16() / 256.0
        val cadence = r.u8().toDouble()
        if (flags.bit(0)) r.skip(2) // stride length
        val distance = if (flags.bit(1)) r.u32() / 10.0 else null
        return FitnessReading(speedMs = speed, cadence = cadence, distanceM = distance, running = flags.bit(2))
    }

    /** km/h in hundredths to metres a second. */
    private fun kmh(v: Int) = v / 100.0 / 3.6

    fun indoorBike(bytes: ByteArray): FitnessReading {
        val r = Bytes(bytes)
        val f = r.u16()
        var out = FitnessReading(machine = WorkoutType.CYCLE)
        if (!f.bit(0)) out = out.copy(speedMs = kmh(r.u16()))
        if (f.bit(1)) r.skip(2)
        if (f.bit(2)) out = out.copy(cadence = r.u16() / 2.0)
        if (f.bit(3)) r.skip(2)
        if (f.bit(4)) out = out.copy(distanceM = r.u24().toDouble())
        if (f.bit(5)) r.skip(2)
        if (f.bit(6)) out = out.copy(powerW = r.s16().toDouble())
        if (f.bit(7)) r.skip(2)
        if (f.bit(8)) { out = out.copy(kcal = r.u16().takeIf { it != 0xFFFF }?.toDouble()); r.skip(3) }
        if (f.bit(9)) out = out.copy(heartRate = r.u8().takeIf { it > 0 })
        if (f.bit(10)) r.skip(1)
        if (f.bit(11)) out = out.copy(elapsedS = r.u16())
        return out
    }

    fun treadmill(bytes: ByteArray): FitnessReading {
        val r = Bytes(bytes)
        val f = r.u16()
        var out = FitnessReading(machine = WorkoutType.RUN)
        if (!f.bit(0)) out = out.copy(speedMs = kmh(r.u16()))
        if (f.bit(1)) r.skip(2)
        if (f.bit(2)) out = out.copy(distanceM = r.u24().toDouble())
        if (f.bit(3)) r.skip(4)
        if (f.bit(4)) r.skip(4)
        if (f.bit(5)) r.skip(1)
        if (f.bit(6)) r.skip(1)
        if (f.bit(7)) { out = out.copy(kcal = r.u16().takeIf { it != 0xFFFF }?.toDouble()); r.skip(3) }
        if (f.bit(8)) out = out.copy(heartRate = r.u8().takeIf { it > 0 })
        if (f.bit(9)) r.skip(1)
        if (f.bit(10)) out = out.copy(elapsedS = r.u16())
        // A treadmill slower than a jog is a walk.
        return out.copy(machine = if ((out.speedMs ?: 0.0) in 0.1..1.9) WorkoutType.WALK else WorkoutType.RUN)
    }

    fun rower(bytes: ByteArray): FitnessReading {
        val r = Bytes(bytes)
        val f = r.u16()
        var out = FitnessReading(machine = WorkoutType.ROW)
        if (!f.bit(0)) { out = out.copy(cadence = r.u8() / 2.0); r.skip(2) }
        if (f.bit(1)) r.skip(1)
        if (f.bit(2)) out = out.copy(distanceM = r.u24().toDouble())
        if (f.bit(3)) r.u16().takeIf { it in 1..3600 }?.let { out = out.copy(speedMs = 500.0 / it) }
        if (f.bit(4)) r.skip(2)
        if (f.bit(5)) out = out.copy(powerW = r.s16().toDouble())
        if (f.bit(6)) r.skip(2)
        if (f.bit(7)) r.skip(2)
        if (f.bit(8)) { out = out.copy(kcal = r.u16().takeIf { it != 0xFFFF }?.toDouble()); r.skip(3) }
        if (f.bit(9)) out = out.copy(heartRate = r.u8().takeIf { it > 0 })
        if (f.bit(10)) r.skip(1)
        if (f.bit(11)) out = out.copy(elapsedS = r.u16())
        return out
    }

    fun crossTrainer(bytes: ByteArray): FitnessReading {
        val r = Bytes(bytes)
        val f = r.u24()
        var out = FitnessReading(machine = WorkoutType.ELLIPTICAL)
        if (!f.bit(0)) out = out.copy(speedMs = kmh(r.u16()))
        if (f.bit(1)) r.skip(2)
        if (f.bit(2)) out = out.copy(distanceM = r.u24().toDouble())
        if (f.bit(3)) { out = out.copy(cadence = r.u16().toDouble()); r.skip(2) }
        if (f.bit(4)) r.skip(2)
        if (f.bit(5)) r.skip(4)
        if (f.bit(6)) r.skip(4)
        if (f.bit(7)) r.skip(2)
        if (f.bit(8)) out = out.copy(powerW = r.s16().toDouble())
        if (f.bit(9)) r.skip(2)
        if (f.bit(10)) { out = out.copy(kcal = r.u16().takeIf { it != 0xFFFF }?.toDouble()); r.skip(3) }
        if (f.bit(11)) out = out.copy(heartRate = r.u8().takeIf { it > 0 })
        if (f.bit(12)) r.skip(1)
        if (f.bit(13)) out = out.copy(elapsedS = r.u16())
        return out
    }

    fun battery(bytes: ByteArray?): Int? = bytes?.firstOrNull()?.toInt()?.and(0xFF)?.takeIf { it in 0..100 }
}

/**
 * A CSC sensor's counters into speed, cadence and distance: each count and event time rolls over
 * (wheel revolutions at 2³², crank revolutions and times at 2¹⁶, times in 1/1024 s).
 */
object CscMath {
    /** A road bike's 700×25c wheel; the person can set their own. */
    const val DEFAULT_WHEEL_MM = 2105

    fun wheelDelta(before: Long, after: Long): Long = (after - before).let { if (it < 0) it + (1L shl 32) else it }

    fun delta16(before: Int, after: Int): Int = (after - before).let { if (it < 0) it + 0x10000 else it }

    /** Metres a second between two wheel readings; null when no time passed (no new revolution). */
    fun speed(revs: Long, ticks: Int, wheelMm: Int): Double? = if (ticks <= 0) null else revs * wheelMm / 1000.0 / (ticks / 1024.0)

    /** Revolutions a minute between two crank readings; null when no time passed. */
    fun cadence(revs: Int, ticks: Int): Double? = if (ticks <= 0) null else revs * 60.0 / (ticks / 1024.0)
}
