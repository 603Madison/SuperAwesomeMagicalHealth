package com.health.server

import com.health.api.AlertKind
import com.health.api.AlertSettings
import com.health.api.HealthAlert
import com.health.api.AlertLevel
import com.health.api.AlertReading
import com.health.api.IllnessFeedback
import com.health.api.IllnessSensitivity
import com.health.api.IllnessSign
import com.health.api.SleepSummary
import com.health.server.insights.AlertRules
import com.health.server.insights.AlertRules.IllnessTuning
import com.health.server.insights.DayStats
import com.health.server.util.Days
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The signs of getting ill, tuned: each sensitivity's thresholds, what the person's answers teach
 * it (up and down, within bounds, and let go), and a recent change to hormone therapy.
 */
class AlertRulesTest {
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 1_794_470_400_000L // 2026-11-12 08:00 UTC
    private val zone = Days(ZoneOffset.UTC)
    private val today = zone.today(now)

    private fun night(date: LocalDate, rhr: Double, hrv: Double, breathing: Double, temp: Double = 0.0): DayStats {
        val end = zone.start(date) + 7 * hour
        return DayStats(
            date = date.toString(), restingHr = rhr, hrv = hrv, respiratoryRate = breathing, tempDeviation = temp,
            sleep = SleepSummary(end - 8 * hour, end, 450, 480, 94, 80, 90, 280, 30, true),
        )
    }

    /**
     * Four weeks of the person's usual: resting heart rate 55–57 (median 56, spread ~1.5), HRV
     * 50–53 (median 51.5), breathing 14.0–14.2 (median 14.1), temperature on the line.
     */
    private val usual = (28 downTo 1).map { k -> night(today.minusDays(k.toLong()), 55.0 + k % 3, 50.0 + k % 4, 14.0 + (k % 2) * 0.2) }

    private fun input(
        last: DayStats,
        sensitivity: IllnessSensitivity? = null,
        tuning: IllnessTuning = IllnessTuning(),
        hormoneChangeAt: Long? = null,
        days: List<DayStats> = usual + last,
    ) = AlertRules.Input(
        now, emptyList(), emptyList(), emptyList(), emptyMap(), days, false, AlertSettings(illnessSensitivity = sensitivity), zone,
        tuning = tuning, hormoneChangeAt = hormoneChangeAt,
    )

    private fun sick(i: AlertRules.Input) = AlertRules.detect(i).filter { it.kind == AlertKind.GETTING_SICK }

    // Two signs: resting heart rate +4 bpm and HRV −22%.
    private val twoSigns = night(today, 60.0, 40.0, 14.1)
    // Three: those and temperature +0.5 °C.
    private val threeSigns = night(today, 60.0, 40.0, 14.1, 0.5)
    // Two smaller ones: resting heart rate +2.8 bpm and temperature +0.27 °C.
    private val smallSigns = night(today, 58.8, 51.0, 14.1, 0.27)

    @Test
    fun `balanced, the default, is today's two of four`() {
        assertEquals(IllnessSensitivity.BALANCED, AlertSettings().sensitivity)
        assertEquals(AlertRules.BALANCED, AlertRules.thresholds(IllnessSensitivity.BALANCED))
        val alert = sick(input(twoSigns)).single()
        assertEquals(listOf(IllnessSign.RESTING_HEART_RATE, IllnessSign.HRV), alert.signs)
        assertEquals(alert, sick(input(twoSigns, IllnessSensitivity.BALANCED)).single())
        // One sign isn't enough, nor two small ones.
        assertTrue(sick(input(night(today, 60.0, 51.0, 14.1))).isEmpty())
        assertTrue(sick(input(smallSigns)).isEmpty())
        assertFalse(alert.body.contains("hormone"))
    }

    @Test
    fun `fewer alerts needs three of the four`() {
        assertEquals(3, AlertRules.FEWER.signsNeeded)
        assertTrue(sick(input(twoSigns, IllnessSensitivity.FEWER)).isEmpty())
        assertEquals(3, sick(input(threeSigns, IllnessSensitivity.FEWER)).single().evidence.size)
    }

    @Test
    fun `earlier counts smaller signs, still two of four`() {
        val t = AlertRules.EARLIER
        assertEquals(2, t.signsNeeded)
        assertTrue(t.restingBpm < AlertRules.BALANCED.restingBpm && t.hrvShare < AlertRules.BALANCED.hrvShare)
        assertTrue(t.temperatureC < AlertRules.BALANCED.temperatureC && t.breathingPerMin < AlertRules.BALANCED.breathingPerMin)
        val alert = sick(input(smallSigns, IllnessSensitivity.EARLIER)).single()
        assertEquals(listOf(IllnessSign.RESTING_HEART_RATE, IllnessSign.TEMPERATURE), alert.signs)
        // Still not one sign alone.
        assertTrue(sick(input(night(today, 58.8, 51.0, 14.1), IllnessSensitivity.EARLIER)).isEmpty())
    }

