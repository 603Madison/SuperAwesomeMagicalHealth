package com.health.server

import com.health.api.DayPart
import com.health.api.Metric
import com.health.server.health.StoredSample
import com.health.server.insights.LikelyTemperatureRules
import com.health.server.util.Days
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Likely body temperature's arithmetic: pairing, the offset, its parts of the day, readiness, outliers and devices. */
class LikelyTemperatureRulesTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val zone = Days(ZoneId.of("America/New_York"))
    private val first = LocalDate.of(2026, 11, 2)
    private var nextId = 1L

    private fun at(day: Int, h: Int, m: Int = 0) = zone.at(first.plusDays(day.toLong()), LocalTime.of(h, m))
    private fun skin(t: Long, value: Double, device: String = "ring") = StoredSample(nextId++, device, device, false, Metric.SKIN_TEMPERATURE, t, null, value)
    private fun body(t: Long, value: Double) = StoredSample(nextId++, "manual", "Entered by hand", true, Metric.BODY_TEMPERATURE, t, null, value)

    /** The ring's skin every half hour around [t] (from an hour before to an hour after). */
    private fun around(t: Long, value: Double, device: String = "ring") = (-2..2).map { skin(t + it * 30 * minute, value, device) }

    /** A thermometer reading of [b] at [t] with the ring reading [s] around it. */
    private fun reading(t: Long, b: Double, s: Double, device: String = "ring") = body(t, b) to around(t, s, device)

    private fun calibrate(readings: List<Pair<StoredSample, List<StoredSample>>>, device: String = "ring", workouts: List<LongRange> = emptyList()) =
        LikelyTemperatureRules.calibrate(LikelyTemperatureRules.pairs(readings.map { it.first }, readings.flatMap { it.second }, device, workouts, zone))

    @Test
    fun `the person's own offset, and the ring's reading plus it`() {
        // The owner's case: a ring at 95.5 °F (35.3 °C), a thermometer at 98.4 °F (36.9 °C).
        val c = calibrate((0..4).map { reading(at(it, 9), 36.9, 35.3) })
        assertTrue(c.ready)
        assertEquals(1.6, c.offset!!, 1e-9)
        assertEquals(36.9, LikelyTemperatureRules.estimate(c, 35.3, at(6, 11), zone)!!, 1e-9)
        assertEquals(37.2, LikelyTemperatureRules.estimate(c, 35.6, at(6, 11), zone)!!, 1e-9)
        assertEquals(5, c.used.size)
        assertEquals(5, c.days)
        // Readings that agree exactly still say it's an estimate: never under ±0.2 °C.
        assertEquals(LikelyTemperatureRules.MIN_SPREAD, c.spread!!, 1e-9)
        assertEquals(listOf(1.6), c.offsets().map { it.offset })
        assertNull(c.offsets().single().part)
    }

    @Test
    fun `ready with five readings on three days, and how many more until then`() {
        assertEquals(LikelyTemperatureRules.MIN_PAIRS, calibrate(emptyList()).needed)
        assertFalse(calibrate(emptyList()).ready)
        // Two readings on two days: three more.
        assertEquals(3, calibrate(listOf(reading(at(0, 9), 36.8, 34.5), reading(at(1, 9), 36.8, 34.5))).needed)
        // Four on three days: one more.
        val four = (0..2).map { reading(at(it, 9), 36.8, 34.5) } + reading(at(2, 18), 36.8, 34.5)
        assertEquals(1, calibrate(four).needed)
        assertFalse(calibrate(four).ready)
        // Five, but on two days: one more, on another day.
        val twoDays = listOf(9, 12, 18).map { reading(at(0, it), 36.8, 34.5) } + listOf(9, 12).map { reading(at(1, it), 36.8, 34.5) }
        val c = calibrate(twoDays)
        assertEquals(5, c.used.size)
        assertEquals(2, c.days)
        assertFalse(c.ready)
        assertEquals(1, c.needed)
        assertTrue(calibrate(twoDays + reading(at(2, 9), 36.8, 34.5)).ready)
        assertEquals(0, calibrate(twoDays + reading(at(2, 9), 36.8, 34.5)).needed)
    }

    @Test
    fun `the night and the day each have their own offset where readings at both show it`() {
        // At night the skin runs warmer: 1.2 °C below the body; by day 2.6 °C.
        val nights = (0..2).map { reading(at(it, 6, 30), 36.6, 35.4) }
        val days = (0..2).map { reading(at(it, 14), 37.0, 34.4) }
        val c = calibrate(nights + days)
        assertTrue(c.ready)
        assertEquals(1.2, c.parts.getValue(DayPart.NIGHT), 1e-9)
        assertEquals(2.6, c.parts.getValue(DayPart.DAY), 1e-9)
        assertEquals(36.4, LikelyTemperatureRules.estimate(c, 35.2, at(5, 3), zone)!!, 1e-9)
        assertEquals(36.6, LikelyTemperatureRules.estimate(c, 34.0, at(5, 15), zone)!!, 1e-9)
        assertEquals(listOf(DayPart.NIGHT to 3, DayPart.DAY to 3), c.offsets().map { it.part to it.pairs })
        // Against its own part, each reading fits: the spread stays at its least.
        assertEquals(LikelyTemperatureRules.MIN_SPREAD, c.spread!!, 1e-9)
        // Only two at night: too few for their own, and odd against the day's, so left out; the day's offset for both.
        val one = calibrate(nights.take(2) + days + reading(at(3, 14), 37.0, 34.4))
        assertTrue(one.parts.isEmpty())
        assertEquals(2, one.dropped)
        assertEquals(2.6, one.offset!!, 1e-9)
        assertEquals(one.offset, one.offsetAt(DayPart.NIGHT))
        // The night: 10 pm to 8 am by the person's own clock.
        assertEquals(DayPart.NIGHT, LikelyTemperatureRules.part(at(0, 22), zone))
        assertEquals(DayPart.NIGHT, LikelyTemperatureRules.part(at(0, 7, 59), zone))
        assertEquals(DayPart.DAY, LikelyTemperatureRules.part(at(0, 8), zone))
    }

    @Test
    fun `an odd pair is left out, and the spread shows how readings vary`() {
        val usual = listOf(2.4, 2.5, 2.5, 2.6, 2.5, 2.7).mapIndexed { i, o -> reading(at(i, 9), 36.8, 36.8 - o) }
        // A ring half off the finger: the skin far cooler than usual.
        val odd = reading(at(6, 9), 36.8, 31.0)
        val c = calibrate(usual + odd)
        assertEquals(1, c.dropped)
        assertEquals(6, c.used.size)
        assertEquals(2.5, c.offset!!, 1e-9)
        // Readings that vary more give a wider ± (1.4826 × the median distance from the offset).
        val loose = listOf(2.0, 2.5, 3.0, 2.2, 2.8, 2.5).mapIndexed { i, o -> reading(at(i, 9), 36.8, 36.8 - o) }
        val wide = calibrate(loose)
        assertEquals(0, wide.dropped)
        assertEquals(0.4, wide.spread!!, 1e-9)
    }

    @Test
    fun `a fever or a chill never bends the offset`() {
        assertFalse(LikelyTemperatureRules.usable(38.0))
        assertFalse(LikelyTemperatureRules.usable(38.6))
        assertFalse(LikelyTemperatureRules.usable(35.0))
        assertTrue(LikelyTemperatureRules.usable(37.9))
        assertTrue(LikelyTemperatureRules.usable(35.1))
        val fine = (0..4).map { reading(at(it, 9), 36.8, 34.3) }
        val fever = (5..7).map { reading(at(it, 9), 38.9, 35.0) }
        val c = calibrate(fine + fever)
        assertEquals(5, c.used.size)
        assertEquals(2.5, c.offset!!, 1e-9)
    }

    @Test
    fun `only the ring's readings close by, outside workouts, from the one device`() {
        val t = at(0, 9)
        // The nearest three of the ring's readings within 40 minutes: their median.
        val near = listOf(skin(t - 35 * minute, 34.0), skin(t + 5 * minute, 34.4), skin(t + 20 * minute, 34.6), skin(t - 39 * minute, 33.0))
        val pair = LikelyTemperatureRules.pairs(listOf(body(t, 36.9)), near, "ring", emptyList(), zone).single()
        assertEquals(34.4, pair.skin, 1e-9)
        assertEquals(2.5, pair.offset, 1e-9)
        // Nothing within 40 minutes: no pair.
        assertTrue(LikelyTemperatureRules.pairs(listOf(body(t, 36.9)), listOf(skin(t + 45 * minute, 34.4)), "ring", emptyList(), zone).isEmpty())
        // During a workout, or the hour after it: neither reading counts.
        val workout = listOf((t - 2 * hour)..(t - 30 * minute))
        assertTrue(LikelyTemperatureRules.pairs(listOf(body(t, 36.9)), near, "ring", workout, zone).isEmpty())
        // Another device's skin isn't this one's.
        assertTrue(LikelyTemperatureRules.pairs(listOf(body(t, 36.9)), near, "new-ring", emptyList(), zone).isEmpty())
        val readings = (0..4).map { reading(at(it, 9), 36.9, 34.4) } + (0..1).map { reading(at(it, 15), 36.9, 33.4, "new-ring") }
        assertTrue(calibrate(readings, "ring").ready)
        val fresh = calibrate(readings, "new-ring")
        assertFalse(fresh.ready)
        assertEquals(3, fresh.needed)
        assertEquals(3.5, fresh.offset!!, 1e-9)
    }

    @Test
    fun `the newest readings make it, and the line through the window`() {
        // Last winter's readings (an offset of 3) give way to the newest forty (2.5).
        val old = (0 until 20).map { reading(at(it, 12), 36.8, 33.8) }
        val new = (20 until 60).map { reading(at(it, 12), 36.8, 34.3) }
        val c = calibrate(old + new)
        assertEquals(LikelyTemperatureRules.MAX_PAIRS, c.used.size)
        assertEquals(2.5, c.offset!!, 1e-9)
        // The window's skin, as likely body temperature; a workout's readings left out.
        val window = (0..5).map { skin(at(61, 12) + it * 30 * minute, 34.0 + it * 0.1) }
        val line = LikelyTemperatureRules.line(c, window, "ring", listOf(at(61, 13)..at(61, 13) + 10 * minute), zone)
        assertEquals(listOf(36.5, 36.6, 37.0), line.map { it.value })
        assertEquals("ring", LikelyTemperatureRules.latestDevice(window + skin(at(60, 0), 34.0, "other")))
    }
}
