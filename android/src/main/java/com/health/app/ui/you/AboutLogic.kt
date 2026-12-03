package com.health.app.ui.you

import com.health.api.DataMap
import com.health.api.DataPath
import com.health.api.DataPathState
import com.health.api.Metric
import com.health.api.RecentReadings
import com.health.app.ui.components.ArrangeItem
import kotlin.math.roundToInt

/*
 * You › About, worked out without drawing anything (AboutLogicTest): the app's links and credits,
 * the seven taps on the version that open the little heart, and how fast it beats. The web has the
 * same in web/src/lib/about.ts.
 */
object AboutText {
    const val ROUTE = "about"
    const val TITLE = "About"
    const val APP_NAME = "SuperAwesomeMagicalHealth"
    const val LICENCE_LINE = "Open source, GPL-3.0"
    const val SOURCE_URL = "https://github.com/603Madison/SuperAwesomeMagicalHealth"
    const val PRIVACY_URL = "$SOURCE_URL/blob/HEAD/PRIVACY.md"
    const val TERMS_URL = "$SOURCE_URL/blob/HEAD/TERMS.md"
    /** "New Hampshire" stays together when the line wraps. */
    const val BUILT_WITH = "Built with ♥ in New Hampshire, USA"
    /** New Hampshire's motto is "Live free or die". */
    const val MOTTO = "Live free and be well."

    /** The page's sections (FeatureScreens.ABOUT), the same ids as the web's: saved, never rename one. */
    const val SECTION_LINKS = "links"
    const val SECTION_CREDITS = "credits"
    val SECTIONS = listOf(ArrangeItem(SECTION_LINKS, "Privacy, terms and source"), ArrangeItem(SECTION_CREDITS, "Credits"))

    /** A link out: what it is, a line about it, and where it goes. */
    data class Link(val id: String, val title: String, val sub: String, val url: String)

    val LINKS = listOf(
        Link("privacy", "Privacy", "What the app does with your data", PRIVACY_URL),
        Link("terms", "Terms of use", "What it is, and what it isn't", TERMS_URL),
        Link("source", "Source code", "On GitHub, where the app is made", SOURCE_URL),
    )

    /**
     * Whose work the app is made with (NOTICE and licenses/, and the food and weather it reads).
     * Open Food Facts only where it's on for this person ([privacy], Where your data goes).
     */
    fun credits(privacy: DataMap?): List<Link> = listOfNotNull(
        Link("lexend", "Lexend", "The typeface · SIL Open Font License 1.1", "https://www.lexend.com"),
        Link("kokoro", "Kokoro-82M", "The meditation voices, by hexgrad · Apache-2.0", "https://huggingface.co/hexgrad/Kokoro-82M"),
        Link("usda", "USDA FoodData Central", "Foods and their nutrients · public domain", "https://fdc.nal.usda.gov"),
        Link("nws", "National Weather Service", "The weather beside your symptoms", "https://www.weather.gov"),
        Link("off", "Open Food Facts", "Foods USDA doesn't know · ODbL", "https://world.openfoodfacts.org")
            .takeIf { privacy?.destinations?.any { it.path == DataPath.FOOD_DATABASE && it.state == DataPathState.ON } == true },
    )

    /** "Version 0.19.1", with the server's where it differs from the app's. */
    fun versionLine(app: String, server: String?): String =
        "Version $app" + (server?.takeIf { it.isNotBlank() && it != app }?.let { " · server $it" } ?: "")

    // ---- Seven taps on the version ----

    /** Taps that open the heart, as Android's developer options count them. */
    const val TAPS_TO_OPEN = 7
    /** From this tap on, a toast says how many are left. */
    const val HINT_FROM = 4
    /** A pause longer than this starts the count again. */
    const val TAP_GAP_MS = 3_000L

    data class Taps(val count: Int = 0, val last: Long = 0)

    /** After one tap: the count, a toast to show ("3 more…"), and whether the heart opens. */
    data class Tapped(val taps: Taps, val hint: String?, val open: Boolean)

    fun tap(taps: Taps, now: Long): Tapped {
        val count = if (taps.count > 0 && now - taps.last <= TAP_GAP_MS) taps.count + 1 else 1
        if (count >= TAPS_TO_OPEN) return Tapped(Taps(), null, open = true)
        val hint = if (count >= HINT_FROM) "${TAPS_TO_OPEN - count} more…" else null
        return Tapped(Taps(count, now), hint, open = false)
    }

    // ---- The heart ----

    /** A resting heart, for when there's no reading. */
    const val RESTING_BPM = 70
    const val MIN_BPM = 30
    const val MAX_BPM = 220
    /** A reading this recent is "right now". */
    const val FRESH_MS = 15 * 60_000L

    /** How long one beat lasts at [bpm], in milliseconds; a resting heart's without a usable reading. */
    fun beatInterval(bpm: Double?): Int {
        val beats = if (bpm != null && bpm.isFinite() && bpm > 0) bpm.roundToInt().coerceIn(MIN_BPM, MAX_BPM) else RESTING_BPM
        return (60_000.0 / beats).roundToInt()
    }

    data class Heart(val bpm: Int, val at: Long)

    /** The latest heart rate in [recent] (GET /api/recent), rounded; null without one. */
    fun latestHeart(recent: RecentReadings?): Heart? {
        val series = recent?.series?.firstOrNull { it.metric == Metric.HEART_RATE } ?: return null
        val latest = series.latest ?: series.points.lastOrNull() ?: return null
        if (!latest.value.isFinite() || latest.value <= 0) return null
        return Heart(latest.value.roundToInt(), latest.at)
    }

    /** The heart's line: "Your heart's at 64 bpm right now", when it was if not lately, or a resting heart's. */
    fun heartLine(latest: Heart?, now: Long): String {
        if (latest == null) return "A resting heart, about $RESTING_BPM bpm"
        val age = (now - latest.at).coerceAtLeast(0)
        if (age <= FRESH_MS) return "Your heart's at ${latest.bpm} bpm right now"
        val minutes = (age / 60_000.0).roundToInt()
        val ago = if (minutes < 60) "$minutes min ago" else "${(minutes / 60.0).roundToInt()} h ago"
        return "Your heart was at ${latest.bpm} bpm, $ago"
    }
}
