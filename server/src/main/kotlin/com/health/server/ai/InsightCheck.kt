package com.health.server.ai

import com.health.api.AiInsightKind
import com.health.api.Module
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.abs
import kotlin.math.floor

/**
 * What a model said it noticed, read leniently and then checked strictly before anyone sees it:
 *
 * - every number it quotes must be one in the summary it was given (a model that does sums, or
 *   makes numbers up, is dropped, not corrected);
 * - nothing that names a condition or reads as a diagnosis, or suggests changing a medicine;
 * - nothing about emergencies, and nothing that explains away or contradicts a health alert (the
 *   alert rules own those, and always say when to call for help);
 * - nothing gendered; only the areas the person lets it see; short, and at most [MAX].
 *
 * Pure: tested without a model or a server.
 */
object InsightCheck {
    const val MAX = 3
    const val MAX_TITLE = 80
    const val MAX_BODY = 360

    /** One thing a model said it noticed. */
    data class Proposed(val kind: AiInsightKind, val area: Module?, val title: String, val body: String)

    enum class Reason { EMPTY, NUMBERS, DIAGNOSIS, MEDICINE, EMERGENCY, ALERTS, GENDERED, AREA, REPEATED }

    data class Checked(val kept: List<Proposed>, val dropped: List<Pair<Proposed, Reason>>, val readable: Boolean)

    /** The model's answer as insights: JSON (in whatever wrapping), or failing that, a list of lines. Null if there's nothing to read. */
    fun parse(text: String): List<Proposed>? {
        val o = ModelJson.objectIn(text)
        if (o != null) {
            val list = (listOf("insights", "items", "observations", "notes").firstNotNullOfOrNull { o[it] as? JsonArray })
                ?: if (o.containsKey("title") || o.containsKey("body")) JsonArray(listOf(o)) else JsonArray(emptyList())
            return list.mapNotNull { e ->
                val i = e as? JsonObject ?: return@mapNotNull null
                fun s(vararg keys: String) = keys.firstNotNullOfOrNull { (i[it] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null } }
                val title = s("title", "headline", "summary") ?: return@mapNotNull null
                val body = s("body", "text", "detail", "description", "explanation").orEmpty()
                Proposed(kind(s("kind", "type")), area(s("area", "feature", "category")), title, body)
            }
        }
        // No JSON at all: a plain list ("- Sleep is up: …") still counts, checked the same way.
        val bullets = ModelJson.withoutThinking(text).lines().map { it.trim() }
            .filter { it.startsWith("-") || it.startsWith("*") || it.startsWith("•") || Regex("^\\d+[.)] ").containsMatchIn(it) }
            .map { it.replace(Regex("^([-*•]|\\d+[.)])\\s*"), "").replace("**", "").trim() }
            .filter { it.length > 10 }
        if (bullets.isEmpty()) return null
        return bullets.map { line ->
            val split = line.indexOfAny(charArrayOf(':', '.'))
            val title = if (split in 8..70) line.substring(0, split) else line.take(60)
            val body = if (split in 8..70) line.substring(split + 1).trim() else line
            Proposed(AiInsightKind.PATTERN, null, title, body)
        }
    }

    private fun kind(s: String?): AiInsightKind = when (s?.lowercase()?.trim()) {
        "trend" -> AiInsightKind.TREND
        "nudge", "suggestion", "tip", "idea" -> AiInsightKind.NUDGE
        "celebration", "win", "good", "positive" -> AiInsightKind.CELEBRATION
        else -> AiInsightKind.PATTERN
    }

    private fun area(s: String?): Module? {
        val a = s?.lowercase()?.trim() ?: return null
        return InsightDigest.AREAS[a] ?: Module.entries.firstOrNull { it.name.equals(a, ignoreCase = true) || it.label.equals(a, ignoreCase = true) }
    }

    /**
     * Keeps what passes. [digest]'s numbers are the only ones that may be quoted; [allowed] the areas;
     * [earlier] titles already shown lately.
     */
    fun check(proposed: List<Proposed>, digest: String, allowed: Set<Module>, earlier: Collection<String> = emptyList()): Checked {
        val facts = numbers(digest)
        val seen = earlier.map(::normal).toMutableSet()
        val kept = mutableListOf<Proposed>()
        val dropped = mutableListOf<Pair<Proposed, Reason>>()
        for (p0 in proposed) {
            val p = p0.copy(title = tidy(p0.title).take(MAX_TITLE), body = tidy(p0.body).take(MAX_BODY))
            val all = "${p.title}. ${p.body}"
            val reason = when {
                p.title.length < 3 -> Reason.EMPTY
                p.area != null && (p.area !in allowed || p.area in AiTools.NEVER) -> Reason.AREA
                EMERGENCY.containsMatchIn(all) -> Reason.EMERGENCY
                ALERTS.containsMatchIn(all) -> Reason.ALERTS
                DIAGNOSIS.containsMatchIn(all) -> Reason.DIAGNOSIS
                MEDICINE.containsMatchIn(all) -> Reason.MEDICINE
                GENDERED.containsMatchIn(all) -> Reason.GENDERED
                !numbersMatch(all, facts) -> Reason.NUMBERS
                normal(p.title) in seen -> Reason.REPEATED
                else -> null
            }
            if (reason != null) dropped += p to reason
            else if (kept.size < MAX) {
                kept += p
                seen += normal(p.title)
            }
        }
        return Checked(kept, dropped, readable = true)
    }

