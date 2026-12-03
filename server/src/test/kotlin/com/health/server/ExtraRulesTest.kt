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
import com.health.api.isEmergency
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
    private val thermometer = DeviceRef("thermo", "Braun ThermoScan", DeviceKind.THERMOMETER)
    private val oximeter = DeviceRef("oxi", "Fingertip oximeter", DeviceKind.PULSE_OXIMETER)
    private val devices = listOf(ring, scale, thermometer, oximeter).associateBy { it.id }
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
        kept: List<AlertRules.Kept> = emptyList(),
        rhythm: Boolean = true,
    ) = AlertRules.Input(
        now, samples, sleep, workouts, devices, days, luteal, AlertSettings(extra = extra, rhythm = rhythm), zone,
        bloodPressure = bp, glucose = glucose, dizzy = dizzy, units = units, glucoseUnit = glucoseUnit, kept = kept,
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

    // ---- Measured temperature ----

    /** A thermometer's reading of [c] °C, [hoursAgo] hours ago. */
    private fun temp(c: Double, hoursAgo: Double, manual: Boolean = false) =
        s(Metric.BODY_TEMPERATURE, now - (hoursAgo * hour).toLong(), c, device = thermometer, manual = manual)

    private val thermometerOnly = ExtraAlerts(thermometer = true)

    private fun fevers(i: AlertRules.Input) = detect(i, AlertKind.POSSIBLE_FEVER)

    @Test
    fun `a thermometer's 38 °C is a fever to rest with, 39·4 means a doctor now, 40 could need care now`() {
        val fever = fevers(input(listOf(temp(38.2, 1.0)), extra = thermometerOnly)).single()
        assertEquals(AlertLevel.WATCH, fever.level)
        assertEquals("temperature:${(now - hour) / (30 * minute)}", fever.key)
        assertEquals("Your temperature shows a fever", fever.title)
        assertTrue(fever.body, fever.body.startsWith("It read 38.2 °C at 7:00 am today (from Braun ThermoScan).") && fever.body.contains("38 °C or more is a fever"))
        assertTrue(fever.advice, fever.advice.startsWith("Rest, drink plenty") && fever.advice.contains("more than 3 days") && fever.advice.contains("39.4 °C"))
        assertTrue(fever.advice, fever.advice.contains("40 °C or more, or you have a stiff neck") && fever.advice.contains("call your local emergency number now"))
        assertEquals(listOf("Braun ThermoScan"), fever.devices)
        // Under 38 isn't.
        assertTrue(fevers(input(listOf(temp(37.9, 1.0)), extra = thermometerOnly)).isEmpty())
        // 39.4 or more: a doctor now.
        val high = fevers(input(listOf(temp(39.5, 1.0)), extra = thermometerOnly)).single()
        assertEquals(AlertLevel.DOCTOR, high.level)
        assertTrue(high.advice, high.advice.startsWith("Call a doctor or a nurse line now"))
        // 40 or more: the emergency level, its advice starting with when to call.
        val veryHigh = fevers(input(listOf(temp(40.1, 1.0)), extra = thermometerOnly)).single()
        assertEquals(AlertLevel.URGENT, veryHigh.level)
        assertTrue(veryHigh.level.isEmergency)
        assertTrue(veryHigh.advice, veryHigh.advice.substringBefore(". ").contains("call your local emergency number now") && veryHigh.advice.contains("re-check"))
        // Typed in counts the same, without a device named.
        val typed = fevers(input(listOf(temp(38.4, 1.0, manual = true)), extra = thermometerOnly)).single()
        assertTrue(typed.body, typed.body.startsWith("It read 38.4 °C at 7:00 am today."))
        // In °F for imperial units.
        val imperial = fevers(input(listOf(temp(38.0, 1.0)), extra = thermometerOnly, units = Units.IMPERIAL)).single()
        assertTrue(imperial.body, imperial.body.contains("100.4 °F"))
        assertTrue(imperial.advice, imperial.advice.contains("103 °F") && imperial.advice.contains("104 °F"))
        // On with either switch, off with neither; an hour-old reading outside the lookback isn't raised.
        assertEquals(1, fevers(input(listOf(temp(38.2, 1.0)), extra = ExtraAlerts(fever = true))).size)
        assertTrue(fevers(input(listOf(temp(38.2, 1.0)), extra = ExtraAlerts())).isEmpty())
        assertTrue(fevers(input(listOf(temp(38.2, 40.0)), extra = thermometerOnly)).isEmpty())
        assertEquals(ExtraRules.THERMOMETER_FEVER_C, 38.0, 0.0)
        assertEquals(ExtraRules.THERMOMETER_HIGH_C, 39.4, 0.0)
        assertEquals(ExtraRules.THERMOMETER_URGENT_C, 40.0, 0.0)
    }

    @Test
    fun `a fever over days is one spell, one key, and past 3 days a doctor's`() {
        val early = listOf(temp(38.4, 80.0), temp(38.6, 60.0), temp(37.4, 50.0))
        val later = listOf(temp(38.3, 40.0), temp(38.5, 20.0), temp(38.2, 1.0))
        val spell = fevers(input(early + later, extra = thermometerOnly)).single()
        assertEquals("temperature:${(now - 80 * hour) / (30 * minute)}", spell.key)
        assertEquals(AlertLevel.DOCTOR, spell.level)
        assertEquals("Your fever has lasted more than 3 days", spell.title)
        assertTrue(spell.body, spell.body.contains("5 times") && spell.body.contains("up to 38.6 °C") && spell.body.contains("more than 3 days"))
        assertTrue(spell.advice.startsWith("Call a doctor or a nurse line today"))
        // A day and a half in, the same key (a reading back under in between doesn't end it).
        val sooner = input(early + temp(38.3, 40.0) + temp(37.5, 30.0), extra = thermometerOnly)
        assertEquals(spell.key, fevers(sooner).single().key)
        // A day without a fever reading between: two spells, and only the recent one is raised.
        assertEquals("temperature:${(now - 2 * hour) / (30 * minute)}", fevers(input(listOf(temp(38.4, 60.0), temp(38.4, 2.0)), extra = thermometerOnly)).single().key)
        // Back under since: said so, still the same spell.
        val under = fevers(input(listOf(temp(38.8, 10.0), temp(37.2, 1.0)), extra = thermometerOnly)).single()
        assertTrue(under.body, under.body.contains("Your latest reading, 37.2 °C at 7:00 am today, is under 38 °C"))
    }

    @Test
    fun `a fever with a fast heart rate and fast breathing is the emergency level, and one alert with the skin's pattern`() {
        val signs = every5(Metric.HEART_RATE, 2, 0, 108.0) + every5(Metric.RESPIRATORY_RATE, 2, 0, 24.0)
        val alert = fevers(input(signs + temp(38.4, 1.0), extra = thermometerOnly)).single()
        assertEquals(AlertLevel.URGENT, alert.level)
        assertEquals(ExtraRules.FEVER_WITH_SIGNS_TITLE, alert.title)
        assertTrue(alert.advice, alert.advice.startsWith("If you're confused, very drowsy, breathless or feel very unwell, call your local emergency number now."))
        assertTrue(alert.body, alert.body.contains("about 108 bpm") && alert.body.contains("doctors check for sepsis") && !alert.title.contains("sepsis", ignoreCase = true))
        // A fingertip oximeter's pulse counts as the heart rate around the reading.
        val oximeterPulse = listOf(s(Metric.HEART_RATE, now - hour + 5 * minute, 112.0, device = oximeter))
        assertEquals(AlertLevel.URGENT, fevers(input(oximeterPulse + every5(Metric.RESPIRATORY_RATE, 2, 0, 24.0) + temp(38.4, 1.0), extra = thermometerOnly)).single().level)
        // Not without the breathing.
        assertEquals(AlertLevel.WATCH, fevers(input(every5(Metric.HEART_RATE, 2, 0, 108.0) + temp(38.4, 1.0), extra = thermometerOnly)).single().level)
        // With the skin's pattern in the same hours: the measured fever alone.
        val skin = skinHistory() + skinRecent(0.8) + every5(Metric.HEART_RATE, 5, 2, 108.0) + every5(Metric.RESPIRATORY_RATE, 5, 2, 24.0)
        assertEquals(1, detect(input(skin), AlertKind.INFECTION_SIGNS).size)
        val both = AlertRules.detect(input(skin + temp(38.4, 3.0))).filter { it.level == AlertLevel.URGENT }
        assertEquals(listOf(AlertKind.POSSIBLE_FEVER), both.map { it.kind })
    }

    @Test
    fun `35 °C or under is too cold, and could need care now`() {
        val low = detect(input(listOf(temp(34.8, 1.0)), extra = thermometerOnly), AlertKind.LOW_TEMPERATURE).single()
        assertEquals(AlertLevel.URGENT, low.level)
        assertEquals("temperature-low:${(now - hour) / (30 * minute)}", low.key)
        assertTrue(low.advice, low.advice.startsWith("If you're confused, very drowsy") && low.advice.contains("emergency number now") && low.advice.contains("re-check"))
        assertTrue(low.body, low.body.contains("34.8 °C") && low.body.contains("can read low"))
        assertTrue(detect(input(listOf(temp(35.1, 1.0)), extra = thermometerOnly), AlertKind.LOW_TEMPERATURE).isEmpty())
        assertTrue(detect(input(listOf(temp(34.8, 1.0)), units = Units.IMPERIAL, extra = thermometerOnly), AlertKind.LOW_TEMPERATURE).single().body.contains("95 °F or under"))
        assertTrue(detect(input(listOf(temp(34.8, 1.0)), extra = ExtraAlerts()), AlertKind.LOW_TEMPERATURE).isEmpty())
    }

    @Test
    fun `a thermometer reading takes over the skin's alert, one key, in the measured words`() {
        val skin = skinHistory() + skinRecent(1.2)
        val skinKey = "fever:${(now - 5 * hour) / (30 * minute)}"
        assertEquals(skinKey, fevers(input(skin)).single().key)
        // A fever reading after it: the same alert, now measured.
        val measured = fevers(input(skin + temp(38.6, 1.0))).single()
        assertEquals(skinKey, measured.key)
        assertEquals("Your temperature shows a fever", measured.title)
        assertTrue(measured.body, measured.body.contains("38.6 °C") && measured.body.contains("Your skin temperature had been well above your usual before it"))
        assertEquals(now - 5 * hour, measured.start)
        // Higher: the same key at a doctor's level (the kept alert never goes down).
        val high = fevers(input(skin + temp(38.6, 1.5) + temp(39.6, 0.5))).single()
        assertEquals(skinKey to AlertLevel.DOCTOR, high.key to high.level)
        // A normal reading takes it over too, to say so.
        val normal = fevers(input(skin + temp(37.1, 1.0))).single()
        assertEquals(skinKey to AlertLevel.WATCH, normal.key to normal.level)
        assertEquals("Your thermometer didn't show a fever", normal.title)
        assertTrue(normal.body.contains("37.1 °C"))
        // A kept skin alert, not put away, though its readings have gone from view: still its key.
        val kept = AlertRules.Kept("fever:123", now - 20 * hour, now - 16 * hour, putAway = false)
        assertEquals("fever:123", fevers(input(listOf(temp(38.4, 6.0)), kept = listOf(kept))).single().key)
        // Put away: a measured fever is its own alert (and told), never hidden under it.
        assertEquals("temperature:${(now - 6 * hour) / (30 * minute)}", fevers(input(listOf(temp(38.4, 6.0)), kept = listOf(kept.copy(putAway = true)))).single().key)
        val putAway = AlertRules.Kept(skinKey, now - 5 * hour, now - 2 * hour, putAway = true)
        assertTrue(fevers(input(skin + temp(38.6, 1.0), kept = listOf(putAway))).single().key.startsWith("temperature:"))
        // Measured first: the thermometer's spell keeps its key, and the skin's isn't raised beside it.
        assertEquals("temperature:${(now - 8 * hour) / (30 * minute)}", fevers(input(skin + temp(38.5, 8.0))).single().key)
        // Only with the skin switch does the skin's alert show at all.
        assertEquals("temperature:${(now - hour) / (30 * minute)}", fevers(input(skin + temp(38.6, 1.0), extra = thermometerOnly)).single().key)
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

    @Test
    fun `one fingertip oximeter reading of 92 or under counts, 88 or under could need care now, and a ring's at the same moment isn't counted twice`() {
        fun oxi(v: Double, at: Long = now - 2 * hour) = s(Metric.SPO2, at, v, device = oximeter)
        val oxygen = ExtraAlerts(oxygenAtRest = true)
        // Walking about before it and inside what a ring thought was sleep: a reading taken on purpose still counts.
        val walking = listOf(s(Metric.STEPS, now - 4 * hour, 6000.0, now - hour))
        val asleep = listOf(SleepSession(now - 3 * hour, now - hour))
        val low = detect(input(listOf(oxi(91.0)) + walking, sleep = asleep, extra = oxygen), AlertKind.LOW_OXYGEN).single()
        assertEquals(AlertLevel.DOCTOR, low.level)
        assertEquals("oxygen-rest:${(now - 2 * hour) / hour}", low.key)
        assertTrue(low.body, low.body.startsWith("It read 91% at 6:00 am today (from Fingertip oximeter)."))
        assertTrue(low.advice, low.advice.startsWith("Sit still") && low.advice.contains("re-check") && low.advice.contains("emergency number"))
        val urgent = detect(input(listOf(oxi(87.0)), extra = oxygen), AlertKind.LOW_OXYGEN).single()
        assertEquals(AlertLevel.URGENT, urgent.level)
        assertTrue(detect(input(listOf(oxi(93.0)), extra = oxygen), AlertKind.LOW_OXYGEN).isEmpty())
        // A re-check half an hour on is the same alert.
        val again = detect(input(listOf(oxi(91.0), oxi(90.0, now - 90 * minute)), extra = oxygen), AlertKind.LOW_OXYGEN).single()
        assertEquals(low.key, again.key)
        assertTrue(again.evidence.contains(com.health.api.AlertReading("Readings you took", "91%, 90%")))
        // A ring's readings at the oximeter's moment aren't counted again: its two others aren't three in an hour.
        val ringToo = listOf(91.0, 90.0, 92.0).mapIndexed { k, v -> s(Metric.SPO2, now - 2 * hour + k * 15 * minute, v) }
        val one = detect(input(ringToo + oxi(90.0, now - 2 * hour + minute), extra = oxygen), AlertKind.LOW_OXYGEN).single()
        assertTrue(one.evidence.none { it.label == "Low readings" })
        // A ring's own three in an hour, with an oximeter's reading among them: one alert, each counted once.
        val ringFour = listOf(91.0, 90.0, 92.0, 91.0).mapIndexed { k, v -> s(Metric.SPO2, now - 2 * hour + k * 15 * minute, v) }
        val both = detect(input(ringFour + oxi(90.0, now - 2 * hour + minute), extra = oxygen), AlertKind.LOW_OXYGEN).single()
        assertTrue(both.evidence.toString(), both.evidence.contains(com.health.api.AlertReading("Low readings", "3 from a ring or watch")))
        assertTrue(both.body, both.body.contains("also had 3 readings"))
        // The awake rule (always on) doesn't take a ring's and an oximeter's reading of one moment for two in a row.
        val pair = listOf(s(Metric.SPO2, now - 2 * hour, 86.0), oxi(86.0, now - 2 * hour + minute))
        assertTrue(detect(input(pair, extra = ExtraAlerts()), AlertKind.LOW_OXYGEN).isEmpty())
        // Two of the oximeter's own, inside what a ring thought was sleep: the awake rule sees them (someone took them).
        assertEquals(1, detect(input(listOf(oxi(86.0), oxi(85.0, now - 2 * hour + 10 * minute)), sleep = asleep, extra = ExtraAlerts()), AlertKind.LOW_OXYGEN).size)
        // And never as a night's dips.
        val night = listOf(SleepSession(now - 9 * hour, now - hour))
        val spots = listOf(85.0, 86.0, 84.0).mapIndexed { k, v -> oxi(v, now - 6 * hour + k * hour) }
        assertTrue(detect(input(spots, sleep = night, extra = ExtraAlerts()), AlertKind.OXYGEN_DIPS).isEmpty())
    }

    // ---- An irregular pulse from a cuff ----

    @Test
    fun `a cuff's irregular pulse on two readings in two weeks is worth a doctor, never named`() {
        fun bp(ago: Long, irregular: Boolean? = true) = BloodPressure(now - ago, 128, 82, pulse = 76, source = "Omron M7", irregularPulse = irregular)
        val alert = detect(input(bp = listOf(bp(5 * day), bp(hour))), AlertKind.IRREGULAR_PULSE).single()
        assertEquals(AlertLevel.DOCTOR, alert.level)
        assertEquals("irregular-pulse:${(now - 5 * day) / hour}", alert.key)
        assertEquals("Your blood pressure monitor noticed an irregular pulse", alert.title)
        assertTrue(alert.body, alert.body.startsWith("Your blood pressure monitor noticed an irregular pulse. This is worth mentioning to a doctor; it can have many causes."))
        assertTrue(alert.body, alert.body.contains("2 readings in the last 2 weeks"))
        assertTrue(alert.advice, alert.advice.contains("emergency number"))
        listOf(alert.title, alert.body, alert.advice).forEach { assertFalse(it, it.contains("fibrillation", ignoreCase = true) || it.contains("AFib", ignoreCase = true)) }
        assertEquals(listOf("Omron M7"), alert.devices)
        // One flag isn't enough; nor two three weeks apart; nor readings it didn't flag.
        assertTrue(detect(input(bp = listOf(bp(hour))), AlertKind.IRREGULAR_PULSE).isEmpty())
        assertTrue(detect(input(bp = listOf(bp(20 * day), bp(hour))), AlertKind.IRREGULAR_PULSE).isEmpty())
        assertTrue(detect(input(bp = listOf(bp(5 * day, false), bp(2 * day, null), bp(hour))), AlertKind.IRREGULAR_PULSE).isEmpty())
        // Still flagging: the same alert, keyed by the first.
        val more = detect(input(bp = listOf(bp(20 * day), bp(10 * day), bp(hour))), AlertKind.IRREGULAR_PULSE).single()
        assertEquals("irregular-pulse:${(now - 20 * day) / hour}", more.key)
        // Raised while the latest is new; off with the rhythm switch.
        assertTrue(detect(input(bp = listOf(bp(5 * day), bp(3 * day))), AlertKind.IRREGULAR_PULSE).isEmpty())
        assertTrue(detect(input(bp = listOf(bp(5 * day), bp(hour)), rhythm = false), AlertKind.IRREGULAR_PULSE).isEmpty())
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
            input(listOf(temp(40.2, 1.0))),
            input(listOf(temp(34.6, 1.0))),
            input(listOf(s(Metric.SPO2, now - hour, 86.0, device = oximeter)), extra = ExtraAlerts(oxygenAtRest = true)),
        ).flatMap { AlertRules.detect(it) }.filter { it.level == AlertLevel.URGENT }
        assertEquals(7, urgent.size)
        urgent.forEach { a -> assertTrue(a.advice, a.advice.substringBefore(". ").contains("emergency number")) }
        assertTrue(ExtraRules.FEVER_RISE == 1.0 && ExtraRules.FAST_BREATHING == 24.0 && ExtraRules.OXYGEN_URGENT == 88.0)
    }
}
