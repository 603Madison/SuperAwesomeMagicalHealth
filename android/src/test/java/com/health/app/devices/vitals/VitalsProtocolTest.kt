package com.health.app.devices.vitals

import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import com.health.api.GlucoseContext
import com.health.app.devices.healthconnect.HealthConnectMapping
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Readings as devices send them, laid out as the Bluetooth SIG's GATT Specification Supplement
 * describes each characteristic: flags first (little-endian), then the fields they say are there.
 */
class VitalsProtocolTest {
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** 2026-11-12 08:30:15, as a Date Time field. */
    private val time = intArrayOf(0xEA, 0x07, 0x0B, 0x0C, 0x08, 0x1E, 0x0F)
    private val at = LocalDateTime.of(2026, 11, 12, 8, 30, 15)

    // ---- Numbers ----

    @Test
    fun `SFLOATs read with their exponent and sign, and only the special values read as nothing`() {
        assertEquals(120.0, VitalsProtocol.sfloat(0x78, 0x00)!!, 1e-9)
        assertEquals(5.43, VitalsProtocol.sfloat(0x1F, 0xE2)!!, 1e-9) // 543 × 10^-2
        assertEquals(-5.0, VitalsProtocol.sfloat(0xFB, 0x0F)!!, 1e-9)
        assertEquals(16.0, VitalsProtocol.sfloat(0xA0, 0xF0)!!, 1e-9) // 160 × 10^-1
        assertEquals(-0.5, VitalsProtocol.sfloat(0xFB, 0xFF)!!, 1e-9) // -5 × 10^-1
        assertNull(VitalsProtocol.sfloat(0xFF, 0x07)) // NaN
        assertNull(VitalsProtocol.sfloat(0x00, 0x08)) // not at this resolution
        assertNull(VitalsProtocol.sfloat(0xFE, 0x07)) // +infinity
        assertNull(VitalsProtocol.sfloat(0x02, 0x08)) // -infinity
        assertNull(VitalsProtocol.sfloat(0x01, 0x08)) // reserved
        // The special values have a zero exponent: with another, the same mantissa is a number.
        assertEquals(204.7, VitalsProtocol.sfloat(0xFF, 0xF7)!!, 1e-9)
        assertEquals(-204.8, VitalsProtocol.sfloat(0x00, 0xF8)!!, 1e-9)
    }

    @Test
    fun `32-bit FLOATs, for temperatures`() {
        assertEquals(36.6, VitalsProtocol.float32(bytes(0x6E, 0x01, 0x00, 0xFF), 0)!!, 1e-9)
        assertEquals(-5.0, VitalsProtocol.float32(bytes(0xFB, 0xFF, 0xFF, 0x00), 0)!!, 1e-9)
        assertEquals(37.25, VitalsProtocol.float32(bytes(0x8D, 0x0E, 0x00, 0xFE), 0)!!, 1e-9)
        assertNull(VitalsProtocol.float32(bytes(0xFF, 0xFF, 0x7F, 0x00), 0)) // NaN
        assertNull(VitalsProtocol.float32(bytes(0x00, 0x00, 0x80, 0x00), 0)) // not at this resolution
        assertNull(VitalsProtocol.float32(bytes(0xFE, 0xFF, 0x7F, 0x00), 0)) // +infinity
        assertNull(VitalsProtocol.float32(bytes(0x6E, 0x01, 0x00), 0)) // too short
    }

    @Test
    fun `the phone's time, for a device's clock`() {
        val bytes = VitalsProtocol.currentTime(at)
        assertArrayEquals(bytes(*time), bytes.copyOfRange(0, 7))
        assertEquals(at.dayOfWeek.value, bytes[7].toInt())
        assertEquals(10, bytes.size)
    }

    // ---- Blood pressure ----

