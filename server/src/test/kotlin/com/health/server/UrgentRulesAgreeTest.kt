package com.health.server

import com.health.api.AlertLevel
import com.health.api.AlertSettings
import com.health.api.BloodPressure
import com.health.api.DeviceKind
import com.health.api.ExtraAlerts
import com.health.api.GlucoseReading
import com.health.api.Metric
import com.health.api.UrgentInput
import com.health.api.UrgentRules
import com.health.api.UrgentSample
import com.health.server.health.StoredSample
import com.health.server.insights.AlertRules
import com.health.server.insights.DeviceRef
import com.health.server.insights.ExtraRules
import com.health.server.util.Days
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/**
 * The phone's urgent rules (shared/…/UrgentRules.kt, for when the server can't be reached) and the
 * server's (AlertRules, ExtraRules) say the same: the same thresholds, and on the same readings the
 * same urgent alerts, with the same keys and times. What the server only calls "worth a doctor's
 * look" never sounds the phone's alarm.
 */
class UrgentRulesAgreeTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val now = 1_794_470_400_000L // 2026-11-12 08:00 UTC
    private val zone = Days(ZoneOffset.UTC)

    private val ring = DeviceRef("ring", "Colmi R02", DeviceKind.COLMI_RING)
    private val watch = DeviceRef("watch", "Pebble Time", DeviceKind.PEBBLE)
    private val strap = DeviceRef("strap", "Polar H10", DeviceKind.HEART_RATE_STRAP)
    private val oximeter = DeviceRef("ox", "Pulse oximeter", DeviceKind.PULSE_OXIMETER)
    private val devices = listOf(ring, watch, strap, oximeter).associateBy { it.id }
    private var nextId = 1L

    private fun s(metric: Metric, at: Long, value: Double, device: DeviceRef = ring, end: Long? = null) =
        StoredSample(nextId++, device.id, device.name, false, metric, at, end, value)

    /** A reading every minute from [fromAgo] to [toAgo] minutes ago. */
    private fun heart(device: DeviceRef, bpm: Double, fromAgo: Int = 60, toAgo: Int = 40) =
        (toAgo..fromAgo).map { s(Metric.HEART_RATE, now - it * minute, bpm, device) }

    private val all = AlertSettings(extra = ExtraAlerts(true, true, true, true, true, true, true))

    private fun serverUrgent(
        samples: List<StoredSample>,
        settings: AlertSettings = all,
        workouts: List<LongRange> = emptyList(),
        bp: List<BloodPressure> = emptyList(),
        glucose: List<GlucoseReading> = emptyList(),
    ): Set<List<Any?>> {
        val input = AlertRules.Input(now, samples, emptyList(), workouts, devices, emptyList(), false, settings, zone, bloodPressure = bp, glucose = glucose)
        return AlertRules.detect(input).filter { it.level == AlertLevel.URGENT }.map { listOf(it.kind, it.key, it.start, it.end) }.toSet()
    }

    private fun phoneUrgent(
        samples: List<StoredSample>,
        settings: AlertSettings = all,
        workouts: List<LongRange> = emptyList(),
        bp: List<BloodPressure> = emptyList(),
        glucose: List<GlucoseReading> = emptyList(),
    ): Set<List<Any?>> {
        val input = UrgentInput(
            now = now,
            samples = samples.map { UrgentSample(it.deviceId, devices[it.deviceId]?.kind == DeviceKind.HEART_RATE_STRAP, it.metric, it.start, it.end, it.value) },
            workouts = workouts, bloodPressure = bp, glucose = glucose, settings = settings,
        )
        return UrgentRules.check(input).map { listOf(it.kind, it.key, it.start, it.end) }.toSet()
    }

    private fun agree(
        samples: List<StoredSample> = emptyList(),
        settings: AlertSettings = all,
        workouts: List<LongRange> = emptyList(),
        bp: List<BloodPressure> = emptyList(),
        glucose: List<GlucoseReading> = emptyList(),
        urgent: Int,
    ) {
        val server = serverUrgent(samples, settings, workouts, bp, glucose)
        val phone = phoneUrgent(samples, settings, workouts, bp, glucose)
        assertEquals(server, phone)
        assertEquals(urgent, phone.size)
    }

    @Test
    fun `the thresholds are the server's`() {
        assertEquals(AlertRules.URGENT_HEART_RATE, UrgentRules.URGENT_HEART_RATE, 0.0)
        assertEquals(AlertRules.URGENT_LOW_HEART_RATE, UrgentRules.URGENT_LOW_HEART_RATE, 0.0)
        assertEquals(AlertRules.SUSTAIN_MS, UrgentRules.SUSTAIN_MS)
        assertEquals(AlertRules.MIN_READINGS, UrgentRules.MIN_READINGS)
        assertEquals(AlertRules.GAP_MS, UrgentRules.GAP_MS)
        assertEquals(AlertRules.ACTIVE_STEPS_PER_MIN, UrgentRules.ACTIVE_STEPS_PER_MIN, 0.0)
        assertEquals(AlertRules.RECOVERING_STEPS_PER_MIN, UrgentRules.RECOVERING_STEPS_PER_MIN, 0.0)
        assertEquals(ExtraRules.OXYGEN_LOW, UrgentRules.OXYGEN_LOW, 0.0)
        assertEquals(ExtraRules.OXYGEN_URGENT, UrgentRules.OXYGEN_URGENT, 0.0)
        assertEquals(ExtraRules.BP_CRISIS_SYSTOLIC, UrgentRules.BP_CRISIS_SYSTOLIC)
        assertEquals(ExtraRules.BP_CRISIS_DIASTOLIC, UrgentRules.BP_CRISIS_DIASTOLIC)
        assertEquals(ExtraRules.GLUCOSE_LOW, UrgentRules.GLUCOSE_LOW, 0.0)
        assertEquals(ExtraRules.GLUCOSE_SEVERE_LOW, UrgentRules.GLUCOSE_SEVERE_LOW, 0.0)
        assertEquals(AlertRules.EMERGENCY, UrgentRules.EMERGENCY)
        assertEquals(ExtraRules.THERMOMETER_FEVER_C, UrgentRules.THERMOMETER_FEVER_C, 0.0)
        assertEquals(ExtraRules.THERMOMETER_URGENT_C, UrgentRules.THERMOMETER_URGENT_C, 0.0)
        assertEquals(ExtraRules.THERMOMETER_LOW_C, UrgentRules.THERMOMETER_LOW_C, 0.0)
    }

    @Test
    fun `a racing heart at rest is urgent from a strap or two devices agreeing, and only then`() {
        agree(heart(strap, 162.0), urgent = 1)
        agree(heart(ring, 158.0) + heart(watch, 156.0), urgent = 1)
        // One ring alone: the server says a doctor's look, the phone sounds nothing.
        agree(heart(ring, 165.0), urgent = 0)
        // High, but under the urgent line.
        agree(heart(strap, 140.0), urgent = 0)
        // Too short a spell.
        agree(heart(strap, 170.0, fromAgo = 46, toAgo = 40), urgent = 0)
        // A workout, or walking about.
        agree(heart(strap, 165.0), workouts = listOf(now - 70 * minute..now - 30 * minute), urgent = 0)
        val walking = (40..70).map { s(Metric.STEPS, now - it * minute, 100.0, watch, end = now - it * minute + minute) }
        agree(heart(strap, 165.0) + walking, urgent = 0)
        // Alerts off.
        agree(heart(strap, 165.0), settings = all.copy(enabled = false), urgent = 0)
    }

    @Test
    fun `very low blood oxygen at rest is urgent at 88 percent or under`() {
        val low = listOf(91.0, 87.0, 89.0).mapIndexed { n, v -> s(Metric.SPO2, now - 2 * hour + n * 10 * minute, v, oximeter) }
        agree(low, urgent = 1)
        val notSoLow = listOf(91.0, 90.0, 89.5).mapIndexed { n, v -> s(Metric.SPO2, now - 2 * hour + n * 10 * minute, v, oximeter) }
        agree(notSoLow, urgent = 0)
        // Turned off (it starts off).
        agree(low, settings = AlertSettings(), urgent = 0)
    }

    @Test
    fun `a blood pressure of 180 over 120 or more is urgent`() {
        agree(bp = listOf(BloodPressure(now - 3 * hour, 186, 104, source = "Omron")), urgent = 1)
        agree(bp = listOf(BloodPressure(now - 3 * hour, 150, 122), BloodPressure(now - 3 * hour + 10 * minute, 182, 118)), urgent = 1)
        agree(bp = listOf(BloodPressure(now - 3 * hour, 172, 110)), urgent = 0)
        agree(bp = listOf(BloodPressure(now - 3 * hour, 186, 104)), settings = AlertSettings(), urgent = 0)
    }

    @Test
    fun `glucose under 3 point 0 mmol per litre (54 mg per dL) is urgent`() {
        agree(glucose = listOf(GlucoseReading(now - hour, 2.8)), urgent = 1)
        // A low to treat, not a severe one: the server says so; the phone sounds nothing.
        agree(glucose = listOf(GlucoseReading(now - hour, 3.5)), urgent = 0)
        assertTrue(54 / 18.016 < UrgentRules.GLUCOSE_SEVERE_LOW + 0.01)
    }

    private val thermometer = DeviceRef("t", "Thermometer", DeviceKind.THERMOMETER)
    private fun temp(hoursAgo: Double, c: Double) = s(Metric.BODY_TEMPERATURE, now - (hoursAgo * hour).toLong(), c, thermometer)

    @Test
    fun `a thermometer is urgent at 40 degrees or more, or 35 or under, as on the server`() {
        // A fever that reaches 40 °C: one alert from its first reading, as the server keys it.
        agree(listOf(temp(5.0, 38.4), temp(3.0, 40.3), temp(1.0, 39.0)), urgent = 1)
        agree(listOf(temp(1.0, 40.3)), urgent = 1)
        // A fever under 40 °C is the server's to raise, more gently.
        agree(listOf(temp(3.0, 39.2), temp(1.0, 39.6)), urgent = 0)
        // Too cold: urgent, and two readings a few hours apart are one alert.
        agree(listOf(temp(4.0, 34.6), temp(2.0, 34.9)), urgent = 1)
        agree(listOf(temp(1.0, 36.8)), urgent = 0)
        // Only with thermometer readings (or a possible fever) turned on.
        agree(listOf(temp(1.0, 40.5)), settings = all.copy(extra = ExtraAlerts()), urgent = 0)
        agree(listOf(temp(1.0, 40.5), temp(1.5, 34.0)), settings = all.copy(extra = ExtraAlerts(thermometer = true)), urgent = 2)
        val phone = UrgentRules.check(UrgentInput(now, listOf(UrgentSample("t", false, Metric.BODY_TEMPERATURE, now - hour, null, 40.3)), settings = all))
        assertTrue(phone.single().advice.contains("emergency number now"))
    }

    @Test
    fun `a very low heart rate while awake, seen by a strap or two devices, is urgent on both; one device alone or asleep isn't`() {
        agree(heart(strap, 32.0), urgent = 1)
        agree(heart(ring, 33.0) + heart(watch, 33.0), urgent = 1)
        agree(heart(ring, 32.0), urgent = 0)
        agree(heart(strap, 38.0), urgent = 0)
        val server = AlertRules.detect(
            AlertRules.Input(now, heart(strap, 32.0), emptyList(), emptyList(), devices, emptyList(), false, all, zone),
        ).single { it.kind == com.health.api.AlertKind.LOW_HEART_RATE }
        assertTrue(server.advice.contains("call your local emergency number now"))
    }
}