    @Test
    fun `the resting rise follows the sensitivity`() {
        val base = (30 downTo 3).map { k -> night(today.minusDays(k.toLong()), 55.0, 50.0, 14.0) }
        fun rise(by: Double, s: IllnessSensitivity?, tuning: IllnessTuning = IllnessTuning()) = AlertRules.detect(
            input(night(today, 55.0 + by, 50.0, 14.0), s, tuning, days = base + (2 downTo 0).map { k -> night(today.minusDays(k.toLong()), 55.0 + by, 50.0, 14.0) }),
        ).filter { it.kind == AlertKind.RESTING_HEART_RISE }
        assertTrue(rise(9.0, null).isEmpty())
        assertEquals(listOf(IllnessSign.RESTING_HEART_RATE), rise(10.0, null).single().signs)
        assertTrue(rise(11.0, IllnessSensitivity.FEWER).isEmpty())
        assertEquals(1, rise(12.0, IllnessSensitivity.FEWER).size)
        assertEquals(1, rise(8.0, IllnessSensitivity.EARLIER).size)
        assertTrue(rise(7.0, IllnessSensitivity.EARLIER).isEmpty())
        // Tuned up (1.2 times): 12 bpm, not 10.
        val tuned = (1..3).fold(IllnessTuning()) { t, _ -> AlertRules.learn(t, listOf(IllnessSign.RESTING_HEART_RATE), IllnessFeedback.FELT_FINE) }
        assertTrue(rise(11.0, null, tuned).isEmpty())
        assertEquals(1, rise(12.5, null, tuned).size)
    }

    @Test
    fun `I felt fine raises a sign a little each time after the first, up to one and a half times`() {
        val temp = listOf(IllnessSign.TEMPERATURE)
        var t = IllnessTuning()
        t = AlertRules.learn(t, temp, IllnessFeedback.FELT_FINE)
        // Once is noted, and changes nothing yet.
        assertEquals(1.0, t.factor(IllnessSign.TEMPERATURE), 1e-9)
        assertTrue(AlertRules.tuned(t).isEmpty())
        t = AlertRules.learn(t, temp, IllnessFeedback.FELT_FINE)
        assertEquals(1.1, t.factor(IllnessSign.TEMPERATURE), 1e-9)
        t = AlertRules.learn(t, temp, IllnessFeedback.FELT_FINE)
        assertEquals(1.2, t.factor(IllnessSign.TEMPERATURE), 1e-9)
        assertEquals(listOf("Tuned to you: temperature counts a little less (3 alerts you said you felt fine)"), AlertRules.tuned(t).map { it.text })
        // Only the signs behind the alert.
        assertEquals(1.0, t.factor(IllnessSign.HRV), 1e-9)
        // Never past 1.5 times.
        repeat(10) { t = AlertRules.learn(t, temp, IllnessFeedback.FELT_FINE) }
        assertEquals(1.5, t.factor(IllnessSign.TEMPERATURE), 1e-9)
        assertEquals(AlertRules.TUNE_MAX_STEPS, t.signs.getValue(IllnessSign.TEMPERATURE).steps)
        assertEquals("Tuned to you: temperature counts less (13 alerts you said you felt fine)", AlertRules.tuned(t).single().text)
        // Something else explains it: nothing changes.
        assertEquals(t, AlertRules.learn(t, temp, IllnessFeedback.SOMETHING_ELSE))
    }

    @Test
    fun `I was getting sick takes a step back, and back at the start it's let go`() {
        val signs = listOf(IllnessSign.TEMPERATURE, IllnessSign.HRV)
        var t = (1..3).fold(IllnessTuning()) { acc, _ -> AlertRules.learn(acc, signs, IllnessFeedback.FELT_FINE) }
        assertEquals(1.2, t.factor(IllnessSign.HRV), 1e-9)
        t = AlertRules.learn(t, listOf(IllnessSign.HRV), IllnessFeedback.GETTING_SICK)
        assertEquals(1.1, t.factor(IllnessSign.HRV), 1e-9)
        assertEquals(1.2, t.factor(IllnessSign.TEMPERATURE), 1e-9)
        assertEquals(
            listOf(
                "Tuned to you: HRV counts a little less (3 alerts you said you felt fine, 1 you were getting sick)",
                "Tuned to you: temperature counts a little less (3 alerts you said you felt fine)",
            ),
            AlertRules.tuned(t).map { it.text },
        )
        t = AlertRules.learn(t, listOf(IllnessSign.HRV), IllnessFeedback.GETTING_SICK)
        assertEquals(1.0, t.factor(IllnessSign.HRV), 1e-9)
        assertFalse(IllnessSign.HRV in t.signs)
        // Never below where it started.
        t = AlertRules.learn(t, listOf(IllnessSign.HRV), IllnessFeedback.GETTING_SICK)
        assertEquals(1.0, t.factor(IllnessSign.HRV), 1e-9)
        assertEquals(listOf(IllnessSign.TEMPERATURE), AlertRules.tuned(t).map { it.sign })
        // A reset is the tuning as it started.
        assertEquals(1.0, IllnessTuning().factor(IllnessSign.TEMPERATURE), 1e-9)
    }

