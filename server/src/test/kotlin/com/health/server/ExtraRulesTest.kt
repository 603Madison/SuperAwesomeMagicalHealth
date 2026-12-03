package com.health.server

import com.health.api.AlertKind
import com.health.api.AlertLevel
import com.health.api.AlertSettings
import com.health.api.BloodPressure
import com.health.api.DeviceKind
import com.health.api.ExtraAlert
import com.health.api.ExtraAlerts
import com.health.api.GlucoseReading
import com.health.api.GlucoseUnit
import com.health.api.Metric
import com.health.api.SleepSession
import com.health.api.SleepSummary
import com.health.api.Units
import com.health.server.health.StoredSample
import com.health.server.insights.AlertRules
import com.health.server.insights.DayStats
import com.health.server.insights.DeviceRef
import com.health.server.insights.ExtraRules
import com.health.server.util.Days
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The alerts that start off (ExtraAlert): each one's thresholds, key and level, that it needs
 * turning on, and that it says to check with a thermometer or re-check where that's the next step.
 */
class ExtraRulesTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private val now = 1_794_470_400_000L // 2026-11-12 08:00 UTC
    private val zone = Days(ZoneOffset.UTC)
    private val today = zone.today(now)

    private val ring = DeviceRef("ring", "Colmi R02", DeviceKind.COLMI_RING)
    private val scale = DeviceRef("scale", "Withings Body+", DeviceKind.COLMI_RING)
    private val devices = listOf(ring, scale).associateBy { it.id }
    private var nextId = 1L
    private fun s(metric: Metric, at: Long, value: Double, end: Long? = null, device: DeviceRef = ring, manual: Boolean = false) =
        StoredSample(nextId++, device.id, device.name, manual, metric, at, end, value)

    private val all = ExtraAlerts(true, true, true, true, true, true, true)

    private fun input(
        samples: List<StoredSample> = emptyList(),
        extra: ExtraAlerts = all,
        days: List<DayStats> = emptyList(),
        sleep: List<SleepSession> = emptyList(),
        workouts: List<LongRange> = emptyList(),
        luteal: Boolean = false,
        bp: List<BloodPressure> = emptyList(),
        glucose: List<GlucoseReading> = emptyList(),
        dizzy: List<Long> = emptyList(),
        units: Units = Units.METRIC,
        glucoseUnit: GlucoseUnit = GlucoseUnit.MMOL_L,
    ) = AlertRules.Input(
        now, samples, sleep, workouts, devices, days, luteal, AlertSettings(extra = extra), zone,
        bloodPressure = bp, glucose = glucose, dizzy = dizzy, units = units, glucoseUnit = glucoseUnit,
    )

    private fun detect(i: AlertRules.Input, kind: AlertKind) = AlertRules.detect(i).filter { it.kind == kind }

    @Test
    fun `none of them is on to start, and each one says what it watches for`() {
        assertEquals(ExtraAlerts(), AlertSettings().extras)
        assertTrue(ExtraAlert.entries.none { AlertSettings().extras.on(it) })
        ExtraAlert.entries.forEach { a ->
            assertTrue(ExtraAlerts().with(a, true).on(a))
            assertTrue(a.help.isNotBlank())
        }
        val fever = input(skinHistory() + skinRecent(1.2), extra = ExtraAlerts())
        assertTrue(AlertRules.detect(fever).isEmpty())
    }

    // ---- Possible fever ----

    /** Four weeks of skin temperature at 33 °C every half hour, before the lookback. */
    private fun skinHistory(): List<StoredSample> {
        val from = now - 36 * hour
        return (1..28 * 48).map { k -> s(Metric.SKIN_TEMPERATURE, from - k * 30 * minute, 33.0) }
    }

    /** Skin temperature [rise] above that, every half hour from 5 to 2 hours ago (3 hours). */
    private fun skinRecent(rise: Double, fromAgo: Int = 5, toAgo: Int = 2) =
        (0..(fromAgo - toAgo) * 2).map { k -> s(Metric.SKIN_TEMPERATURE, now - fromAgo * hour + k * 30 * minute, 33.0 + rise) }

    private fun night(date: LocalDate, rhr: Double, hrv: Double, breathing: Double, temp: Double? = null): DayStats {
        val end = zone.start(date) + 7 * hour
        return DayStats(
            date = date.toString(), restingHr = rhr, hrv = hrv, respiratoryRate = breathing, tempDeviation = temp,
            sleep = SleepSummary(end - 8 * hour, end, 450, 480, 94, 80, 90, 280, 30, true),
        )
    }

    private val usual = (28 downTo 1).map { k -> night(today.minusDays(k.toLong()), 55.0 + k % 3, 50.0 + k % 4, 14.0 + (k % 2) * 0.2) }

    @Test
    fun `possible fever, 1 °C over the usual for that time of day for 2 hours, and it asks for a thermometer`() {
        val alert = detect(input(skinHistory() + skinRecent(1.2)), AlertKind.POSSIBLE_FEVER).single()
        assertEquals(AlertLevel.WATCH, alert.level)
        assertEquals("fever:${(now - 5 * hour) / (30 * minute)}", alert.key)
        assertTrue(alert.body, alert.body.startsWith("Your skin temperature has been well above your usual for 3 hours. Check with a thermometer."))
        assertTrue(alert.body.contains("+1.2 °C"))
        assertTrue(alert.advice, alert.advice.contains("38 °C or more, that's a fever") && alert.advice.contains("39.4 °C or more") && alert.advice.contains("emergency number now"))
        assertFalse(alert.title.contains("fever", ignoreCase = true))
        assertTrue(alert.body.contains("can't tell a fever for sure"))
        // Not long enough (1.5 hours), or not high enough.
        assertTrue(detect(input(skinHistory() + skinRecent(1.2, 4, 3)), AlertKind.POSSIBLE_FEVER).isEmpty())
        assertTrue(detect(input(skinHistory() + skinRecent(0.8)), AlertKind.POSSIBLE_FEVER).isEmpty())
        // In °F where the person uses imperial units.
        val imperial = detect(input(skinHistory() + skinRecent(1.2), units = Units.IMPERIAL), AlertKind.POSSIBLE_FEVER).single()
        assertTrue(imperial.advice, imperial.advice.contains("100.4 °F") && imperial.advice.contains("103 °F"))
        assertTrue(imperial.body.contains("+2.2 °F"))
    }

    @Test
    fun `a smaller rise counts with resting heart rate and breathing up, not in a workout, and the cycle's second half asks for more`() {
        val withSigns = usual + night(today, 60.0, 51.0, 15.6)
        assertEquals(1, detect(input(skinHistory() + skinRecent(0.8), days = withSigns), AlertKind.POSSIBLE_FEVER).size)
        assertTrue(detect(input(skinHistory() + skinRecent(0.8), days = usual + night(today, 60.0, 51.0, 14.1)), AlertKind.POSSIBLE_FEVER).isEmpty())
        // A workout and the hour after warm the skin: left out.
        assertTrue(detect(input(skinHistory() + skinRecent(1.2), workouts = listOf(now - 6 * hour..now - 3 * hour)), AlertKind.POSSIBLE_FEVER).isEmpty())
        // In the luteal phase, only with HRV or breathing too.
        assertTrue(detect(input(skinHistory() + skinRecent(1.2), days = usual + night(today, 56.0, 51.0, 14.1), luteal = true), AlertKind.POSSIBLE_FEVER).isEmpty())
        assertEquals(1, detect(input(skinHistory() + skinRecent(1.2), days = withSigns, luteal = true), AlertKind.POSSIBLE_FEVER).size)
    }

    @Test
    fun `a night's own temperature deviation can show it too`() {
        val alert = detect(input(days = usual + night(today, 56.0, 51.0, 14.1, temp = 1.3)), AlertKind.POSSIBLE_FEVER).single()
        assertEquals("fever-night:$today", alert.key)
        assertTrue(alert.body.contains("Check with a thermometer"))
        assertTrue(detect(input(days = usual + night(today, 56.0, 51.0, 14.1, temp = 0.7)), AlertKind.POSSIBLE_FEVER).isEmpty())
    }

    // ---- A pattern that can come with a serious infection ----

    private fun every5(metric: Metric, fromAgo: Int, toAgo: Int, value: Double) =
        (0..(fromAgo - toAgo) * 12).map { k -> s(metric, now - fromAgo * hour + k * 5 * minute, value) }

    @Test
    fun `a raised temperature with a fast heart rate and fast breathing is the highest level, and never called sepsis`() {
        val base = skinHistory() + skinRecent(0.8)
        val alert = detect(input(base + every5(Metric.HEART_RATE, 5, 2, 108.0) + every5(Metric.RESPIRATORY_RATE, 5, 2, 24.0)), AlertKind.INFECTION_SIGNS).single()
        assertEquals(AlertLevel.URGENT, alert.level)
        assertEquals("infection:${(now - 5 * hour) / (30 * minute)}", alert.key)
        assertTrue(alert.advice, alert.advice.startsWith("If you're confused, very drowsy, breathless or feel very unwell, call your local emergency number now."))
        assertTrue(alert.advice.contains("call a doctor or a nurse line now"))
        assertTrue(alert.body, alert.body.contains("Check with a thermometer") && alert.body.contains("doctors check for sepsis when they see these together"))
        assertFalse(alert.title.contains("sepsis", ignoreCase = true))
        // Each part matters: not with breathing under 22, nor a heart rate under 100.
        assertTrue(detect(input(base + every5(Metric.HEART_RATE, 5, 2, 108.0) + every5(Metric.RESPIRATORY_RATE, 5, 2, 20.0)), AlertKind.INFECTION_SIGNS).isEmpty())
        assertTrue(detect(input(base + every5(Metric.HEART_RATE, 5, 2, 95.0) + every5(Metric.RESPIRATORY_RATE, 5, 2, 24.0)), AlertKind.INFECTION_SIGNS).isEmpty())
        assertTrue(detect(input(skinHistory() + every5(Metric.HEART_RATE, 5, 2, 108.0) + every5(Metric.RESPIRATORY_RATE, 5, 2, 24.0)), AlertKind.INFECTION_SIGNS).isEmpty())
    }

    // ---- Fast breathing at rest ----

    @Test
    fun `fast breathing, 24 or more at rest for half an hour, past the person's usual`() {
        val asleep = listOf(SleepSession(now - 7 * hour, now - hour))
        val alert = detect(input(every5(Metric.RESPIRATORY_RATE, 4, 3, 25.0), sleep = asleep), AlertKind.FAST_BREATHING).single()
        assertEquals(AlertLevel.DOCTOR, alert.level)
        assertEquals("fast-breathing:${(now - 4 * hour) / (30 * minute)}", alert.key)
        assertTrue(alert.advice.startsWith("If you're struggling to breathe") && alert.advice.contains("re-check"))
        assertTrue(detect(input(every5(Metric.RESPIRATORY_RATE, 4, 3, 23.0), sleep = asleep), AlertKind.FAST_BREATHING).isEmpty())
        // Twenty minutes isn't sustained.
        assertTrue(detect(input((0..4).map { s(Metric.RESPIRATORY_RATE, now - 4 * hour + it * 5 * minute, 25.0) }, sleep = asleep), AlertKind.FAST_BREATHING).isEmpty())
        // Someone who usually breathes 22 a minute: 25 is their usual plus 3.
        val fast = usual.map { it.copy(respiratoryRate = 22.0) }
        assertTrue(detect(input(every5(Metric.RESPIRATORY_RATE, 4, 3, 24.5), sleep = asleep, days = fast), AlertKind.FAST_BREATHING).isEmpty())
        // A night's average.
        assertEquals("fast-breathing-night:$today", detect(input(days = usual + night(today, 56.0, 51.0, 26.0)), AlertKind.FAST_BREATHING).single().key)
    }

    // ---- Low oxygen at rest ----

    @Test
    fun `low oxygen at rest, three readings of 92 or under in an hour, and 88 or under could need care now`() {
        fun readings(vararg v: Double) = v.mapIndexed { k, x -> s(Metric.SPO2, now - 3 * hour + k * 15 * minute, x) }
        val low = detect(input(readings(91.0, 90.0, 92.0)), AlertKind.LOW_OXYGEN).single()
        assertEquals(AlertLevel.DOCTOR, low.level)
        assertEquals("oxygen-rest:${(now - 3 * hour) / hour}", low.key)
        assertTrue(low.advice.startsWith("Sit still") && low.advice.contains("re-check") && low.advice.contains("emergency number"))
        val urgent = detect(input(readings(91.0, 87.0, 90.0)), AlertKind.LOW_OXYGEN).single()
        assertEquals(AlertLevel.URGENT, urgent.level)
        assertTrue(urgent.advice.startsWith("If you're short of breath") && urgent.advice.contains("re-check"))
        // Two aren't several; walking about isn't rest.
        assertTrue(detect(input(readings(91.0, 93.0, 90.0)), AlertKind.LOW_OXYGEN).isEmpty())
        val walking = listOf(s(Metric.STEPS, now - 4 * hour, 6000.0, now - hour))
        assertTrue(detect(input(readings(91.0, 90.0, 92.0) + walking), AlertKind.LOW_OXYGEN).isEmpty())
        // Where the awake rule sees the same readings, it's one alert.
        assertEquals(1, detect(input(readings(86.0, 85.0, 87.0)), AlertKind.LOW_OXYGEN).size)
        assertEquals(1, detect(input(readings(86.0, 85.0, 87.0), extra = ExtraAlerts()), AlertKind.LOW_OXYGEN).size)
    }

    // ---- Blood pressure ----

    @Test
    fun `blood pressure of 180 over 120 or more could need care now, with a re-check`() {
        val high = detect(input(bp = listOf(BloodPressure(now - hour, 186, 104))), AlertKind.HIGH_BLOOD_PRESSURE).single()
        assertEquals(AlertLevel.URGENT, high.level)
        assertEquals("bp-high:${(now - hour) / hour}", high.key)
        assertTrue(high.advice, high.advice.startsWith("If you have chest pain, shortness of breath, back pain, numbness or weakness") && high.advice.contains("re-check"))
        assertEquals(1, detect(input(bp = listOf(BloodPressure(now - hour, 150, 122))), AlertKind.HIGH_BLOOD_PRESSURE).size)
        assertTrue(detect(input(bp = listOf(BloodPressure(now - hour, 178, 118))), AlertKind.HIGH_BLOOD_PRESSURE).isEmpty())
        // Two readings close together are one alert.
        assertEquals(1, detect(input(bp = listOf(BloodPressure(now - hour, 186, 104), BloodPressure(now - 50 * minute, 182, 101))), AlertKind.HIGH_BLOOD_PRESSURE).size)
    }

    @Test
    fun `low blood pressure only with dizziness or a fast heart rate`() {
        val low = BloodPressure(now - hour, 85, 55)
        assertTrue(detect(input(bp = listOf(low)), AlertKind.LOW_BLOOD_PRESSURE).isEmpty())
        val dizzy = detect(input(bp = listOf(low), dizzy = listOf(now - 2 * hour)), AlertKind.LOW_BLOOD_PRESSURE).single()
        assertEquals(AlertLevel.DOCTOR, dizzy.level)
        assertTrue(dizzy.body.contains("dizzy or faint") && dizzy.advice.contains("re-check") && dizzy.advice.contains("emergency number"))
        assertEquals(1, detect(input(bp = listOf(low.copy(pulse = 112))), AlertKind.LOW_BLOOD_PRESSURE).size)
        assertTrue(detect(input(bp = listOf(BloodPressure(now - hour, 95, 62, pulse = 112))), AlertKind.LOW_BLOOD_PRESSURE).isEmpty())
    }

    // ---- Glucose ----

    @Test
    fun `glucose under 3 is urgent, under 3·9 to treat now, in the person's units`() {
        val severe = detect(input(glucose = listOf(GlucoseReading(now - hour, 2.8))), AlertKind.LOW_GLUCOSE).single()
        assertEquals(AlertLevel.URGENT, severe.level)
        assertEquals("glucose-low:${(now - hour) / hour}", severe.key)
        assertTrue(severe.advice.startsWith("If you can't safely eat or drink") && severe.advice.contains("re-check in 15 minutes"))
        assertTrue(severe.body.contains("2.8 mmol/L"))
        val low = detect(input(glucose = listOf(GlucoseReading(now - hour, 3.5)), glucoseUnit = GlucoseUnit.MG_DL), AlertKind.LOW_GLUCOSE).single()
        assertEquals(AlertLevel.DOCTOR, low.level)
        assertTrue(low.body, low.body.contains("63 mg/dL"))
        assertTrue(detect(input(glucose = listOf(GlucoseReading(now - hour, 4.0))), AlertKind.LOW_GLUCOSE).isEmpty())
    }

    @Test
    fun `glucose over 16·7, or over 13·9 twice, means calling the care team, urgent with fast breathing`() {
        val high = detect(input(glucose = listOf(GlucoseReading(now - hour, 17.2))), AlertKind.HIGH_GLUCOSE).single()
        assertEquals(AlertLevel.DOCTOR, high.level)
        assertEquals("glucose-high:$today", high.key)
        assertTrue(high.advice.startsWith("If you're being sick, breathing fast") && high.advice.contains("re-check"))
        assertEquals(1, detect(input(glucose = listOf(GlucoseReading(now - 3 * hour, 14.5), GlucoseReading(now - hour, 14.2))), AlertKind.HIGH_GLUCOSE).size)
        assertTrue(detect(input(glucose = listOf(GlucoseReading(now - hour, 14.5))), AlertKind.HIGH_GLUCOSE).isEmpty())
        val breathing = every5(Metric.RESPIRATORY_RATE, 2, 1, 24.0)
        assertEquals(AlertLevel.URGENT, detect(input(breathing, glucose = listOf(GlucoseReading(now - hour, 17.2))), AlertKind.HIGH_GLUCOSE).single().level)
    }

    // ---- Quick weight gain ----

    @Test
    fun `weight up 1 kg in a day or 2 kg in a week, from a scale only`() {
        fun w(daysAgo: Double, kg: Double, manual: Boolean = false) = s(Metric.WEIGHT, now - (daysAgo * day).toLong(), kg, device = scale, manual = manual)
        val gain = detect(input(listOf(w(1.0, 70.0), w(0.0, 71.2))), AlertKind.WEIGHT_GAIN).single()
        assertEquals(AlertLevel.WATCH, gain.level)
        assertEquals("weight-gain:$today", gain.key)
        assertTrue(gain.body, gain.body.contains("1.2 kg more than a day before") && gain.body.contains("Re-check"))
        assertTrue(gain.advice.contains("heart, kidney or liver") && gain.advice.contains("swelling") && gain.advice.contains("call your care team"))
        assertTrue(detect(input(listOf(w(1.0, 70.0), w(0.0, 70.8))), AlertKind.WEIGHT_GAIN).isEmpty())
        // Over the week.
        assertTrue(detect(input(listOf(w(6.0, 70.0), w(3.0, 71.0), w(1.0, 71.5), w(0.0, 72.1))), AlertKind.WEIGHT_GAIN).single().body.contains("more than earlier this week"))
        // Typed in by hand: left out.
        assertTrue(detect(input(listOf(w(1.0, 70.0, manual = true), w(0.0, 71.2))), AlertKind.WEIGHT_GAIN).isEmpty())
        // In pounds.
        assertTrue(detect(input(listOf(w(1.0, 70.0), w(0.0, 71.2)), units = Units.IMPERIAL), AlertKind.WEIGHT_GAIN).single().body.contains("2.6 lb"))
        // Off: nothing.
        assertTrue(detect(input(listOf(w(1.0, 70.0), w(0.0, 71.2)), extra = all.copy(weightGain = false)), AlertKind.WEIGHT_GAIN).isEmpty())
    }

    @Test
    fun `every alert that could need care now starts with when to call emergency services`() {
        val urgent = listOf(
            input(skinHistory() + skinRecent(0.8) + every5(Metric.HEART_RATE, 5, 2, 108.0) + every5(Metric.RESPIRATORY_RATE, 5, 2, 24.0)),
            input(bp = listOf(BloodPressure(now - hour, 186, 104))),
            input(glucose = listOf(GlucoseReading(now - hour, 2.5))),
            input((0..2).map { s(Metric.SPO2, now - 3 * hour + it * 15 * minute, 86.0) }),
        ).flatMap { AlertRules.detect(it) }.filter { it.level == AlertLevel.URGENT }
        assertEquals(4, urgent.size)
        urgent.forEach { a -> assertTrue(a.advice, a.advice.substringBefore(". ").contains("emergency number")) }
        assertTrue(ExtraRules.FEVER_RISE == 1.0 && ExtraRules.FAST_BREATHING == 24.0 && ExtraRules.OXYGEN_URGENT == 88.0)
    }
}
