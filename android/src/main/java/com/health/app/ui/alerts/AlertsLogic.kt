package com.health.app.ui.alerts

import com.health.api.AlertDismiss
import com.health.api.AlertFeedback
import com.health.api.AlertLevel
import com.health.api.IllnessFeedback
import com.health.api.IllnessSensitivity
import com.health.api.AlertSettings
import com.health.api.AlertWatch
import com.health.api.HealthAlert
import com.health.api.HealthAlerts
import com.health.app.ui.Format
import com.health.app.ui.components.ArrangeItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/*
 * Health alerts (GET /api/alerts), the parts that don't need a screen: each level's words, the
 * order they're listed in, when one happened, what putting one away says, what it's watching, the
 * settings kept within the server's limits, and which ones the phone still has to tell the person
 * about. As the web's lib/alerts.ts, so both apps say the same.
 */
object Alerts {
    /** How far back the page looks. */
    const val DAYS = 30

    /** How far back the phone looks after each sync, for alerts to tell the person about. */
    const val RECENT_DAYS = 2

    /** The page's sections in the default order (android.alerts). Their ids are saved: never rename one. */
    val SECTIONS = listOf(
        ArrangeItem("alerts", "Alerts"),
        ArrangeItem("watching", "What it's watching"),
        ArrangeItem("settings", "Settings"),
        ArrangeItem("emergency", "Emergency alarm"),
    )

    /** How soon to act, in the words the badge uses. */
    fun levelText(level: AlertLevel): String = when (level) {
        AlertLevel.URGENT -> "Could need care now"
        AlertLevel.DOCTOR -> "Worth a doctor's look"
        AlertLevel.WATCH -> "Keep an eye on"
    }

    /**
     * Newest first, as the server sends them, except that one that could need care now (and isn't
     * put away) comes before the rest: a newer, milder one never pushes it down.
     */
    fun newestFirst(alerts: List<HealthAlert>): List<HealthAlert> =
        alerts.sortedWith(compareBy<HealthAlert> { if (it.level == AlertLevel.URGENT && it.dismissedAt == null) 0 else 1 }.thenByDescending { it.createdAt })

    /** Put away by the person: it stays in the list, quieter. */
    fun isAway(a: HealthAlert): Boolean = a.dismissedAt != null

    /** Not seen yet, and not put away: "New" on this visit, and what Today's bell counts. */
    fun isUnseen(a: HealthAlert): Boolean = a.seenAt == null && a.dismissedAt == null

    fun unseenIds(alerts: List<HealthAlert>): Set<String> = alerts.filter(::isUnseen).map { it.id }.toSet()

    /** The list once [changed] (put away, say) is in it in place of its old self. */
    fun replace(alerts: List<HealthAlert>, changed: HealthAlert): List<HealthAlert> = alerts.map { if (it.id == changed.id) changed else it }

    /** What a put-away alert says about it: "Put away: I was active" (or what was said about one on getting ill), or just "Put away". */
    fun awayText(a: HealthAlert): String = (a.illnessFeedback?.label ?: a.feedback?.label)?.let { "Put away: $it" } ?: "Put away"

    /** The answers for putting [a] away: on getting ill, its own three (the first two tune the check); otherwise the usual ones. */
    fun putAwayChoices(a: HealthAlert): List<Pair<String, AlertDismiss>> =
        if (a.aboutIllness) IllnessFeedback.entries.map { it.label to AlertDismiss(illness = it) }
        else AlertFeedback.entries.map { it.label to AlertDismiss(feedback = it) }

    /** The sensitivities in the order they're offered: fewer, balanced (the default), earlier. */
    val SENSITIVITIES = listOf(IllnessSensitivity.FEWER, IllnessSensitivity.BALANCED, IllnessSensitivity.EARLIER)

    /** "From Polar H10 and Colmi R02"; null without devices. */
    fun devicesText(devices: List<String>): String? {
        val list = devices.filter { it.isNotBlank() }
        if (list.isEmpty()) return null
        val named = if (list.size == 1) list[0] else "${list.dropLast(1).joinToString(", ")} and ${list.last()}"
        return "From $named"
    }

    private const val LONG_MS = 20 * 3_600_000L

    /**
     * When it happened: "Today, 2:10 AM" (a moment), "Today, 2:10 AM – 2:48 AM" (a spell), across
     * midnight "Yesterday 11:40 PM – Today 12:25 AM", and over days "Sat, 14 Nov – Today".
     */
    fun whenText(a: HealthAlert, zone: ZoneId, today: LocalDate): String {
        fun day(ms: Long) = Format.day(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate(), today)
        fun time(ms: Long) = Format.timeOfDay(ms, zone)
        val startDay = day(a.start)
        val end = a.end
        if (end == null || end <= a.start) return "$startDay, ${time(a.start)}"
        val endDay = day(end)
        if (end - a.start >= LONG_MS) return if (startDay == endDay) startDay else "$startDay – $endDay"
        if (endDay == startDay) return "$startDay, ${time(a.start)} – ${time(end)}"
        return "$startDay ${time(a.start)} – $endDay ${time(end)}"
    }

    /** Where one thing it can watch stands: on, off (the person turned it off), or not yet (it needs a device, or is learning their usual). */
    enum class WatchState(val text: String) { ON("Watching"), OFF("Off"), NOT_YET("Not yet") }

    fun watchState(w: AlertWatch): WatchState = when {
        w.watching -> WatchState.ON
        w.how.startsWith("turned off", ignoreCase = true) -> WatchState.OFF
        else -> WatchState.NOT_YET
    }

