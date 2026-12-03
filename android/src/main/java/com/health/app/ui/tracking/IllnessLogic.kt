package com.health.app.ui.tracking

import com.health.api.AlertKind
import com.health.api.IllnessCheckIn
import com.health.api.IllnessLike
import com.health.api.IllnessSymptom
import com.health.api.IllnessTestKind
import com.health.api.IllnessTrend
import com.health.api.IllnessView
import com.health.app.ui.components.ArrangeItem
import kotlin.math.roundToInt

/*
 * Feeling ill (IllnessScreen.kt), in plain Kotlin so it's tested without a phone: where it lives,
 * Care's line, the check-in's chips and words, and temperatures. The server works out the picture
 * (insights/Illness.kt); the app only says it. The same as the web's lib/illness.ts.
 */
object IllnessText {
    const val TITLE = "Feeling ill"
    const val ROUTE = "illness"
    const val PATTERN = "illness?id={id}&checkin={checkin}&start={start}"
    const val CHECK_IN_ROUTE = "illness?checkin=1"

    /** Starting one from a health alert: when its signs began. */
    fun startRoute(at: Long): String = "illness?start=$at"

    /** One from before. */
    fun pastRoute(id: String): String = "illness?id=$id"

    /** The alerts that can be the start of an illness: the body fighting something off, or a fever. */
    val ALERTS = setOf(AlertKind.GETTING_SICK, AlertKind.RESTING_HEART_RISE, AlertKind.POSSIBLE_FEVER, AlertKind.INFECTION_SIGNS)

    fun startsFrom(kind: AlertKind): Boolean = kind in ALERTS

    /**
     * The page's sections in the default order (layout "android.illness"; the same ids as the
     * web's, and saved: never rename one). "When to get help" is always shown, outside them.
     */
    val SECTIONS = listOf(
        ArrangeItem("now", "How it's going"),
        ArrangeItem("picture", "Which it looks most like"),
        ArrangeItem("next", "What's next"),
        ArrangeItem("chart", "Day by day"),
        ArrangeItem("tests", "Tests"),
        ArrangeItem("checkins", "Check-ins"),
        ArrangeItem("helps", "What helps"),
        ArrangeItem("devices", "What your devices noticed"),
        ArrangeItem("past", "Before"),
    )

    /** Care's row: "Feeling ill · day 3" over "most like a cold · easing" (the stage, with nothing past the day). */
    fun careLine(v: IllnessView): Pair<String, String> {
        val parts = v.line.split(" · ")
        val title = parts.take(2).joinToString(" · ")
        val sub = parts.drop(2).joinToString(" · ")
        return title to sub.ifEmpty { v.course.stage }
    }

    /** Whether today's check-in is still to do. */
    fun checkInDue(v: IllnessView): Boolean = !v.checkedInToday && v.episode.end == null

    fun like(l: IllnessLike): String = l.label

    fun trendWord(t: IllnessTrend): String = when (t) {
        IllnessTrend.UNKNOWN -> "Not yet"
        IllnessTrend.EASING -> "Easing"
        IllnessTrend.STEADY -> "About the same"
        IllnessTrend.WORSENING -> "Getting worse"
        IllnessTrend.WORSE_AGAIN -> "Worse again"
    }

    val FEELINGS = listOf("Very unwell", "Unwell", "So-so", "A little better", "Well")

    /** How unwell a check-in says, as the server adds it up: the levels, and how far from well. */
    fun load(c: IllnessCheckIn): Int = c.symptoms.values.filter { it > 0 }.sum() + (c.feeling?.let { (5 - it).coerceIn(0, 4) } ?: 0)

    /** A check-in's symptoms, worst first: "Cough (quite bad), sore throat (a little), earache". */
    fun symptomWords(c: IllnessCheckIn): String {
        val known = c.symptoms.entries.filter { it.value > 0 }.sortedByDescending { it.value }.map { (k, v) ->
            val name = IllnessSymptom.entries.firstOrNull { it.name == k }?.label ?: k
            "${name.lowercase()} (${IllnessSymptom.LEVELS.getOrNull(v - 1)?.lowercase().orEmpty()})"
        }
        val all = known + c.other
        return if (all.isEmpty()) "No symptoms" else all.joinToString(", ").replaceFirstChar(Char::uppercase)
    }

    /** A symptom's chip, tapped: none, a little, quite bad, very bad, then none again. */
    fun nextLevel(level: Int?): Int = ((level ?: 0) + 1) % 4

    /** The symptoms with [symptom] at its next level (gone at none). */
    fun tapped(symptoms: Map<String, Int>, symptom: IllnessSymptom): Map<String, Int> {
        val next = nextLevel(symptoms[symptom.name])
        return if (next == 0) symptoms - symptom.name else symptoms + (symptom.name to next)
    }

    /** Today's check-in starts from the last one's symptoms (people change what's different), never what helped. */
    fun startFrom(last: IllnessCheckIn?, at: Long): IllnessCheckIn = IllnessCheckIn(at, symptoms = last?.symptoms.orEmpty(), other = last?.other.orEmpty())

    /** "38 °C", "100.4 °F". */
    fun temperature(c: Double, fahrenheit: Boolean): String {
        val v = if (fahrenheit) c * 1.8 + 32 else c
        val rounded = (v * 10).roundToInt() / 10.0
        val text = if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
        return "$text ${if (fahrenheit) "°F" else "°C"}"
    }

    /** A temperature typed in the person's units, back to °C: null for nothing, or nothing like a body temperature. */
    fun toCelsius(text: String, fahrenheit: Boolean): Double? {
        val v = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
        val c = if (fahrenheit) (v - 32) / 1.8 else v
        return if (c in 30.0..45.0) (c * 100).roundToInt() / 100.0 else null
    }

    /** What helped, most often first: ("rest", 3), ("fluids", 2). */
    fun helped(checkIns: List<IllnessCheckIn>): List<Pair<String, Int>> =
        checkIns.flatMap { it.helps }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key to it.value }

    fun testName(kind: IllnessTestKind): String = kind.label

    /** A short note after a negative COVID home test, next to Save. */
    const val RETEST = "One negative home test isn't the final word: testing again 48 hours later tells you more."

    /** Said again in the check-in when breathing is bad. */
    const val BREATHING = "If it's hard to breathe, or getting harder, call your local emergency number now."
}
