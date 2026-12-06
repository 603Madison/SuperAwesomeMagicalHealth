package com.health.server.platform

import com.health.api.TrendDay
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.sqrt

/*
 * What the report's sections share: how dates are written, tables without empty columns, weekly
 * tables that start where the data does, and the small sums behind the first page's highlights.
 */

/**
 * How a report writes a date in a table: "10 Sept", or "10 Sept 2026" when the period crosses into
 * another year, so one table never mixes the two ways and a date is never ambiguous.
 */
class ReportDates(from: LocalDate, to: LocalDate, private val zone: ZoneId) {
    private val withYear = from.year != to.year

    fun day(date: LocalDate): String = if (withYear) Say.date(date) else Say.shortDate(date)

    /** A day kept as "2026-09-10" (or an ISO date and time: the day part); what can't be read is left as it was. */
    fun day(iso: String?): String {
        if (iso.isNullOrBlank()) return ""
        return runCatching { day(LocalDate.parse(iso.trim().take(10))) }.getOrDefault(iso)
    }

    fun day(ms: Long): String = day(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate())

    /** With the year always: for a date that isn't tied to the period (a milestone, a dose change from before it). */
    fun full(iso: String?): String {
        if (iso.isNullOrBlank()) return ""
        return runCatching { Say.date(LocalDate.parse(iso.trim().take(10))) }.getOrDefault(iso)
    }

    fun full(ms: Long): String = Say.date(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate())

    /** "10 Sept 14:30". */
    fun dayTime(ms: Long): String = "${day(ms)} ${Say.time(ms, zone)}"

    companion object {
        fun of(timezone: String, from: LocalDate, to: LocalDate) = ReportDates(from, to, com.health.server.util.Days.zoneOf(timezone))
    }
}

private fun blank(cell: String) = cell.isBlank() || cell.trim() == "–" || cell.trim() == "-"

/** The table without the columns where every cell is empty or "–" (the first [keep] columns always stay). */
fun ReportTable.compact(keep: Int = 1): ReportTable {
    if (rows.isEmpty()) return this
    val kept = header.indices.filter { c -> c < keep || rows.any { r -> !blank(r.getOrElse(c) { "" }) } }
    if (kept.size == header.size) return this
    return copy(header = kept.map { header[it] }, rows = rows.map { r -> kept.map { r.getOrElse(it) { "" } } })
}

/** The first day in [rows] (oldest first) that [has] something, or null. */
internal fun firstDayWith(rows: List<TrendDay>, has: (TrendDay) -> Boolean): LocalDate? = rows.firstOrNull(has)?.let { LocalDate.parse(it.date) }

/** "Recorded from 16 Nov 2026." where the data began after the period did; null when it was there from the start. */
internal fun recordedFrom(first: LocalDate?, periodStart: LocalDate): String? =
    first?.takeIf { it.isAfter(periodStart) }?.let { "Recorded from ${Say.date(it)}." }

/**
 * Weekly averages as table rows: the week's Monday, then each value. From the first day that [has]
 * data (not the first day of the period), so a table never opens with weeks of "–".
 */
internal fun weeklyFrom(rows: List<TrendDay>, dates: ReportDates, has: (TrendDay) -> Boolean, vararg columns: (List<TrendDay>) -> String): List<List<String>> {
    val first = firstDayWith(rows, has) ?: return emptyList()
    return rows.filter { !LocalDate.parse(it.date).isBefore(first) }
        .groupBy { LocalDate.parse(it.date).with(DayOfWeek.MONDAY) }.toSortedMap()
        .map { (monday, week) -> listOf(dates.day(monday)) + columns.map { it(week) } }
}

/** The standard deviation of [values], or null with fewer than two. */
internal fun deviation(values: List<Double>): Double? {
    if (values.size < 2) return null
    val mean = values.average()
    return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
}

/** "+4", "-12m", or "no change": a signed change in [say]'s words, where it would otherwise round to nothing. */
internal fun signed(delta: Double, say: (Double) -> String): String {
    val magnitude = say(abs(delta))
    if (magnitude == say(0.0)) return "no change"
    return (if (delta > 0) "+" else "-") + magnitude
}

internal fun List<Double?>.mean(): Double? = filterNotNull().takeIf { it.isNotEmpty() }?.average()

/** At most this many heads-ups are listed in the Overview; the caption under them says what they are. */
internal const val ALERT_ROWS = 15
internal const val ALERTS_CAPTION = "Heads-ups the app gave from the person's readings; they are not diagnoses."

/**
 * Which health alerts the report lists. Each is the app's own plain wording (a title that never
 * names a diagnosis), so none is left out today; a new kind has to be decided here.
 */
internal object ReportAlerts {
    fun shown(kind: com.health.api.AlertKind): Boolean = when (kind) {
        com.health.api.AlertKind.HIGH_HEART_RATE, com.health.api.AlertKind.LOW_HEART_RATE, com.health.api.AlertKind.IRREGULAR_RHYTHM,
        com.health.api.AlertKind.LOW_OXYGEN, com.health.api.AlertKind.OXYGEN_DIPS, com.health.api.AlertKind.GETTING_SICK,
        com.health.api.AlertKind.RESTING_HEART_RISE, com.health.api.AlertKind.POSSIBLE_FEVER, com.health.api.AlertKind.INFECTION_SIGNS,
        com.health.api.AlertKind.FAST_BREATHING, com.health.api.AlertKind.HIGH_BLOOD_PRESSURE, com.health.api.AlertKind.LOW_BLOOD_PRESSURE,
        com.health.api.AlertKind.LOW_GLUCOSE, com.health.api.AlertKind.HIGH_GLUCOSE, com.health.api.AlertKind.WEIGHT_GAIN,
        com.health.api.AlertKind.LOW_TEMPERATURE, com.health.api.AlertKind.IRREGULAR_PULSE,
        -> true
    }
}

/** What [block] gives, or [fallback] where it fails: a report's extra never costs it the section (a locked key and a cancelled call still stop it). */
internal suspend fun <T> tolerate(fallback: T, block: suspend () -> T): T = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: com.health.server.keys.KeyLocked) {
    throw e
} catch (e: Exception) {
    fallback
}

/** "1 night", "20 nights". */
internal fun counted(n: Int, one: String, many: String = one + "s") = Say.plural(n, one, many)