    @Test
    fun `a blood pressure reading with every optional field`() {
        // mmHg; time stamp, pulse, user and status present.
        val reading = VitalsProtocol.bloodPressure(bytes(0x1E, 0x78, 0x00, 0x50, 0x00, 0x5D, 0x00, *time, 0x40, 0x00, 0x01, 0x00, 0x00))!!
        assertEquals(120, reading.systolic)
        assertEquals(80, reading.diastolic)
        assertEquals(93, reading.meanArterial)
        assertEquals(64, reading.pulse)
        assertEquals(at, reading.time)
        assertEquals(1, reading.user)
        assertEquals(VitalsProtocol.BpStatus(), reading.status)
    }

    @Test
    fun `the measurement status says movement, a loose cuff, an irregular pulse, the pulse range and the position`() {
        fun status(lo: Int) = VitalsProtocol.bloodPressure(bytes(0x10, 0x82, 0x00, 0x55, 0x00, 0x60, 0x00, lo, 0x00))!!.status!!
        val a = status(0x0D) // movement, irregular, pulse above the range
        assertTrue(a.bodyMovement)
        assertFalse(a.cuffLoose)
        assertTrue(a.irregularPulse)
        assertEquals(VitalsProtocol.PulseRange.ABOVE, a.pulseRange)
        assertFalse(a.improperPosition)
        val b = status(0x32) // loose cuff, pulse below the range, improper position
        assertTrue(b.cuffLoose)
        assertEquals(VitalsProtocol.PulseRange.BELOW, b.pulseRange)
        assertTrue(b.improperPosition)
        assertEquals(listOf("the cuff was loose", "the cuff wasn't in the right place", "the pulse was outside what it measures"), b.notes())
        // Without the status flag, the monitor doesn't say.
        assertNull(VitalsProtocol.bloodPressure(bytes(0x00, 0x82, 0x00, 0x55, 0x00, 0x60, 0x00))!!.status)
    }

    @Test
    fun `kilopascals are turned into mmHg, and missing fields are left out`() {
        val reading = VitalsProtocol.bloodPressure(bytes(0x01, 0xA0, 0xF0, 0x6B, 0xF0, 0x7C, 0xF0))!!
        assertEquals(120, reading.systolic) // 16.0 kPa
        assertEquals(80, reading.diastolic) // 10.7 kPa
        assertEquals(93, reading.meanArterial) // 12.4 kPa
        assertNull(reading.pulse)
        assertNull(reading.time)
        assertNull(reading.user)
    }

    @Test
    fun `nonsense and unknown values aren't readings`() {
        assertNull(VitalsProtocol.bloodPressure(bytes(0x00, 0x78, 0x00)))
        assertNull(VitalsProtocol.bloodPressure(bytes(0x00, 0xFF, 0x07, 0x50, 0x00, 0x5D, 0x00)))
        assertNull(VitalsProtocol.bloodPressure(bytes(0x00, 0x05, 0x00, 0x03, 0x00, 0x04, 0x00)))
        // The bottom number above the top one.
        assertNull(VitalsProtocol.bloodPressure(bytes(0x00, 0x50, 0x00, 0x78, 0x00, 0x5D, 0x00)))
        // A time stamp of year 0 means the monitor doesn't know; user 0xFF is "unknown".
        val unknown = VitalsProtocol.bloodPressure(bytes(0x0A, 0x78, 0x00, 0x50, 0x00, 0x5D, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF))!!
        assertNull(unknown.time)
        assertNull(unknown.user)
    }

    @Test
    fun `the cuff's pressure while it measures`() {
        assertEquals(140, VitalsProtocol.cuffPressure(bytes(0x00, 0x8C, 0x00, 0xFF, 0x07, 0xFF, 0x07)))
        assertEquals(150, VitalsProtocol.cuffPressure(bytes(0x01, 0xC8, 0xF0, 0xFF, 0x07, 0xFF, 0x07))) // 20.0 kPa
        assertNull(VitalsProtocol.cuffPressure(bytes(0x00, 0xFF, 0x07)))
    }

    // ---- Glucose ----