    /** A title as compared with earlier ones: letters only, the first few words. */
    fun normal(title: String): String = title.lowercase().replace(Regex("[^a-z ]"), " ").split(' ').filter { it.length > 2 }.take(6).joinToString(" ")

    private fun tidy(s: String) = s.replace("**", "").replace(Regex("\\s+"), " ").trim()

    /** Whether every number in [text] is one of [facts] (as written there, or rounded to a whole number). */
    fun numbersMatch(text: String, facts: List<Double>): Boolean = numbers(text).all { n ->
        facts.any { f -> abs(n - f) < 0.051 || (n == floor(n) && abs(n - f) < 0.5) }
    }

    private val DATES = listOf(
        Regex("\\b\\d{4}-\\d{2}-\\d{2}\\b"),
        Regex("\\b\\d{1,2}-\\d{2}\\b"),
        Regex("\\b\\d{1,2}:\\d{2}\\b"),
        Regex("(?i)\\b\\d{1,2}(st|nd|rd|th)?\\s+(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\b"),
        Regex("(?i)\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\.?\\s+\\d{1,2}(st|nd|rd|th)?\\b"),
    )

    /** The numbers in [text], as sizes (a fall of 3 and a change of -3 are both 3), leaving dates and times out. */
    fun numbers(text: String): List<Double> {
        var t = text
        DATES.forEach { t = it.replace(t, " ") }
        // 8,432 steps is one number.
        t = Regex("(\\d),(\\d{3})\\b").replace(t, "$1$2")
        return Regex("\\d+(?:\\.\\d+)?").findAll(t).mapNotNull { it.value.toDoubleOrNull() }.toList()
    }

    // ---- What's never said (whole words, any case)

    private fun words(vararg w: String) = Regex("(?i)\\b(" + w.joinToString("|") + ")\\b")

    private val EMERGENCY = words(
        "emergency", "emergencies", "911", "999", "112", "ambulance", "a&e", "er", "urgent care", "call your doctor right away",
        "seek immediate", "immediately seek", "go to (the )?hospital", "life-threatening", "crisis line", "hotline",
    )

    private val ALERTS = words(
        "nothing to worry about", "no need to worry", "don'?t worry", "not worry", "false alarm", "ignore (the|this|that|your) alert",
        "safe to ignore", "alert (was|is) (wrong|mistaken|nothing)", "everything is fine", "nothing is wrong", "you'?re fine",
        "you are fine", "perfectly healthy", "you'?re healthy", "you are healthy",
    )

    private val DIAGNOSIS = words(
        "diagnos\\w*", "disorder", "disease", "syndrome", "you (may|might|could|probably|likely) have (a|an)",
        "sign of", "signs of", "symptom of", "symptoms of", "infection", "infected",
        "depress\\w*", "anxiety disorder", "diabet\\w*", "prediabet\\w*", "hypertens\\w*", "hypotens\\w*", "apnea", "apnoea",
        "insomnia", "arrhythmia", "afib", "a-fib", "atrial", "tachycardi\\w*", "bradycardi\\w*", "covid", "flu", "fever",
        "cancer", "tumou?r", "pregnan\\w*", "menopaus\\w*", "perimenopaus\\w*", "pcos", "endometriosis", "thyroid\\w*",
        "anemi\\w*", "anaemi\\w*", "adhd", "autism", "autistic", "bipolar", "ocd", "ptsd", "eating disorder", "anorexi\\w*",
        "bulimi\\w*", "obes\\w*", "overweight", "underweight", "incontinence", "uti", "overactive bladder",
    )

    private val MEDICINE = words(
        "stop taking", "start taking", "increase (your|the) dose", "decrease (your|the) dose", "reduce (your|the) dose",
        "change (your|the) dose", "double (your|the) dose", "skip (your|a|the) dose", "dosage", "prescri\\w*", "medication change",
        "come off", "taper",
    )

    private val GENDERED = words(
        "he", "she", "him", "her", "his", "hers", "himself", "herself", "man", "men", "woman", "women", "male", "female",
        "boy", "girl", "guys", "ladies", "gentlemen", "mom", "dad", "mum", "mother", "father", "masculine", "feminine",
    )
}