    @Test
    fun `a tuned sign has to be further past the usual to count`() {
        // Resting heart rate +4 and temperature +0.33 °C: two signs as they start.
        val last = night(today, 60.0, 51.0, 14.1, 0.33)
        assertEquals(1, sick(input(last)).size)
        // Temperature tuned to 1.2 times: +0.36 °C now, so it's one sign.
        val tuned = (1..3).fold(IllnessTuning()) { t, _ -> AlertRules.learn(t, listOf(IllnessSign.TEMPERATURE), IllnessFeedback.FELT_FINE) }
        assertTrue(sick(input(last, tuning = tuned)).isEmpty())
        // Back as it started.
        assertEquals(1, sick(input(last, tuning = IllnessTuning())).size)
    }

    @Test
    fun `for two weeks after a change to hormone therapy, one more sign, and a kind note`() {
        val note = "Your body's still adjusting to a recent change in your hormone therapy, so your usual may shift."
        assertEquals(note, AlertRules.HORMONE_NOTE)
        // A change three days ago: two signs aren't enough, three are, and it says why.
        assertTrue(sick(input(twoSigns, hormoneChangeAt = now - 3 * day)).isEmpty())
        val alert = sick(input(threeSigns, hormoneChangeAt = now - 3 * day)).single()
        assertTrue(alert.body, alert.body.endsWith(note))
        // With fewer alerts, all four.
        assertTrue(sick(input(threeSigns, IllnessSensitivity.FEWER, hormoneChangeAt = now - 3 * day)).isEmpty())
        assertEquals(1, sick(input(night(today, 60.0, 40.0, 15.6, 0.5), IllnessSensitivity.FEWER, hormoneChangeAt = now - 3 * day)).size)
        // 14 days on, it's as before, and so it is with a change still to come.
        assertEquals(1, sick(input(twoSigns, hormoneChangeAt = now - 14 * day)).size)
        assertFalse(sick(input(twoSigns, hormoneChangeAt = now - 14 * day)).single().body.contains("hormone"))
        assertEquals(1, sick(input(twoSigns, hormoneChangeAt = now + day)).size)
        assertTrue(input(twoSigns, hormoneChangeAt = now - 13 * day - 23 * hour).hormonesAdjusting)
    }

    @Test
    fun `the resting rise, after a change to hormone therapy, needs another sign too`() {
        val base = (30 downTo 3).map { k -> night(today.minusDays(k.toLong()), 55.0, 50.0, 14.0) }
        val up = (2 downTo 1).map { k -> night(today.minusDays(k.toLong()), 66.0, 50.0, 14.0) }
        fun rise(last: DayStats, changed: Long?) =
            AlertRules.detect(input(last, days = base + up + last, hormoneChangeAt = changed)).filter { it.kind == AlertKind.RESTING_HEART_RISE }
        val alone = night(today, 66.0, 50.0, 14.0)
        assertEquals(1, rise(alone, null).size)
        assertTrue(rise(alone, now - 2 * day).isEmpty())
        val withHrv = night(today, 66.0, 38.0, 14.0)
        assertTrue(rise(withHrv, now - 2 * day).single().body.endsWith(AlertRules.HORMONE_NOTE))
    }

    @Test
    fun `an alert kept before its signs were, still knows them from its readings`() {
        fun alert(kind: AlertKind, vararg labels: String) = HealthAlert(
            "a", kind, AlertLevel.WATCH, "", "", "", labels.map { AlertReading(it, "+1") }, start = 0, createdAt = 0,
        )
        assertEquals(listOf(IllnessSign.HRV, IllnessSign.BREATHING), AlertRules.signsOf(alert(AlertKind.GETTING_SICK, "HRV", "Breathing")))
        assertEquals(listOf(IllnessSign.RESTING_HEART_RATE), AlertRules.signsOf(alert(AlertKind.RESTING_HEART_RISE, "Usual")))
        assertTrue(AlertRules.signsOf(alert(AlertKind.HIGH_HEART_RATE, "Highest")).isEmpty())
        assertTrue(alert(AlertKind.GETTING_SICK).aboutIllness && alert(AlertKind.RESTING_HEART_RISE).aboutIllness)
        assertFalse(alert(AlertKind.LOW_OXYGEN).aboutIllness)
    }
}
