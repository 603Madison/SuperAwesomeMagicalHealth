package com.health.app.devices.vitals

import com.health.api.GlucoseContext
import com.health.app.attempt
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The Bluetooth SIG's standard health profiles, as the GATT Specification Supplement lays their
 * characteristics out: Blood Pressure (Omron, A&D), Glucose (Contour, Accu-Chek, CareSens),
 * Weight Scale and Body Composition, Health Thermometer, and Pulse
 * Oximeter (PLX), with the Record Access Control Point that fetches stored records and the User
 * Data Service a shared scale asks consent through. The bytes of a reading in, readings out: pure,
 * so it's tested without a device.
 */
object VitalsProtocol {
    fun uuid16(short: Int): UUID = UUID.fromString(String.format(Locale.ROOT, "0000%04x-0000-1000-8000-00805f9b34fb", short))

    val BP_SERVICE: UUID = uuid16(0x1810)
    val BP_MEASUREMENT: UUID = uuid16(0x2A35)
    val INTERMEDIATE_CUFF: UUID = uuid16(0x2A36)
    val BP_FEATURE: UUID = uuid16(0x2A49)

    val GLUCOSE_SERVICE: UUID = uuid16(0x1808)
    val GLUCOSE_MEASUREMENT: UUID = uuid16(0x2A18)
    val GLUCOSE_CONTEXT: UUID = uuid16(0x2A34)

    val WEIGHT_SERVICE: UUID = uuid16(0x181D)
    val WEIGHT_MEASUREMENT: UUID = uuid16(0x2A9D)
    val BODY_COMPOSITION_SERVICE: UUID = uuid16(0x181B)
    val BODY_COMPOSITION_MEASUREMENT: UUID = uuid16(0x2A9C)
    val USER_DATA_SERVICE: UUID = uuid16(0x181C)
    val USER_CONTROL_POINT: UUID = uuid16(0x2A9F)

    val THERMOMETER_SERVICE: UUID = uuid16(0x1809)
    val TEMPERATURE_MEASUREMENT: UUID = uuid16(0x2A1C)
    val INTERMEDIATE_TEMPERATURE: UUID = uuid16(0x2A1E)

    val PLX_SERVICE: UUID = uuid16(0x1822)
    val PLX_SPOT_CHECK: UUID = uuid16(0x2A5E)
    val PLX_CONTINUOUS: UUID = uuid16(0x2A5F)

    /** Record Access Control Point: in the glucose, pulse oximeter and (newer) blood pressure services. */
    val RACP: UUID = uuid16(0x2A52)

    val BATTERY_SERVICE: UUID = uuid16(0x180F)
    val BATTERY_LEVEL: UUID = uuid16(0x2A19)
    val DEVICE_INFO_SERVICE: UUID = uuid16(0x180A)
    val MANUFACTURER: UUID = uuid16(0x2A29)
    val MODEL_NUMBER: UUID = uuid16(0x2A24)
    val CURRENT_TIME_SERVICE: UUID = uuid16(0x1805)
    val CURRENT_TIME: UUID = uuid16(0x2A2B)

    const val MMHG_PER_KPA = 7.50061683
    const val MG_PER_MMOL = 18.0182
    const val KG_PER_LB = 0.45359237
    const val M_PER_INCH = 0.0254

    // ---- Numbers ----

    /**
     * An IEEE 11073 16-bit float ("medfloat16", SFLOAT): a 4-bit exponent and a 12-bit mantissa,
     * both signed. Null for its special values (NaN, not at this resolution, ±infinity, reserved),
     * which are whole 16-bit values with a zero exponent.
     */
    fun sfloat(lo: Int, hi: Int): Double? {
        val raw = (lo and 0xFF) or ((hi and 0xFF) shl 8)
        if (raw in SFLOAT_SPECIAL) return null
        var mantissa = raw and 0x0FFF
        var exponent = raw shr 12
        if (mantissa >= 0x0800) mantissa -= 0x1000
        if (exponent >= 0x8) exponent -= 0x10
        return mantissa * 10.0.pow(exponent)
    }

