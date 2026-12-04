package com.health.server.ai

import com.health.api.Module
import com.health.api.TrendDay
import com.health.api.Units
import java.security.MessageDigest
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The short summary of a person's own data that the assistant reads to notice things: each number
 * the app already works out (scores, readings, what was logged) as the latest, the last week's
 * average, their usual over the three weeks before, and the change, for only the features the person
 * lets the assistant see. Never medical records, claims or photos (they aren't in a day's numbers);
 * health alerts only by name and date, so the model knows not to go over them. Pure: tested without
 * a server. Every number in the summary is one an insight may quote ([InsightCheck]).
 */
object InsightDigest {
    /** Days read: the last week, and the three weeks before it as the person's usual. */
    const val DAYS = 28
    const val RECENT = 7

    data class Input(
        val today: LocalDate,
        /** Oldest first, already limited to [modules] (SharedView.limit). */
        val days: List<TrendDay>,
        val modules: Set<Module>,
        val units: Units = Units.METRIC,
        /** Health alerts of the last fortnight, as "Possible fever (2026-12-01)": names and dates only. */
        val alerts: List<String> = emptyList(),
        /** What the data checks found, by title. */
        val dataNotes: List<String> = emptyList(),
        /** Titles noticed lately, not to say again. */
        val earlier: List<String> = emptyList(),
    )

    /** The summary, and which features it carries numbers for. */
    data class Digest(val text: String, val modules: Set<Module>, val lines: Int) {
        /** Changes when anything in it does: a new run only when there's something new to read. */
        val hash: String get() = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
        val empty: Boolean get() = lines == 0
    }

    /** One number of a day, how it reads, and which feature it belongs to. */
    private class Measure(val label: String, val unit: String, val module: Module, val decimals: Int, val value: (TrendDay) -> Double?)

    private fun measures(units: Units): List<Measure> {
        val lb = units == Units.IMPERIAL
        return listOf(
            Measure("Readiness score", "/100", Module.SLEEP, 0) { it.readiness?.toDouble() },
            Measure("Sleep score", "/100", Module.SLEEP, 0) { it.sleepScore?.toDouble() },
            Measure("Sleep", "hours", Module.SLEEP, 1) { d -> d.sleepMinutes?.let { it / 60.0 } },
            Measure("Deep sleep", "minutes", Module.SLEEP, 0) { it.deepMinutes?.toDouble() },
            Measure("REM sleep", "minutes", Module.SLEEP, 0) { it.remMinutes?.toDouble() },
            Measure("Resting heart rate", "bpm", Module.SLEEP, 0) { it.restingHeartRate },
            Measure("Heart rate variability", "ms", Module.SLEEP, 0) { it.hrv },
            Measure("Blood oxygen overnight", "%", Module.SLEEP, 0) { it.spo2 },
            Measure("Temperature against usual", if (lb) "°F" else "°C", Module.SLEEP, 1) { d -> d.temperatureDeviation?.let { if (lb) it * 1.8 else it } },
            Measure("Activity score", "/100", Module.ACTIVITY, 0) { it.activityScore?.toDouble() },
            Measure("Steps", "steps", Module.ACTIVITY, 0) { it.steps?.toDouble() },
            Measure("Workout time", "minutes", Module.ACTIVITY, 0) { d -> d.workoutMinutes.takeIf { it > 0 }?.toDouble() },
            Measure("Stressed time awake", "minutes", Module.ACTIVITY, 0) { it.stressedMinutes?.toDouble() },
            Measure("Weight", if (lb) "lb" else "kg", Module.BODY, 1) { d -> d.weightKg?.let { if (lb) it * 2.20462 else it } },
            Measure("Food", "kcal", Module.NUTRITION, 0) { it.calories?.takeIf { c -> c > 0 } },
            Measure("Protein", "g", Module.NUTRITION, 0) { it.protein?.takeIf { p -> p > 0 } },
            Measure("Water", if (lb) "fl oz" else "ml", Module.NUTRITION, 0) { d -> d.waterMl?.takeIf { it > 0 }?.let { if (lb) it / 29.5735 else it.toDouble() } },
            Measure("Caffeine", "mg", Module.NUTRITION, 0) { it.caffeineMg },
            Measure("Alcohol", "standard drinks", Module.NUTRITION, 1) { it.standardDrinks },
            Measure("Mood", "out of 5", Module.MIND, 1) { it.mood },
            Measure("Anxiety", "out of 5", Module.MIND, 1) { it.anxiety },
            Measure("Mindful time", "minutes", Module.MIND, 0) { it.mindfulMinutes },
            Measure("Toilet trips", "a day", Module.CONTINENCE, 0) { it.voids?.toDouble() },
            Measure("Trips at night", "a night", Module.CONTINENCE, 0) { it.nightVoids?.toDouble() },
            Measure("Leaks", "a day", Module.CONTINENCE, 0) { it.leaks?.toDouble() },
            Measure("Doses taken", "% of those due", Module.MEDICATIONS, 0) { d ->
                val due = d.dosesDue ?: return@Measure null
                if (due <= 0) null else 100.0 * (d.dosesTaken ?: 0) / due
            },
            Measure("Blood pressure, upper", "mmHg", Module.VITALS, 0) { it.systolic },
            Measure("Blood pressure, lower", "mmHg", Module.VITALS, 0) { it.diastolic },
            Measure("Glucose", "in your unit", Module.VITALS, 1) { it.glucose },
            Measure("Habits done", "% of those due", Module.HABITS, 0) { d ->
                val due = d.habitsDue ?: return@Measure null
                if (due <= 0) null else 100.0 * (d.habitsDone ?: 0) / due
            },
            Measure("Worst symptom", "out of 10", Module.SYMPTOMS, 0) { it.symptomWorst?.toDouble() },
            Measure("Hot flushes", "a day", Module.CYCLE, 0) { it.hotFlashes?.toDouble() },
        )
    }

