package com.health.app.ui.food

import com.health.api.Processing
import com.health.api.ProcessedShare
import com.health.api.ProcessingFrom
import kotlin.math.roundToInt

/*
 * How processed foods are (NOVA) and the share of calories from ultra-processed ones, in plain
 * words: a description, never a score. Pure, so it can be tested (the web's lib/processing.ts
 * says the same).
 */
object ProcessingText {
    /** Ultra-processed, as a whole percentage of the calories that could be told; null when none could. */
    fun percent(share: ProcessedShare?): Int? = share?.ultraShare?.let { (it * 100).roundToInt() }

    /** "40% of calories" or "40% of the 82% of calories that could be told"; null when nothing could be told. */
    fun share(share: ProcessedShare?): String? {
        val ultra = percent(share) ?: return null
        val coverage = share?.coverage?.let { (it * 100).roundToInt() } ?: return null
        return if (coverage >= 100) "$ultra% of calories" else "$ultra% of the $coverage% of calories that could be told"
    }

    /** The day's line under the number. */
    fun day(share: ProcessedShare?): String? = share(share)?.let { s ->
        "Today, $s came from ultra-processed foods." + if ((share?.guessedCalories ?: 0.0) > 0) " Some are a best guess from the food's name." else ""
    }

    /** Where a food's processing came from, briefly; null for the person's own say. */
    fun from(from: ProcessingFrom?): String? = when (from) {
        ProcessingFrom.OPEN_FOOD_FACTS -> "from Open Food Facts"
        ProcessingFrom.INGREDIENTS -> "from its ingredients"
        ProcessingFrom.NAME -> "a best guess from its name"
        else -> null
    }

    /** "Ultra-processed (from its ingredients)", for under a food's name; null when it isn't known. */
    fun note(processing: Processing?, from: ProcessingFrom?): String? {
        val label = processing?.label ?: return null
        return from(from)?.let { "$label ($it)" } ?: label
    }

    /** A short chip label for choosing. */
    fun chip(p: Processing): String = when (p) {
        Processing.UNPROCESSED -> "Unprocessed"
        Processing.CULINARY -> "Cooking ingredient"
        Processing.PROCESSED -> "Processed"
        Processing.ULTRA_PROCESSED -> "Ultra-processed"
    }
}