    @Test
    fun `a glucose record in kg per litre, with a time offset and context to follow`() {
        val record = VitalsProtocol.glucose(bytes(0x13, 0x07, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x0A, 0x00, 0x62, 0xB0, 0x11))!!
        assertEquals(7, record.sequence)
        assertEquals(LocalDateTime.of(2026, 11, 12, 7, 15, 0), record.time)
        assertEquals(98 / 18.0182, record.mmolL!!, 0.001) // 98 mg/dL
        assertEquals(1, record.type) // capillary whole blood
        assertEquals(1, record.location) // finger
        assertTrue(record.hasContext)
        assertFalse(record.controlSolution)
    }

    @Test
    fun `a negative time offset goes back`() {
        val record = VitalsProtocol.glucose(bytes(0x03, 0x01, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0xF6, 0xFF, 0x62, 0xB0, 0x11))!!
        assertEquals(LocalDateTime.of(2026, 11, 12, 6, 55, 0), record.time)
    }

    @Test
    fun `a glucose record in mol per litre, one without a value, and meters that send mg per dL or mmol per L as they are`() {
        assertEquals(5.6, VitalsProtocol.glucose(bytes(0x06, 0x01, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x38, 0xC0, 0x11))!!.mmolL!!, 1e-9)
        assertFalse(VitalsProtocol.glucose(bytes(0x06, 0x01, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x38, 0xC0, 0x11))!!.hasContext)
        assertNull(VitalsProtocol.glucose(bytes(0x00, 0x02, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00))!!.mmolL)
        // 98 (mg/dL) with no exponent, and 5.6 (mmol/L) as 56 × 10^-1.
        assertEquals(98 / 18.0182, VitalsProtocol.glucose(bytes(0x02, 0x03, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x62, 0x00, 0x11))!!.mmolL!!, 0.001)
        assertEquals(5.6, VitalsProtocol.glucose(bytes(0x06, 0x04, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x38, 0xF0, 0x11))!!.mmolL!!, 1e-9)
    }

    @Test
    fun `control solution, faults and readings past the meter's range are told apart`() {
        // Type 0xA (control solution), location finger.
        assertTrue(VitalsProtocol.glucose(bytes(0x02, 0x05, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x62, 0xB0, 0x1A))!!.controlSolution)
        // Sensor status: not enough blood.
        val small = VitalsProtocol.glucose(bytes(0x0A, 0x06, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x62, 0xB0, 0x11, 0x04, 0x00))!!
        assertTrue(small.faulty)
        // Sensor status: higher than it can read (its limit, 600 mg/dL, is sent).
        val high = VitalsProtocol.glucose(bytes(0x0A, 0x07, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x05, 0x00, 0x06, 0xD0, 0x11, 0x20, 0x00))!!
        assertTrue(high.beyondRange)
        assertFalse(high.faulty)
        assertEquals(600 / 18.0182, high.mmolL!!, 0.01)
    }

    @Test
    fun `a glucose context gives the meal, carbs, exercise and HbA1c, past the fields before them`() {
        assertEquals(GlucoseContext.FASTING, VitalsProtocol.glucoseContext(bytes(0x02, 0x07, 0x00, 0x03))!!.meal)
        // A carbohydrate (its id and an SFLOAT in kg) before the meal.
        val carbs = VitalsProtocol.glucoseContext(bytes(0x03, 0x07, 0x00, 0x01, 0x32, 0xD0, 0x01))!!
        assertEquals(7, carbs.sequence)
        assertEquals(GlucoseContext.BEFORE_MEAL, carbs.meal)
        assertEquals(50.0, carbs.carbsGrams!!, 1e-9)
        assertEquals("50 g carbs", carbs.note())
        // Exercise (1,200 s at 50%) and HbA1c (5.8%), after an extended flags byte.
        val more = VitalsProtocol.glucoseContext(bytes(0xC8, 0x09, 0x00, 0x00, 0xB0, 0x04, 0x32, 0x3A, 0xF0))!!
        assertEquals(20, more.exerciseMinutes)
        assertEquals(5.8, more.hba1c!!, 1e-9)
        assertEquals("20 min exercise, HbA1c 5.8%", more.note())
        assertNull(VitalsProtocol.glucoseContext(bytes(0x00, 0x09, 0x00))!!.meal)
        assertNull(VitalsProtocol.glucoseContext(bytes(0x00, 0x09)))
    }

