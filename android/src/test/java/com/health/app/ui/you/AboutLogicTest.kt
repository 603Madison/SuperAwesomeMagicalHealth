package com.health.app.ui.you

import com.health.api.DataDestination
import com.health.api.DataMap
import com.health.api.DataPath
import com.health.api.DataPathState
import com.health.api.Metric
import com.health.api.RecentPoint
import com.health.api.RecentReadings
import com.health.api.RecentSeries
import com.health.app.ui.modules.FeatureScreens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/** You › About: seven taps on the version, the heart's beat and line, the credits (as web/test/about.test.ts). */
class AboutLogicTest {
    private fun tapAt(times: List<Long>): List<AboutText.Tapped> {
        var taps = AboutText.Taps()
        return times.map { t -> AboutText.tap(taps, t).also { taps = it.taps } }
    }

    @Test
    fun sevenQuickTapsOpenTheHeartCountingDownFromTheFourth() {
        val out = tapAt(listOf(1000L, 1300, 1600, 1900, 2200, 2500, 2800))
        assertEquals(listOf(null, null, null, "3 more…", "2 more…", "1 more…", null), out.map { it.hint })
        assertEquals(listOf(false, false, false, false, false, false, true), out.map { it.open })
        assertEquals(7, AboutText.TAPS_TO_OPEN)
    }

    @Test
    fun afterItOpensTheCountStartsAgain() {
        val out = tapAt((0L..7L).map { it * 100 })
        assertTrue(out[6].open)
        assertEquals(AboutText.Taps(), out[6].taps)
        assertFalse(out[7].open)
        assertEquals(1, out[7].taps.count)
        assertNull(out[7].hint)
    }

    @Test
    fun aLongPauseStartsTheCountAgain() {
        val out = tapAt(listOf(0L, 200, 400, 600, 600 + AboutText.TAP_GAP_MS + 1, 5000, 5200))
        assertEquals("3 more…", out[3].hint)
        assertEquals(1, out[4].taps.count)
        assertNull(out[4].hint)
        assertTrue(out.none { it.open })
        assertEquals(2, tapAt(listOf(0L, AboutText.TAP_GAP_MS))[1].taps.count)
    }

    @Test
    fun aBeatLastsAMinuteOverTheHeartRate() {
        assertEquals(1000, AboutText.beatInterval(60.0))
        assertEquals(500, AboutText.beatInterval(120.0))
        assertEquals(857, AboutText.beatInterval(70.0))
        assertEquals((60_000.0 / 64).roundToInt(), AboutText.beatInterval(64.4))
    }

    @Test
    fun withoutAUsableReadingARestingHeartsBeat() {
        listOf(null, 0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY).forEach {
            assertEquals("$it", (60_000.0 / AboutText.RESTING_BPM).roundToInt(), AboutText.beatInterval(it))
        }
    }

    @Test
    fun aHeartRateOutOfReachIsKeptWithinReason() {
        assertEquals((60_000.0 / AboutText.MIN_BPM).roundToInt(), AboutText.beatInterval(5.0))
        assertEquals((60_000.0 / AboutText.MAX_BPM).roundToInt(), AboutText.beatInterval(400.0))
    }

    private val now = 1_796_400_000_000L

    private fun readings(vararg series: RecentSeries) = RecentReadings(now - 86_400_000, now, series = series.toList())

    @Test
    fun theLatestHeartRateIsTheSeriesLatestReading() {
        val r = readings(
            RecentSeries(Metric.SPO2, listOf(RecentPoint(now - 60_000, 97.0)), latest = RecentPoint(now - 60_000, 97.0)),
            RecentSeries(Metric.HEART_RATE, listOf(RecentPoint(now - 600_000, 70.0), RecentPoint(now - 120_000, 63.6)), latest = RecentPoint(now - 120_000, 63.6)),
        )
        assertEquals(AboutText.Heart(64, now - 120_000), AboutText.latestHeart(r))
        assertEquals(AboutText.Heart(81, now - 60_000), AboutText.latestHeart(readings(RecentSeries(Metric.HEART_RATE, listOf(RecentPoint(now - 60_000, 81.0))))))
    }

    @Test
    fun noHeartRateNoLatest() {
        assertNull(AboutText.latestHeart(null))
        assertNull(AboutText.latestHeart(readings()))
        assertNull(AboutText.latestHeart(readings(RecentSeries(Metric.HEART_RATE))))
        assertNull(AboutText.latestHeart(readings(RecentSeries(null, listOf(RecentPoint(now, 70.0))))))
        assertNull(AboutText.latestHeart(readings(RecentSeries(Metric.HEART_RATE, listOf(RecentPoint(now, 0.0))))))
    }

    @Test
    fun theHeartsLineSaysWhatsTrue() {
        assertEquals("Your heart's at 64 bpm right now", AboutText.heartLine(AboutText.Heart(64, now - 5 * 60_000), now))
        assertEquals("Your heart was at 64 bpm, 40 min ago", AboutText.heartLine(AboutText.Heart(64, now - 40 * 60_000), now))
        assertEquals("Your heart was at 58 bpm, 5 h ago", AboutText.heartLine(AboutText.Heart(58, now - 5 * 3_600_000), now))
        assertEquals("A resting heart, about 70 bpm", AboutText.heartLine(null, now))
    }

    @Test
    fun openFoodFactsIsCreditedOnlyWhereItsOn() {
        fun map(state: DataPathState) = DataMap(listOf(DataDestination(DataPath.FOOD_DATABASE, "Open Food Facts", "", what = "", whenSent = "", state = state)), "")
        fun ids(m: DataMap?) = AboutText.credits(m).map { it.id }
        assertEquals(listOf("lexend", "kokoro", "usda", "nws"), ids(null))
        assertEquals(listOf("lexend", "kokoro", "usda", "nws", "off"), ids(map(DataPathState.ON)))
        assertEquals(listOf("lexend", "kokoro", "usda", "nws"), ids(map(DataPathState.PAUSED)))
        assertTrue(AboutText.credits(map(DataPathState.ON)).all { it.url.startsWith("https://") })
    }

    @Test
    fun theVersionNamesTheServerWhereItDiffers() {
        assertEquals("Version 0.19.1", AboutText.versionLine("0.19.1", null))
        assertEquals("Version 0.19.1", AboutText.versionLine("0.19.1", "0.19.1"))
        assertEquals("Version 0.19.1 · server 0.19.0", AboutText.versionLine("0.19.1", "0.19.0"))
    }

    @Test
    fun theSectionsAndKeyStayAsSaved() {
        assertEquals(listOf("links", "credits"), AboutText.SECTIONS.map { it.id })
        assertEquals("android.about", FeatureScreens.ABOUT)
        assertTrue(FeatureScreens.ABOUT in FeatureScreens.ALL)
    }
}
