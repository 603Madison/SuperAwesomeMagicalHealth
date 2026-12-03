package com.health.app.ui.body

import com.health.api.LikelyTemperature
import com.health.api.Metric
import com.health.api.RecentPoint
import com.health.api.Units
import com.health.app.ui.recent.Recent
import com.health.app.ui.recent.RecentFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Likely body temperature on the phone: when it shows, what it says in °C and °F, always as an estimate, and its dashed line. */
class LikelyLogicTest {
    init {
        Locale.setDefault(Locale.US)
    }

    private val f = RecentFixtures

    companion object {
        /**
         * Ready and on: six readings, ±0.2 °C, the ring's 35.3 °C (95.5 °F) as a likely 36.7 °C (98.1 °F).
         * Given the ring's [skin], its latest is the ring's reading and the estimate is that plus [offset],
         * matching the chart's last points.
         */
        fun ready(skin: List<RecentPoint> = emptyList(), offset: Double = 1.4): LikelyTemperature {
            fun likely(p: RecentPoint) = RecentPoint(p.at, ((p.value + offset) * 10).let(Math::round) / 10.0)
            val last = skin.lastOrNull()
            return LikelyTemperature(
                show = true, ready = true, deviceId = RecentFixtures.RING, device = "COLMI R02_C301", used = 6, days = 5, spread = 0.2,
                latest = last?.let(::likely) ?: RecentPoint(RecentFixtures.now - 600_000L, 36.7),
                skin = last ?: RecentPoint(RecentFixtures.now - 600_000L, 35.3),
                points = skin.map(::likely),
            )
        }

        /** As [ready], with the offset that puts the ring's latest [skin] at a likely 36.7 °C (98.1 °F). */
        fun readyAt98(skin: List<RecentPoint>) = ready(skin, offset = 36.7 - skin.last().value)

        /** Two readings on two days: three more to go. */
        val pending = LikelyTemperature(deviceId = RecentFixtures.RING, device = "COLMI R02_C301", used = 2, days = 2, needed = 3)
    }

    @Test
    fun `shown once ready and on, offered once ready, until then how many more`() {
        assertEquals(Likely.State.SHOWN, Likely.state(ready()))
        assertEquals(Likely.State.OFFERED, Likely.state(ready().copy(show = false)))
        assertEquals(Likely.State.PENDING, Likely.state(pending))
        assertEquals(Likely.State.NONE, Likely.state(null))
        assertEquals(Likely.State.NONE, Likely.state(pending.copy(deviceId = null)))
        assertEquals(Likely.State.NONE, Likely.state(ready().copy(latest = null)))
        // Viewing a share: only what the person shows.
        assertEquals(Likely.State.SHOWN, Likely.state(ready(), readOnly = true))
        assertEquals(Likely.State.NONE, Likely.state(ready().copy(show = false), readOnly = true))
        assertEquals(Likely.State.NONE, Likely.state(pending, readOnly = true))
    }

    @Test
    fun `in the person's units, said as an estimate`() {
        assertEquals("Likely body temperature: 98.1 °F", Likely.line(ready(), Units.IMPERIAL))
        assertEquals("Likely body temperature: 36.7 °C", Likely.line(ready(), Units.METRIC))
        assertEquals("Estimated from your ring, using 6 of your thermometer readings (±0.4 °F).", Likely.used(ready(), Units.IMPERIAL))
        assertEquals("Estimated from your ring, using 6 of your thermometer readings (±0.2 °C).", Likely.used(ready(), Units.METRIC))
        assertEquals(
            "Estimated from your ring, using 6 of your thermometer readings (±0.2 °C), with COLMI R02_C301's adjustment.",
            Likely.used(ready().copy(keptFrom = "COLMI R02_C301"), Units.METRIC),
        )
        assertEquals("±0.5 °F", Likely.spread(0.3, Units.IMPERIAL))
    }

    @Test
    fun `before it's ready, a quiet line, and a new ring's offer`() {
        assertEquals("Take 3 more thermometer readings, on different days, to see your likely body temperature.", Likely.needed(pending))
        assertEquals("Take 1 more thermometer reading, on a different day, to see your likely body temperature.", Likely.needed(pending.copy(needed = 1)))
        assertEquals("A new ring starts over. You can keep COLMI R02's adjustment for it instead.", Likely.keep(pending.copy(previous = "COLMI R02")))
        assertNull(Likely.keep(pending))
        assertNull(Likely.keep(ready().copy(previous = "COLMI R02")))
    }

    @Test
    fun `the 24 hours' chart, the ring's skin and, dashed, the estimate`() {
        val readings = f.all.copy(series = f.all.series + f.series(Metric.SKIN_TEMPERATURE, f.skin))
        val state = BodyDetailState(BodySpan.DAY, readings = readings, likely = ready(f.skin), loading = false)
        val ctx = BodyDetail.Ctx(Units.IMPERIAL, f.zone, f.today)
        val chart = BodyDetail.page(Recent.TEMPERATURE, state, ctx).chart!!
        assertEquals(listOf("Skin", "Likely body temperature (an estimate)"), chart.names)
        assertEquals(2, chart.lines.size)
        // The second is the estimate: drawn dashed, without dots.
        assertEquals(setOf(1), chart.estimates)
        // In °F, 1.4 °C (2.5 °F) above the skin's.
        assertEquals(Recent.temperature(f.skin.first().value + 1.4, Units.IMPERIAL), chart.lines[1].first().v, 0.06)
        assertTrue(chart.description.contains("Dashed: likely body temperature, an estimate"))
        // The fixture agrees with itself: the chart's last estimate is the one said above it, from the ring's latest.
        val at98 = readyAt98(f.skin)
        assertEquals(f.skin.last(), at98.skin)
        assertEquals("Likely body temperature: 98.1 °F", Likely.line(at98, Units.IMPERIAL))
        assertEquals(98.1, Likely.points(at98, Units.IMPERIAL).last().v, 0.06)
        assertEquals(emptySet<Int>(), BodyDetail.page(Recent.TEMPERATURE, state.copy(likely = pending), ctx).chart!!.estimates)
        // Off, or not ready: the ring's alone.
        assertEquals(1, BodyDetail.page(Recent.TEMPERATURE, state.copy(likely = ready(f.skin).copy(show = false)), ctx).chart!!.lines.size)
        assertEquals(1, BodyDetail.page(Recent.TEMPERATURE, state.copy(likely = pending), ctx).chart!!.lines.size)
        // Its section comes after the latest, on temperature's page only.
        assertEquals(listOf("headline", "likely", "chart", "stats", "list"), BodyDetail.sections(Recent.TEMPERATURE).map { it.id })
        assertEquals(BodyDetail.SECTIONS, BodyDetail.sections(Recent.HRV))
    }
}