    fun sfloat(b: ByteArray, at: Int): Double? = if (b.size < at + 2) null else sfloat(b[at].toInt(), b[at + 1].toInt())

    private val SFLOAT_SPECIAL = setOf(0x07FF, 0x0800, 0x07FE, 0x0801, 0x0802)

    /** An IEEE 11073 32-bit float ("medfloat32", FLOAT): an 8-bit exponent and a 24-bit mantissa, both signed. */
    fun float32(b: ByteArray, at: Int): Double? {
        if (b.size < at + 4) return null
        var mantissa = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16)
        val exponent = b[at + 3].toInt() // signed
        if (exponent == 0 && mantissa in FLOAT_SPECIAL) return null
        if (mantissa >= 0x800000) mantissa -= 0x1000000
        return mantissa * 10.0.pow(exponent)
    }

    private val FLOAT_SPECIAL = setOf(0x7FFFFF, 0x800000, 0x7FFFFE, 0x800001, 0x800002)

    private fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF
    private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    private fun u24(b: ByteArray, at: Int) = u16(b, at) or ((b[at + 2].toInt() and 0xFF) shl 16)
    private fun s16(b: ByteArray, at: Int) = u16(b, at).let { if (it >= 0x8000) it - 0x10000 else it }

    /** A date and time as the profiles send it (a year, month or day of 0 means the device doesn't know). */
    fun dateTime(b: ByteArray, at: Int): LocalDateTime? {
        if (b.size < at + 7) return null
        val year = u16(b, at)
        val month = u8(b, at + 2)
        val day = u8(b, at + 3)
        if (year == 0 || month == 0 || day == 0) return null
        return attempt { LocalDateTime.of(year, month, day, u8(b, at + 4), u8(b, at + 5), u8(b, at + 6)) }.getOrNull()
    }

    /** A device's local time as an instant; readings without one (or from the future) get [fallback]. */
    fun epoch(time: LocalDateTime?, zone: ZoneId, fallback: Long): Long =
        time?.atZone(zone)?.toInstant()?.toEpochMilli()?.takeIf { it <= fallback + 5 * 60_000L } ?: fallback

    /** The phone's time for a device's Current Time characteristic (0x2A2B), so its readings are dated right. */
    fun currentTime(now: LocalDateTime): ByteArray = byteArrayOf(
        (now.year and 0xFF).toByte(), (now.year shr 8).toByte(), now.monthValue.toByte(), now.dayOfMonth.toByte(),
        now.hour.toByte(), now.minute.toByte(), now.second.toByte(), now.dayOfWeek.value.toByte(),
        (now.nano / 1_000_000 * 256 / 1000).toByte(),
        // Adjust reason: a manual time update (set by the phone).
        0x01,
    )

    /** The Battery Level characteristic: a percentage. */
    fun battery(b: ByteArray?): Int? = b?.takeIf { it.isNotEmpty() }?.let { u8(it, 0) }?.takeIf { it in 0..100 }

    // ---- Blood pressure ----

    enum class PulseRange { WITHIN, ABOVE, BELOW }

    /** What the monitor noticed while measuring (the Measurement Status field). */
    data class BpStatus(
        val bodyMovement: Boolean = false,
        val cuffLoose: Boolean = false,
        val irregularPulse: Boolean = false,
        val pulseRange: PulseRange = PulseRange.WITHIN,
        val improperPosition: Boolean = false,
    ) {
        /** In plain words, for the device page: what might make this reading less reliable. */
        fun notes(): List<String> = listOfNotNull(
            "you moved".takeIf { bodyMovement },
            "the cuff was loose".takeIf { cuffLoose },
            "the cuff wasn't in the right place".takeIf { improperPosition },
            "the pulse was outside what it measures".takeIf { pulseRange != PulseRange.WITHIN },
        )
    }

    data class BpReading(
        val systolic: Int,
        val diastolic: Int,
        val meanArterial: Int?,
        val pulse: Int?,
        val time: LocalDateTime?,
        val user: Int?,
        /** Null where the monitor doesn't say. */
        val status: BpStatus?,
    )

    /** A Blood Pressure Measurement (0x2A35); null if it can't be read. */
    fun bloodPressure(b: ByteArray): BpReading? {
        if (b.size < 7) return null
        val flags = u8(b, 0)
        val kpa = flags and 0x01 != 0
        var at = 7
        fun mmhg(v: Double?) = v?.let { if (kpa) it * MMHG_PER_KPA else it }?.roundToInt()
        val systolic = mmhg(sfloat(b, 1)) ?: return null
        val diastolic = mmhg(sfloat(b, 3)) ?: return null
        val mean = mmhg(sfloat(b, 5))
        var time: LocalDateTime? = null
        if (flags and 0x02 != 0) {
            time = dateTime(b, at)
            at += 7
        }
        var pulse: Int? = null
        if (flags and 0x04 != 0) {
            pulse = sfloat(b, at)?.roundToInt()
            at += 2
        }
        var user: Int? = null
        if (flags and 0x08 != 0) {
            if (b.size > at) user = u8(b, at).takeIf { it != 0xFF }
            at += 1
        }
        var status: BpStatus? = null
        if (flags and 0x10 != 0 && b.size >= at + 2) {
            val s = u16(b, at)
            status = BpStatus(
                bodyMovement = s and 0x01 != 0,
                cuffLoose = s and 0x02 != 0,
                irregularPulse = s and 0x04 != 0,
                pulseRange = when ((s shr 3) and 0x03) {
                    1 -> PulseRange.ABOVE
                    2 -> PulseRange.BELOW
                    else -> PulseRange.WITHIN
                },
                improperPosition = s and 0x20 != 0,
            )
        }
        if (systolic !in 40..300 || diastolic !in 20..250 || diastolic >= systolic) return null
        return BpReading(systolic, diastolic, mean, pulse?.takeIf { it in 20..250 }, time, user, status)
    }

    /** An Intermediate Cuff Pressure (0x2A36): the cuff's pressure now, in mmHg, while it measures. */
    fun cuffPressure(b: ByteArray): Int? {
        if (b.size < 3) return null
        val kpa = u8(b, 0) and 0x01 != 0
        val v = sfloat(b, 1) ?: return null
        return (if (kpa) v * MMHG_PER_KPA else v).roundToInt().takeIf { it in 0..350 }
    }

    // ---- Glucose ----

    /** Where the blood came from (the Type-Sample Location field), in plain words; null where unknown. */
    fun sampleSite(location: Int?): String? = when (location) {
        1 -> "finger"
        2 -> "another site"
        3 -> "earlobe"
        else -> null
    }

    data class GlucoseRecord(
        val sequence: Int,
        val time: LocalDateTime?,
        /** Null for a record without a value. */
        val mmolL: Double?,
        /** The Type field (1 capillary whole blood … 9 interstitial fluid, 10 control solution). */
        val type: Int? = null,
        val location: Int? = null,
        /** The Sensor Status Annunciation bits, 0 where none were sent. */
        val status: Int = 0,
        val hasContext: Boolean = false,
    ) {
        /** A test with control solution checks the meter, not the person: never a reading. */
        val controlSolution: Boolean get() = type == 0x0A || location == 0x04

        /** The meter says the result can't be trusted: a fault, too little blood, the wrong strip, a strip pulled early. */
        val faulty: Boolean get() = status and FAULTS != 0

        /** Past what the meter can measure ("HI" or "LO" on its screen): the value is its limit. */
        val beyondRange: Boolean get() = status and (TOO_HIGH or TOO_LOW) != 0

        companion object {
            private const val TOO_HIGH = 0x20
            private const val TOO_LOW = 0x40
            /** Malfunction, sample too small, strip insertion, strip type, temperature too high or low, read interrupted, device fault. */
            private const val FAULTS = 0x02 or 0x04 or 0x08 or 0x10 or 0x80 or 0x100 or 0x200 or 0x400
        }
    }

    /**
     * A Glucose Measurement (0x2A18). The concentration is in kg/L (bit 2 clear) or mol/L (set), as
     * the profile has it; a meter that sends mg/dL or mmol/L as they are (some do, and the newest
     * supplement words it that way) is told apart by size: no blood glucose is a whole kg/L.
     */
    fun glucose(b: ByteArray): GlucoseRecord? {
        if (b.size < 10) return null
        val flags = u8(b, 0)
        val sequence = u16(b, 1)
        var time = dateTime(b, 3)
        var at = 10
        if (flags and 0x01 != 0) {
            if (b.size >= at + 2) time = time?.plusMinutes(s16(b, at).toLong())
            at += 2
        }
        var mmol: Double? = null
        var type: Int? = null
        var location: Int? = null
        if (flags and 0x02 != 0) {
            val value = sfloat(b, at)
            mmol = value?.let { v ->
                if (flags and 0x04 != 0) {
                    if (v < 0.2) v * 1000 else v // mol/L, or mmol/L as it is
                } else {
                    (if (v < 1.0) v * 100_000 else v) / MG_PER_MMOL // kg/L, or mg/dL as it is
                }
            }
            if (b.size > at + 2) {
                val tl = u8(b, at + 2)
                type = (tl and 0x0F).takeIf { it != 0 }
                location = (tl shr 4).takeIf { it != 0 && it != 0x0F }
            }
            at += 3
        }
        var status = 0
        if (flags and 0x08 != 0 && b.size >= at + 2) status = u16(b, at)
        return GlucoseRecord(sequence, time, mmol?.takeIf { it > 0.5 && it < 50 }, type, location, status, flags and 0x10 != 0)
    }

    /** What a Glucose Measurement Context (0x2A34) adds to its record. */
    data class GlucoseContextInfo(
        val sequence: Int,
        val meal: GlucoseContext? = null,
        val carbsGrams: Double? = null,
        val exerciseMinutes: Int? = null,
        val hba1c: Double? = null,
    ) {
        /** In plain words for the reading's note ("45 g carbs, 20 min exercise"); null with nothing to say. */
        fun note(): String? = listOfNotNull(
            carbsGrams?.let { "${it.roundToInt()} g carbs" },
            exerciseMinutes?.let { "$it min exercise" },
            hba1c?.let { String.format(Locale.ROOT, "HbA1c %.1f%%", it) },
        ).joinToString(", ").ifEmpty { null }
    }

    fun glucoseContext(b: ByteArray): GlucoseContextInfo? {
        if (b.size < 3) return null
        val flags = u8(b, 0)
        val sequence = u16(b, 1)
        var at = 3
        if (flags and 0x80 != 0) at += 1
        var carbs: Double? = null
        if (flags and 0x01 != 0) {
            carbs = sfloat(b, at + 1)?.let { it * 1000 }?.takeIf { it in 0.0..1000.0 } // kg → g
            at += 3
        }
        var meal: GlucoseContext? = null
        if (flags and 0x02 != 0) {
            meal = when (if (b.size > at) u8(b, at) else 0) {
                1 -> GlucoseContext.BEFORE_MEAL
                2 -> GlucoseContext.AFTER_MEAL
                3 -> GlucoseContext.FASTING
                5 -> GlucoseContext.BEDTIME
                4 -> GlucoseContext.OTHER
                else -> null
            }
            at += 1
        }
        if (flags and 0x04 != 0) at += 1
        var exercise: Int? = null
        if (flags and 0x08 != 0) {
            if (b.size >= at + 2) exercise = u16(b, at).takeIf { it != 0xFFFF && it > 0 }?.let { (it + 30) / 60 }
            at += 3
        }
        if (flags and 0x10 != 0) at += 3
        var hba1c: Double? = null
        if (flags and 0x40 != 0) hba1c = sfloat(b, at)?.takeIf { it in 3.0..20.0 }
        return GlucoseContextInfo(sequence, meal, carbs, exercise, hba1c)
    }

    // ---- Scales ----

    data class WeightReading(val kg: Double, val time: LocalDateTime?, val user: Int?, val bmi: Double?, val heightM: Double?)

    /** A Weight Measurement (0x2A9D): kg at 0.005, or lb at 0.01. Null for "measurement unsuccessful" (0xFFFF). */
    fun weight(b: ByteArray): WeightReading? {
        if (b.size < 3) return null
        val flags = u8(b, 0)
        val imperial = flags and 0x01 != 0
        val raw = u16(b, 1)
        if (raw == 0xFFFF) return null
        val kg = if (imperial) raw * 0.01 * KG_PER_LB else raw * 0.005
        var at = 3
        var time: LocalDateTime? = null
        if (flags and 0x02 != 0) {
            time = dateTime(b, at)
            at += 7
        }
        var user: Int? = null
        if (flags and 0x04 != 0) {
            if (b.size > at) user = u8(b, at).takeIf { it != 0xFF }
            at += 1
        }
        var bmi: Double? = null
        var height: Double? = null
        if (flags and 0x08 != 0 && b.size >= at + 4) {
            bmi = u16(b, at) * 0.1
            height = u16(b, at + 2).let { if (imperial) it * 0.1 * M_PER_INCH else it * 0.001 }
        }
        if (kg !in 2.0..400.0) return null
        return WeightReading(kg, time, user, bmi?.takeIf { it > 0 }, height?.takeIf { it > 0 })
    }

    data class BodyComposition(
        val fatPercent: Double?,
        val time: LocalDateTime?,
        val user: Int?,
        val musclePercent: Double? = null,
        val muscleKg: Double? = null,
        val fatFreeKg: Double? = null,
        val waterKg: Double? = null,
        val impedanceOhm: Double? = null,
        val weightKg: Double? = null,
        val heightM: Double? = null,
        /** The measurement continues in another packet (bit 12). */
        val continues: Boolean = false,
    ) {
        /** Water as a share of weight, where both are known. */
        fun waterPercent(weight: Double? = weightKg): Double? {
            val w = weight ?: return null
            val water = waterKg ?: return null
            return (water / w * 100).takeIf { w > 0 }
        }

        /** Two packets of one measurement as one. */
        fun merge(o: BodyComposition) = BodyComposition(
            fatPercent ?: o.fatPercent, time ?: o.time, user ?: o.user, musclePercent ?: o.musclePercent, muscleKg ?: o.muscleKg,
            fatFreeKg ?: o.fatFreeKg, waterKg ?: o.waterKg, impedanceOhm ?: o.impedanceOhm, weightKg ?: o.weightKg, heightM ?: o.heightM,
            continues = o.continues,
        )
    }

    /** A Body Composition Measurement (0x2A9C): masses in kg at 0.005 or lb at 0.01. */
    fun bodyComposition(b: ByteArray): BodyComposition? {
        if (b.size < 4) return null
        val flags = u16(b, 0)
        val imperial = flags and 0x0001 != 0
        fun mass(raw: Int) = if (raw == 0xFFFF) null else if (imperial) raw * 0.01 * KG_PER_LB else raw * 0.005
        val fatRaw = u16(b, 2)
        val fat = if (fatRaw == 0xFFFF) null else fatRaw * 0.1
        var at = 4
        var time: LocalDateTime? = null
        var user: Int? = null
        var musclePercent: Double? = null
        var muscle: Double? = null
        var fatFree: Double? = null
        var water: Double? = null
        var impedance: Double? = null
        var weight: Double? = null
        var height: Double? = null
        fun next(): Int? = if (b.size >= at + 2) u16(b, at).also { at += 2 } else null.also { at += 2 }
        if (flags and 0x0002 != 0) {
            time = dateTime(b, at)
            at += 7
        }
        if (flags and 0x0004 != 0) {
            if (b.size > at) user = u8(b, at).takeIf { it != 0xFF }
            at += 1
        }
        if (flags and 0x0008 != 0) next() // basal metabolism, kJ
        if (flags and 0x0010 != 0) musclePercent = next()?.let { it * 0.1 }
        if (flags and 0x0020 != 0) muscle = next()?.let(::mass)
        if (flags and 0x0040 != 0) fatFree = next()?.let(::mass)
        if (flags and 0x0080 != 0) next() // soft lean mass
        if (flags and 0x0100 != 0) water = next()?.let(::mass)
        if (flags and 0x0200 != 0) impedance = next()?.let { it * 0.1 }
        if (flags and 0x0400 != 0) weight = next()?.let(::mass)
        if (flags and 0x0800 != 0) height = next()?.let { if (imperial) it * 0.1 * M_PER_INCH else it * 0.001 }
        return BodyComposition(
            fat?.takeIf { it in 1.0..80.0 }, time, user, musclePercent?.takeIf { it in 1.0..100.0 }, muscle?.takeIf { it in 1.0..250.0 },
            fatFree, water?.takeIf { it in 1.0..250.0 }, impedance, weight?.takeIf { it in 2.0..400.0 }, height, continues = flags and 0x1000 != 0,
        )
    }

    // ---- The User Data Service: a scale shared by several people ----

    /** Registers a new person on the scale, with [consent] (0–9999) as their code; the scale answers with their number. */
    fun registerUser(consent: Int): ByteArray = byteArrayOf(0x01, (consent and 0xFF).toByte(), (consent shr 8).toByte())

    /** Gives consent as person [index] with their [consent] code, so the scale sends their measurements. */
    fun consent(index: Int, consent: Int): ByteArray = byteArrayOf(0x02, index.toByte(), (consent and 0xFF).toByte(), (consent shr 8).toByte())

    /** A User Control Point reply: which request, whether it worked (1 is success, 5 "not authorised"), and a new person's number. */
    data class UserReply(val request: Int, val result: Int, val index: Int?) {
        val ok: Boolean get() = result == 0x01
    }

    fun userReply(b: ByteArray): UserReply? {
        if (b.size < 3 || u8(b, 0) != 0x20) return null
        return UserReply(u8(b, 1), u8(b, 2), if (b.size > 3) u8(b, 3) else null)
    }

    // ---- Thermometers ----

    /** Where a temperature was taken (the Temperature Type field). */
    enum class Site(val label: String) {
        ARMPIT("under the arm"), BODY("body"), EAR("ear"), FINGER("finger"), GUT("gut"), MOUTH("mouth"),
        RECTUM("rectum"), TOE("toe"), EAR_DRUM("ear"),
    }

    data class TemperatureReading(val celsius: Double, val time: LocalDateTime?, val site: Site?)

    /** A Temperature Measurement (0x2A1C, or 0x2A1E while it measures): °C or °F, as a 32-bit float. */
    fun temperature(b: ByteArray): TemperatureReading? {
        if (b.size < 5) return null
        val flags = u8(b, 0)
        val value = float32(b, 1) ?: return null
        val celsius = if (flags and 0x01 != 0) (value - 32) / 1.8 else value
        var at = 5
        var time: LocalDateTime? = null
        if (flags and 0x02 != 0) {
            time = dateTime(b, at)
            at += 7
        }
        val site = if (flags and 0x04 != 0 && b.size > at) Site.entries.getOrNull(u8(b, at) - 1) else null
        if (celsius !in 10.0..50.0) return null
        return TemperatureReading(celsius, time, site)
    }

    // ---- Pulse oximeters ----

    data class PlxReading(
        val spo2: Double,
        val pulse: Double?,
        val time: LocalDateTime?,
        /** Sent from the oximeter's memory (a stored spot-check). */
        val stored: Boolean = false,
    )

    /** Measurement Status bits that make a reading one not to keep: unavailable, questionable, invalid, for demonstration or testing, still settling. */
    private const val PLX_BAD_MEASUREMENT = (1 shl 5) or (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13) or (1 shl 14) or (1 shl 15)
    /** Device and Sensor Status bits that do the same: a malfunction, poor or erratic signal, a sensor off the finger or displaced. */
    private const val PLX_BAD_SENSOR = (1 shl 1) or (1 shl 2) or (1 shl 3) or (1 shl 6) or (1 shl 7) or (1 shl 8) or (1 shl 10) or
        (1 shl 11) or (1 shl 12) or (1 shl 13) or (1 shl 14) or (1 shl 15)

    private fun plx(spo2: Double?, pulse: Double?, time: LocalDateTime?, measurement: Int, sensor: Int): PlxReading? {
        if (measurement and PLX_BAD_MEASUREMENT != 0 || sensor and PLX_BAD_SENSOR != 0) return null
        val s = spo2?.takeIf { it in 50.0..100.0 } ?: return null
        return PlxReading(s, pulse?.takeIf { it in 20.0..250.0 }, time, stored = measurement and (1 shl 9) != 0)
    }

    /** A PLX Spot-check Measurement (0x2A5E): blood oxygen and pulse, perhaps a time, and how good the reading was. */
    fun plxSpotCheck(b: ByteArray): PlxReading? {
        if (b.size < 5) return null
        val flags = u8(b, 0)
        var at = 5
        var time: LocalDateTime? = null
        if (flags and 0x01 != 0) {
            // With bit 4, the oximeter's clock isn't set: its time stamp means nothing.
            time = dateTime(b, at).takeIf { flags and 0x10 == 0 }
            at += 7
        }
        var measurement = 0
        if (flags and 0x02 != 0) {
            if (b.size >= at + 2) measurement = u16(b, at)
            at += 2
        }
        var sensor = 0
        if (flags and 0x04 != 0 && b.size >= at + 3) sensor = u24(b, at)
        return plx(sfloat(b, 1), sfloat(b, 3), time, measurement, sensor)
    }

    /** A PLX Continuous Measurement (0x2A5F): the normal blood oxygen and pulse, about once a second, with how good each was. */
    fun plxContinuous(b: ByteArray): PlxReading? {
        if (b.size < 5) return null
        val flags = u8(b, 0)
        var at = 5
        if (flags and 0x01 != 0) at += 4 // fast
        if (flags and 0x02 != 0) at += 4 // slow
        var measurement = 0
        if (flags and 0x04 != 0) {
            if (b.size >= at + 2) measurement = u16(b, at)
            at += 2
        }
        var sensor = 0
        if (flags and 0x08 != 0 && b.size >= at + 3) sensor = u24(b, at)
        return plx(sfloat(b, 1), sfloat(b, 3), null, measurement, sensor)
    }

    // ---- The Record Access Control Point ----

    /** Asks for every stored record ([after] null), or (with sequence numbers, as a glucose meter has) the ones after [after]: "greater than or equal to" the next. */
    fun reportRecords(after: Int?): ByteArray =
        if (after == null) {
            byteArrayOf(0x01, 0x01)
        } else {
            val from = (after + 1).coerceAtMost(0xFFFF)
            byteArrayOf(0x01, 0x03, 0x01, (from and 0xFF).toByte(), (from shr 8).toByte())
        }

    /** Asks for the newest record only: to find out whether a meter's numbering started again. */
    val REPORT_LAST: ByteArray = byteArrayOf(0x01, 0x06)

    /** A Record Access Control Point reply to [request] (an op code): [code] 1 is success, 6 "no records found". */
    data class RacpReply(val request: Int, val code: Int) {
        val ok: Boolean get() = code == SUCCESS || code == NO_RECORDS
        val none: Boolean get() = code == NO_RECORDS

        companion object {
            const val SUCCESS = 0x01
            const val NO_RECORDS = 0x06
        }
    }

    fun racp(b: ByteArray): RacpReply? {
        if (b.size < 4 || u8(b, 0) != 0x06) return null
        return RacpReply(u8(b, 2), u8(b, 3))
    }

    /** A reply's verdict: null if it isn't one, else whether it went well ("no records" counts). */
    fun racpDone(b: ByteArray): Boolean? = racp(b)?.ok
}