    fun build(input: Input): Digest {
        val days = input.days.filter { it.date <= input.today.toString() }.takeLast(DAYS)
        val recentFrom = input.today.minusDays((RECENT - 1).toLong()).toString()
        val lines = mutableListOf<String>()
        val used = mutableSetOf<Module>()
        for (m in measures(input.units)) {
            if (m.module !in input.modules || m.module in AiTools.NEVER) continue
            val points = days.mapNotNull { d -> m.value(d)?.takeIf { it.isFinite() }?.let { d.date to it } }
            if (points.size < 3) continue
            val recent = points.filter { it.first >= recentFrom }.map { it.second }
            val usual = points.filter { it.first < recentFrom }.map { it.second }
            val (lastDate, last) = points.last()
            val parts = mutableListOf("latest ${fmt(last, m.decimals)} (${lastDate})")
            if (recent.size >= 2) parts += "last 7 days average ${fmt(recent.average(), m.decimals)}"
            if (usual.size >= 5) {
                parts += "usual (the 3 weeks before) ${fmt(usual.average(), m.decimals)}"
                if (recent.size >= 3) {
                    val change = round(recent.average(), m.decimals) - round(usual.average(), m.decimals)
                    val base = round(usual.average(), m.decimals)
                    val pct = if (abs(base) > 0.001) " (${signed(100 * change / base, 0)}%)" else ""
                    parts += "change ${signed(change, m.decimals)}$pct"
                }
            }
            // The last week day by day: what a "Tuesday" or "last night" can quote.
            val week = days.filter { it.date >= recentFrom }.joinToString(", ") { d -> "${d.date.substring(5)} ${m.value(d)?.let { fmt(it, m.decimals) } ?: "–"}" }
            lines += "${m.label} (${m.unit}): ${parts.joinToString("; ")}. Each day: $week"
            used += m.module
        }
        val logged = days.count { it.date >= recentFrom && it.hasAnything() }
        val text = buildString {
            append("Today is ${input.today} (${input.today.dayOfWeek.name.lowercase().replaceFirstChar { it.uppercase() }}). ")
            append("Days with any data in the last 4 weeks: ${days.count { it.hasAnything() }}; in the last week: $logged.\n")
            append("Areas you may mention: ${input.modules.filter { it in used }.joinToString { area(it) }.ifEmpty { "none" }}.\n")
            if (lines.isEmpty()) append("Not enough data yet for any area.\n")
            lines.forEach { append("- ").append(it).append('\n') }
            if (input.alerts.isNotEmpty()) {
                append("Health alerts the app already raised (handled elsewhere: don't repeat, explain or contradict them): ")
                append(input.alerts.joinToString("; ")).append('\n')
            }
            if (input.dataNotes.isNotEmpty()) {
                append("Data notes the app already shows (don't repeat them): ").append(input.dataNotes.joinToString("; ")).append('\n')
            }
            if (input.earlier.isNotEmpty()) {
                append("Already noticed lately (don't say again): ").append(input.earlier.joinToString("; ")).append('\n')
            }
        }
        return Digest(text, used, lines.size)
    }

    private fun TrendDay.hasAnything(): Boolean = listOf(readiness, sleepScore, activityScore, steps, sleepMinutes, weightKg, calories, mood, voids, dosesTaken, systolic, glucose, symptomWorst, habitsDone)
        .any { it != null }

    /** The word an insight uses for a feature ("sleep", "bladder"): what the model answers with. */
    fun area(m: Module): String = AREAS.entries.first { it.value == m }.key

    /** Areas a model may name, to the feature each is part of. */
    val AREAS: Map<String, Module> = linkedMapOf(
        "sleep" to Module.SLEEP, "activity" to Module.ACTIVITY, "food" to Module.NUTRITION, "body" to Module.BODY,
        "mind" to Module.MIND, "cycle" to Module.CYCLE, "bladder" to Module.CONTINENCE, "medications" to Module.MEDICATIONS,
        "vitals" to Module.VITALS, "habits" to Module.HABITS, "symptoms" to Module.SYMPTOMS, "hormones" to Module.HORMONES,
        "appointments" to Module.APPOINTMENTS, "neuro" to Module.NEURO, "transition" to Module.TRANSITION, "photos" to Module.PHOTOS,
    )

    fun round(v: Double, decimals: Int): Double {
        val f = Math.pow(10.0, decimals.toDouble())
        return (v * f).roundToLong() / f
    }

    fun fmt(v: Double, decimals: Int): String {
        val r = round(v, decimals)
        return if (decimals == 0) r.roundToLong().toString() else "%.${decimals}f".format(java.util.Locale.ROOT, r)
    }

    private fun signed(v: Double, decimals: Int): String = (if (round(v, decimals) > 0) "+" else "") + fmt(v, decimals)
}