    // ---- Scales ----

    @Test
    fun `a weight in kg, and one in lb with a time, a user, BMI and height`() {
        val kg = VitalsProtocol.weight(bytes(0x00, 0xD8, 0x36))!!
        assertEquals(70.2, kg.kg, 1e-9)
        assertNull(kg.time)
        val lb = VitalsProtocol.weight(bytes(0x0F, 0x78, 0x3C, *time, 0x02, 0xE5, 0x00, 0xAD, 0x02))!!
        assertEquals(154.8 * 0.45359237, lb.kg, 1e-9)
        assertEquals(at, lb.time)
        assertEquals(2, lb.user)
        assertEquals(22.9, lb.bmi!!, 1e-9)
        assertEquals(68.5 * 0.0254, lb.heightM!!, 1e-9)
        // Flags without units say kg: BMI with height in metres.
        assertEquals(1.745, VitalsProtocol.weight(bytes(0x08, 0xD8, 0x36, 0xE5, 0x00, 0xD1, 0x06))!!.heightM!!, 1e-9)
        // "Measurement unsuccessful".
        assertNull(VitalsProtocol.weight(bytes(0x00, 0xFF, 0xFF)))
    }

    @Test
    fun `a body composition with fat, muscle, water and weight, and the water as a share of the weight`() {
        val c = VitalsProtocol.bodyComposition(bytes(0x30, 0x05, 0xF5, 0x00, 0x9A, 0x01, 0x24, 0x27, 0x28, 0x1E, 0xD8, 0x36))!!
        assertEquals(24.5, c.fatPercent!!, 1e-9)
        assertEquals(41.0, c.musclePercent!!, 1e-9)
        assertEquals(50.1, c.muscleKg!!, 1e-9)
        assertEquals(38.6, c.waterKg!!, 1e-9)
        assertEquals(70.2, c.weightKg!!, 1e-9)
        assertEquals(38.6 / 70.2 * 100, c.waterPercent()!!, 1e-9)
        assertFalse(c.continues)
    }

    @Test
    fun `a body composition in lb, with a time, a user and basal metabolism skipped, in two packets`() {
        // Imperial, time, user, basal metabolism, muscle mass; more to follow.
        val first = VitalsProtocol.bodyComposition(bytes(0x2F, 0x10, 0xF5, 0x00, *time, 0x01, 0x10, 0x1A, 0x24, 0x27))!!
        assertTrue(first.continues)
        assertEquals(at, first.time)
        assertEquals(1, first.user)
        assertEquals(100.2 * 0.45359237, first.muscleKg!!, 1e-9)
        // Weight, with the fat (sent again) unknown.
        val second = VitalsProtocol.bodyComposition(bytes(0x01, 0x04, 0xFF, 0xFF, 0x78, 0x3C))!!
        val whole = first.merge(second)
        assertEquals(24.5, whole.fatPercent!!, 1e-9)
        assertEquals(154.8 * 0.45359237, whole.weightKg!!, 1e-9)
        assertFalse(whole.continues)
    }

    @Test
    fun `a shared scale's control point for registering and consent, and its answers`() {
        assertArrayEquals(bytes(0x01, 0xD2, 0x04), VitalsProtocol.registerUser(1234))
        assertArrayEquals(bytes(0x02, 0x02, 0xD2, 0x04), VitalsProtocol.consent(2, 1234))
        assertEquals(VitalsProtocol.UserReply(1, 1, 3), VitalsProtocol.userReply(bytes(0x20, 0x01, 0x01, 0x03)))
        assertFalse(VitalsProtocol.userReply(bytes(0x20, 0x02, 0x05))!!.ok) // not authorised
        assertNull(VitalsProtocol.userReply(bytes(0x02, 0x02, 0x01)))
    }

