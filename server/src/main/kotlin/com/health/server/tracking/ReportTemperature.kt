package com.health.server.tracking

import com.health.api.Metric
import com.health.api.Point
import com.health.api.Profile
import com.health.api.TrendDay
import com.health.api.Units
import com.health.server.health.Records
import com.health.server.insights.ExtraRules
import com.health.server.insights.LikelyTemperatureService
import com.health.server.platform.ReportChart
import com.health.server.platform.ReportDates
import com.health.server.platform.ReportTable
import com.health.server.platform.Say
import com.health.server.platform.compact
import com.health.server.platform.points
import com.health.server.platform.tolerate
import com.health.server.util.Days
import java.time.LocalDate

/**
 * Temperature in the doctor's report (Vitals): the thermometer readings (typed in or from a
 * thermometer, in the person's own units), the ring's skin temperature as how far it was from the
 * person's usual (never presented as a body temperature), and, when the person has turned it on
 * and it's ready, the app's likely body temperature, labelled an estimate with its range.
 */
internal class ReportTemperature(
    val summary: List<String>,
    val table: ReportTable?,
    val charts: List<ReportChart>,
    val highlights: List<String>,
) {
    companion object {
        /** Readings this far apart or less (ms) are one spell, as the thermometer alerts count them. */
        private const val SPELL_GAP_MS = 24 * 3_600_000L

        /** A fever, as the thermometer alerts count it (NHS, CDC): 38 °C or more. */
        private const val FEVER_C = ExtraRules.THERMOMETER_FEVER_C

        private fun unit(units: Units) = if (units == Units.IMPERIAL) "°F" else "°C"
        private fun value(c: Double, units: Units) = if (units == Units.IMPERIAL) c * 1.8 + 32 else c
        private fun say(c: Double, units: Units) = "${Say.number(value(c, units))} ${unit(units)}"

        /** A change in the person's units ("+0.4 °C"): what skin temperature against usual is in. */
        private fun sayChange(c: Double, units: Units): String {
            val v = if (units == Units.IMPERIAL) c * 1.8 else c
            return (if (v >= 0.05) "+" else if (v <= -0.05) "-" else "") + Say.number(kotlin.math.abs(v)) + " " + unit(units)
        }

        suspend fun of(
            userId: String,
            profile: Profile,
            from: LocalDate,
            to: LocalDate,
            records: Records?,
            likely: LikelyTemperatureService?,
            trends: (suspend (String, LocalDate, LocalDate) -> List<TrendDay>)?,
        ): ReportTemperature? {
            if (records == null) return null
            val zone = Days(Days.zoneOf(profile.timezone))
            val dates = ReportDates(from, to, zone.zone)
            val units = profile.units
            val readings = records.samples(userId, zone.start(from), zone.end(to), listOf(Metric.BODY_TEMPERATURE)).filter { it.value in 30.0..45.0 }.sortedBy { it.start }
            val skin = trends?.let { t -> tolerate(emptyList()) { t(userId, from, to) } }.orEmpty()
                .mapNotNull { d -> d.temperatureDeviation?.let { LocalDate.parse(d.date) to it } }
            val estimate = likely?.let { l -> tolerate(null) { l.get(userId) } }
                ?.takeIf { it.show && it.ready && it.latest != null && zone.dateOf(it.latest!!.at) in from..to }
            if (readings.isEmpty() && skin.size < 3 && estimate == null) return null

            val summary = mutableListOf<String>()
            val highlights = mutableListOf<String>()
            val charts = mutableListOf<ReportChart>()
            var table: ReportTable? = null

            if (readings.isNotEmpty()) {
                val values = readings.map { it.value }
                summary += "Body temperature from a thermometer (typed in or sent by one): ${Say.plural(readings.size, "reading")}, from ${say(values.min(), units)} " +
                    "to ${say(values.max(), units)}, average ${say(values.average(), units)}."
                highlights += "Thermometer readings from ${say(values.min(), units)} to ${say(values.max(), units)} (${Say.plural(readings.size, "reading")})."
                val spells = spells(readings.filter { it.value >= FEVER_C }.map { it.start to it.value })
                if (spells.isNotEmpty()) {
                    val parts = spells.joinToString("; ") { s ->
                        val first = dates.day(s.first().first)
                        val last = dates.day(s.last().first)
                        (if (first == last) first else "$first to $last") + ", highest ${say(s.maxOf { it.second }, units)} (${Say.plural(s.size, "reading")})"
                    }
                    val line = "Fever (${say(FEVER_C, units)} or more): ${Say.plural(spells.size, "spell")}. $parts."
                    summary += line
                    highlights += "Thermometer reached ${say(FEVER_C, units)} or more in ${Say.plural(spells.size, "spell")}, highest ${say(spells.maxOf { s -> s.maxOf { it.second } }, units)}."
                }
                table = ReportTable(
                    "Thermometer readings", listOf("When", "Temperature", "From"),
                    readings.asReversed().take(200).map { r -> listOf(dates.dayTime(r.start), say(r.value, units), if (r.manual) "Typed in" else r.deviceName) },
                ).compact(keep = 2)
                if (readings.size >= 2) {
                    charts += ReportChart("Thermometer readings", unit(units), listOf("Body temperature" to readings.map { Point(it.start, value(it.value, units)) }))
                }
            }

            if (estimate != null) {
                val at = estimate.latest!!
                val spread = estimate.spread
                summary += "The app's likely body temperature (an estimate worked out from the ring's skin temperature and the person's own thermometer readings, not a measurement) " +
                    "was ${say(at.value, units)}" + (spread?.let { " (range ${say(at.value - it, units)} to ${say(at.value + it, units)})" } ?: "") + " on ${dates.day(at.at)}."
            }

            if (skin.size >= 3) {
                val deviations = skin.map { it.second }
                summary += "A ring's skin temperature isn't a body temperature. It is shown as how far each night was from the person's own usual: on average ${sayChange(deviations.average(), units)}, " +
                    "from ${sayChange(deviations.min(), units)} to ${sayChange(deviations.max(), units)} over ${Say.plural(skin.size, "night")}."
                charts += ReportChart(
                    "Ring skin temperature against the person's usual", "${unit(units)} from usual",
                    listOf("Skin temperature" to points(skin.map { (d, v) -> d to (if (units == Units.IMPERIAL) v * 1.8 else v) }, zone.zone)),
                )
            }
            return ReportTemperature(summary, table, charts, highlights)
        }

        /** Readings ([time] to value) a day apart or less, as spells. */
        private fun spells(readings: List<Pair<Long, Double>>): List<List<Pair<Long, Double>>> {
            val out = mutableListOf<MutableList<Pair<Long, Double>>>()
            readings.sortedBy { it.first }.forEach { r ->
                val last = out.lastOrNull()
                if (last != null && r.first - last.last().first <= SPELL_GAP_MS) last += r else out += mutableListOf(r)
            }
            return out
        }
    }
}
