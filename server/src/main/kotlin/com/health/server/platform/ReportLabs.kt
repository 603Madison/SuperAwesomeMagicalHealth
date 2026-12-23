package com.health.server.platform

import com.health.api.LabResult
import com.health.api.LabTarget
import com.health.api.Module
import com.health.api.Point
import com.health.api.ReportSectionKey
import com.health.server.care.SharedView
import com.health.server.modules.fromRecord
import com.health.server.util.Days
import java.time.LocalDate

/**
 * Lab results in the doctor's report: each result once, in one place. Results typed in and ones
 * from a connected medical record are both here (the report is the person's own download, as the
 * Labs page is). The hormone ones (the person's own targets, or the usual hormone tests) are
 * Hormone therapy's; the rest are Medications'. Where one of those two isn't on, the other
 * shows all of them.
 */
internal object ReportLabs {
    /** The period's results, oldest first, with a result entered by hand that a record also has (same test, day and value) counted once. */
    fun inPeriod(labs: List<LabResult>, zone: Days, from: LocalDate, to: LocalDate): List<LabResult> {
        val mine = labs.filter { zone.dateOf(it.at) in from..to }.sortedBy { it.at }
        val out = mutableListOf<LabResult>()
        for (lab in mine) {
            val same = out.indexOfFirst { o -> same(o, lab, zone) }
            when {
                same < 0 -> out += lab
                // The record's copy carries the reference range and where it came from: it stays.
                lab.fromRecord && !out[same].fromRecord -> out[same] = lab
            }
        }
        return out
    }

    private fun same(a: LabResult, b: LabResult, zone: Days) =
        a.name.trim().equals(b.name.trim(), ignoreCase = true) && zone.dateOf(a.at) == zone.dateOf(b.at) && kotlin.math.abs(a.value - b.value) < 1e-9

    /** A hormone test: one the person set a target for, or a common hormone test (as a share of Hormone therapy alone shows). */
    fun isHormone(lab: LabResult, targets: List<LabTarget>): Boolean = SharedView.showsLab(lab.name, setOf(Module.HORMONES), targets.map { it.name })

    /** Which results this person's Medications section and Hormone therapy section each show. */
    class Split(val medications: List<LabResult>, val hormones: List<LabResult>)

    /**
     * The sections a report being made has: so a result goes in whichever of Medications and
     * Hormone therapy is in it (only Medications picked: the hormone results go there too).
     */
    class Asked(val keys: Set<ReportSectionKey>) : kotlin.coroutines.AbstractCoroutineContextElement(Asked) {
        companion object : kotlin.coroutines.CoroutineContext.Key<Asked>
    }

    /** [split] for the report being made: a section that isn't in it counts as off. */
    suspend fun splitForReport(labs: List<LabResult>, targets: List<LabTarget>, modules: Set<Module>): Split {
        val asked = kotlin.coroutines.coroutineContext[Asked]?.keys
        val shown = if (asked == null) modules else modules.filter { m ->
            when (m) {
                Module.MEDICATIONS -> ReportSectionKey.MEDICATIONS in asked
                Module.HORMONES -> ReportSectionKey.entries.any { it.module == Module.HORMONES && it in asked }
                else -> true
            }
        }.toSet()
        return split(labs, targets, shown)
    }

    fun split(labs: List<LabResult>, targets: List<LabTarget>, modules: Set<Module>): Split {
        val hormone = labs.filter { isHormone(it, targets) }
        val other = labs - hormone.toSet()
        val medsOn = Module.MEDICATIONS in modules
        val hormonesOn = Module.HORMONES in modules
        return Split(
            medications = if (hormonesOn) other else labs,
            hormones = if (medsOn) hormone else hormone + other,
        )
    }

    /** One test in the period: its latest result and the ones before it. */
    class Test(val name: String, val unit: String, val results: List<LabResult>, val target: LabTarget?) {
        val latest: LabResult get() = results.last()
        val earlier: List<LabResult> get() = results.dropLast(1)

        /** The range that applies: the lab's own, else the person's target for the test. */
        fun range(): Pair<Double?, Double?> = latest.let { l ->
            if (l.low != null || l.high != null) l.low to l.high else target?.let { it.low to it.high } ?: (null to null)
        }

        /** "High" or "Low" where the range is known and the result sits outside it; otherwise empty. */
        fun flag(): String {
            val (low, high) = range()
            return when {
                low != null && latest.value < low -> "Low"
                high != null && latest.value > high -> "High"
                else -> ""
            }
        }
    }

    fun tests(labs: List<LabResult>, targets: List<LabTarget>): List<Test> =
        labs.groupBy { it.name.trim().lowercase() to it.unit.trim().lowercase() }.map { (_, list) ->
            val sorted = list.sortedBy { it.at }
            val name = sorted.last().name.trim()
            Test(name, sorted.last().unit.trim(), sorted, targets.firstOrNull { it.name.trim().equals(name, ignoreCase = true) })
        }.sortedWith(compareByDescending<Test> { it.latest.at }.thenBy { it.name.lowercase() })

    fun number(v: Double): String = Csv.num(v, 2)

    fun rangeText(low: Double?, high: Double?): String = when {
        low != null && high != null -> "${number(low)}–${number(high)}"
        low != null -> "above ${number(low)}"
        high != null -> "below ${number(high)}"
        else -> ""
    }

    fun table(title: String, tests: List<Test>, dates: ReportDates): ReportTable = ReportTable(
        title, listOf("Date", "Test", "Result", "Range", "Flag", "Previously", "From"),
        tests.map { t ->
            val (low, high) = t.range()
            listOf(
                dates.day(t.latest.at), t.name, "${number(t.latest.value)} ${t.unit}".trim(), rangeText(low, high), t.flag(),
                t.earlier.asReversed().take(3).joinToString(", ") { "${number(it.value)} (${dates.day(it.at)})" },
                t.latest.source.orEmpty(),
            )
        },
    ).compact(keep = 4)

    /** A small chart for each test with several results in the period, with its range as the band (most recent tests first). */
    fun charts(tests: List<Test>, limit: Int): List<ReportChart> =
        tests.filter { it.results.size >= 2 }.take(limit).map { t ->
            val (low, high) = t.range()
            ReportChart(t.name, t.unit, listOf(t.name to t.results.map { Point(it.at, it.value) }), if (low != null && high != null) low..high else null)
        }

    /** "Estradiol 420 pmol/L (High)": what a first look needs. */
    fun brief(t: Test): String = "${t.name} ${number(t.latest.value)} ${t.unit}".trim() + t.flag().takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
}