    // ---- Thermometers ----

    @Test
    fun `a temperature in Celsius with a time and where it was taken, and one in Fahrenheit`() {
        val c = VitalsProtocol.temperature(bytes(0x06, 0x6E, 0x01, 0x00, 0xFF, *time, 0x06))!!
        assertEquals(36.6, c.celsius, 1e-9)
        assertEquals(at, c.time)
        assertEquals(VitalsProtocol.Site.MOUTH, c.site)
        val f = VitalsProtocol.temperature(bytes(0x01, 0xDA, 0x03, 0x00, 0xFF))!!
        assertEquals(37.0, f.celsius, 1e-9) // 98.6 °F
        assertNull(f.time)
        assertNull(f.site)
        assertEquals(VitalsProtocol.Site.EAR_DRUM, VitalsProtocol.temperature(bytes(0x04, 0x6E, 0x01, 0x00, 0xFF, 0x09))!!.site)
        assertNull(VitalsProtocol.temperature(bytes(0x00, 0xFF, 0xFF, 0x7F, 0x00))) // NaN
        assertNull(VitalsProtocol.temperature(bytes(0x00, 0xEE, 0x02, 0x00, 0x00))) // 750 °C
    }

    // ---- Pulse oximeters ----

    @Test
    fun `a spot check gives blood oxygen and pulse, with its time and whether it came from memory`() {
        val plain = VitalsProtocol.plxSpotCheck(bytes(0x00, 0x61, 0x00, 0x40, 0x00))!!
        assertEquals(97.0, plain.spo2, 1e-9)
        assertEquals(64.0, plain.pulse!!, 1e-9)
        assertFalse(plain.stored)
        val stored = VitalsProtocol.plxSpotCheck(bytes(0x03, 0x61, 0x00, 0x40, 0x00, *time, 0x00, 0x02))!!
        assertEquals(at, stored.time)
        assertTrue(stored.stored)
        // The oximeter's clock isn't set: its time stamp means nothing.
        assertNull(VitalsProtocol.plxSpotCheck(bytes(0x11, 0x61, 0x00, 0x40, 0x00, *time))!!.time)
    }

    @Test
    fun `questionable, invalid and badly placed readings aren't kept`() {
        assertNull(VitalsProtocol.plxSpotCheck(bytes(0x02, 0x58, 0x00, 0x40, 0x00, 0x00, 0x40))) // questionable
        assertNull(VitalsProtocol.plxSpotCheck(bytes(0x02, 0x58, 0x00, 0x40, 0x00, 0x00, 0x80))) // invalid
        assertNull(VitalsProtocol.plxSpotCheck(bytes(0x04, 0x58, 0x00, 0x40, 0x00, 0x00, 0x20, 0x00))) // sensor displaced
        assertNull(VitalsProtocol.plxSpotCheck(bytes(0x00, 0xFF, 0x07, 0x40, 0x00))) // no value
        // Low perfusion alone is still a reading.
        assertEquals(88.0, VitalsProtocol.plxSpotCheck(bytes(0x04, 0x58, 0x00, 0x40, 0x00, 0x20, 0x00, 0x00))!!.spo2, 1e-9)
    }

    @Test
    fun `a continuous reading, past the fast and slow ones`() {
        val r = VitalsProtocol.plxContinuous(bytes(0x03, 0x62, 0x00, 0x46, 0x00, 0x63, 0x00, 0x47, 0x00, 0x61, 0x00, 0x45, 0x00))!!
        assertEquals(98.0, r.spo2, 1e-9)
        assertEquals(70.0, r.pulse!!, 1e-9)
        assertNull(VitalsProtocol.plxContinuous(bytes(0x04, 0x62, 0x00, 0x46, 0x00, 0x00, 0x20))) // measurement unavailable
    }

    // ---- Records, battery, time ----