    /** The empty list's words: alerts off, nothing to watch yet, or a quiet spell (then what it's watching follows). */
    fun emptyText(settings: AlertSettings, watching: List<AlertWatch>, days: Int = DAYS): String = when {
        !settings.enabled -> "Health alerts are off, so nothing is being watched. Turn them on below to get a heads-up."
        watching.none { it.watching } -> "There's nothing to watch yet: a device that measures heart rate or blood oxygen brings it in."
        else -> "No alerts in the last $days days. Here's what it's watching:"
    }

    // ---- Settings ----

    /** A number the person can set: within what the server keeps (AlertSettings.clamped), a step at a time. */
    data class Range(val min: Int, val max: Int, val step: Int, val unit: String) {
        fun clamp(value: Int): Int = value.coerceIn(min, max)

        /** One step up (1) or down (−1), landing on the step's own numbers (115, 120…). */
        fun step(value: Int, direction: Int): Int {
            val on = if (direction > 0) Math.floorDiv(value, step) * step + step else -Math.floorDiv(-value, step) * step - step
            return clamp(on)
        }

        /** "100–180 bpm", "85–94%". */
        val text: String get() = if (unit == "%") "$min–$max%" else "$min–$max $unit"
    }

    /** The emergency alarm's note on what the phone checks itself (reminders/PhoneAlerts.kt). */
    const val OFFLINE_TITLE = "Works offline for the most urgent readings"

    const val OFFLINE_TEXT = "When your server can't be reached, this phone checks the readings it just collected for what could need care now " +
        "(a racing heart at rest, very low blood oxygen, blood pressure of 180/120 or more, very low glucose, a temperature of 40 °C or more) " +
        "and sounds the alarm itself. When your server sees the same thing later, it doesn't sound again."

    val HIGH_HEART_RATE = Range(100, 180, 5, "bpm")
    val LOW_HEART_RATE = Range(30, 60, 1, "bpm")
    val LOW_OXYGEN = Range(85, 94, 1, "%")

    // ---- Telling the person (notifications) and Today's bell ----

    /** What the phone remembers having told: each alert at each level once ("id:URGENT"), so one that gets more serious is told again. */
    fun noticeKey(a: HealthAlert): String = "${a.id}:${a.level.name}"

    /**
     * The alerts to tell the person about now: with alerts and notifications on, those not put
     * away or seen yet, at a level this phone hasn't told of before ([told]).
     */
    fun toTell(alerts: List<HealthAlert>, settings: AlertSettings, told: Set<String>): List<HealthAlert> {
        if (!settings.enabled || !settings.notify) return emptyList()
        return newestFirst(alerts).filter { isUnseen(it) && noticeKey(it) !in told }
    }

    /** At most this many told keys are kept: plenty for 30 days of alerts. */
    const val TOLD_KEPT = 200

    /** [told] (oldest first) with [added] at the end, the oldest let go beyond [max]. */
    fun rememberTold(told: List<String>, added: List<String>, max: Int = TOLD_KEPT): List<String> =
        (told.filterNot { it in added } + added.distinct()).takeLast(max)

    /** A notification's line: the body's first sentence. */
    fun firstSentence(body: String): String {
        val text = body.trim()
        val end = Regex("""[.!?](\s|$)""").find(text)?.range?.first ?: return text
        return text.substring(0, end + 1)
    }

    /** What a locked screen shows instead of the alert. */
    fun privateTitle(level: AlertLevel): String = if (level == AlertLevel.URGENT) "An urgent health alert" else "A health alert"

    /** "1 new health alert", "3 new health alerts": the bell's words. */
    fun countText(count: Int): String = if (count == 1) "1 new health alert" else "$count new health alerts"

    /** How long an alert stays active after it last changed, as the server's Today insights count it. */
    const val ACTIVE_MS = 36 * 3_600_000L

    /**
     * Today's alert card: the most serious alert still active (alerts on, not put away, from the
     * last [ACTIVE_MS]), the newest of those at its level; null with none.
     */
    fun mostSerious(data: HealthAlerts?, now: Long): HealthAlert? {
        if (data == null || !data.settings.enabled) return null
        return data.alerts
            .filter { it.dismissedAt == null && maxOf(it.createdAt, it.end ?: it.start) >= now - ACTIVE_MS }
            .minWithOrNull(compareBy<HealthAlert> { it.level.ordinal }.thenByDescending { it.createdAt })
    }

    /** What Body's Health alerts row says: "1 new · watching heart rate and blood oxygen"; "Off" with alerts off. */
    fun bodyLine(unseen: Int, data: HealthAlerts?): String {
        if (data != null && !data.settings.enabled) return "Off: nothing is being watched"
        val watched = data?.watching.orEmpty().filter { it.watching }.map { it.what.lowercase() }
        val what = when (watched.size) {
            0 -> null
            1 -> "watching ${watched[0]}"
            else -> "watching ${watched.dropLast(1).joinToString(", ")} and ${watched.last()}"
        }
        val news = if (unseen > 0) "$unseen new" else "Nothing new"
        return listOfNotNull(news, what).joinToString(" · ")
    }

    /**
     * The unseen alerts the phone knows of (id to when made), once [fetched] (the alerts made since
     * [since]) is in: what it knew from before [since] stays, the rest is what was fetched. With
     * alerts off, none.
     */
    fun mergeUnseen(known: Map<String, Long>, fetched: List<HealthAlert>, since: Long, enabled: Boolean = true): Map<String, Long> {
        if (!enabled) return emptyMap()
        return known.filterValues { it < since } + fetched.filter(::isUnseen).associate { it.id to it.createdAt }
    }
}