    @Test
    fun `the record access control point asks for everything once, then only what's new`() {
        assertArrayEquals(bytes(0x01, 0x01), VitalsProtocol.reportRecords(null))
        assertArrayEquals(bytes(0x01, 0x03, 0x01, 0x2A, 0x00), VitalsProtocol.reportRecords(41))
        assertArrayEquals(bytes(0x01, 0x06), VitalsProtocol.REPORT_LAST)
        assertEquals(true, VitalsProtocol.racpDone(bytes(0x06, 0x00, 0x01, 0x01)))
        assertEquals(true, VitalsProtocol.racpDone(bytes(0x06, 0x00, 0x01, 0x06))) // no records
        assertTrue(VitalsProtocol.racp(bytes(0x06, 0x00, 0x01, 0x06))!!.none)
        assertEquals(false, VitalsProtocol.racpDone(bytes(0x06, 0x00, 0x01, 0x04))) // operator not supported
        assertNull(VitalsProtocol.racpDone(bytes(0x05, 0x00, 0x03, 0x00)))
    }

    @Test
    fun `battery levels`() {
        assertEquals(87, VitalsProtocol.battery(bytes(0x57)))
        assertNull(VitalsProtocol.battery(bytes(0xC8)))
        assertNull(VitalsProtocol.battery(null))
    }

    @Test
    fun `a device's clock in the future doesn't put a reading there`() {
        val zone = ZoneId.of("Europe/London")
        val now = LocalDateTime.of(2026, 11, 12, 9, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(now - 3_600_000, VitalsProtocol.epoch(LocalDateTime.of(2026, 11, 12, 8, 0), zone, now))
        assertEquals(now, VitalsProtocol.epoch(LocalDateTime.of(2027, 1, 1, 8, 0), zone, now))
        assertEquals(now, VitalsProtocol.epoch(null, zone, now))
    }

    @Test
    fun `kinds are found by the services they advertise`() {
        assertEquals(MonitorKind.BLOOD_PRESSURE, MonitorKind.of(listOf(VitalsProtocol.BP_SERVICE, VitalsProtocol.BATTERY_SERVICE)))
        assertEquals(MonitorKind.SCALE, MonitorKind.of(listOf(VitalsProtocol.BODY_COMPOSITION_SERVICE)))
        assertEquals(MonitorKind.SCALE, MonitorKind.of(listOf(VitalsProtocol.WEIGHT_SERVICE)))
        assertEquals(MonitorKind.THERMOMETER, MonitorKind.of(listOf(VitalsProtocol.THERMOMETER_SERVICE)))
        assertEquals(MonitorKind.PULSE_OXIMETER, MonitorKind.of(listOf(VitalsProtocol.PLX_SERVICE)))
        assertEquals(MonitorKind.GLUCOSE, MonitorKind.of(listOf(VitalsProtocol.GLUCOSE_SERVICE)))
        assertNull(MonitorKind.of(listOf(VitalsProtocol.BATTERY_SERVICE)))
    }

    @Test
    fun `Health Connect's arms and meal times read as ours`() {
        assertEquals("left", HealthConnectMapping.arm(BloodPressureRecord.MEASUREMENT_LOCATION_LEFT_UPPER_ARM))
        assertEquals("right", HealthConnectMapping.arm(BloodPressureRecord.MEASUREMENT_LOCATION_RIGHT_WRIST))
        assertNull(HealthConnectMapping.arm(BloodPressureRecord.MEASUREMENT_LOCATION_UNKNOWN))
        assertEquals(GlucoseContext.FASTING, HealthConnectMapping.glucoseContext(BloodGlucoseRecord.RELATION_TO_MEAL_FASTING))
        assertEquals(GlucoseContext.AFTER_MEAL, HealthConnectMapping.glucoseContext(BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL))
        assertEquals(GlucoseContext.OTHER, HealthConnectMapping.glucoseContext(BloodGlucoseRecord.RELATION_TO_MEAL_UNKNOWN))
    }
}
