package com.health.server.platform

import com.health.api.AlertLevel
import com.health.api.AppPage
import com.health.api.ContinenceEntry
import com.health.api.CycleDay
import com.health.api.DeviceBattery
import com.health.api.DeviceKind
import com.health.api.DigestSection
import com.health.api.DoseLog
import com.health.api.DoseStatus
import com.health.api.HealthAlert
import com.health.api.JournalEntry
import com.health.api.Meal
import com.health.api.Metric
import com.health.api.MindfulnessSession
import com.health.api.Module
import com.health.api.MoodEntry
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.Profile
import com.health.api.ReminderAction
import com.health.api.ReportSectionKey
import com.health.api.ScheduleKind
import com.health.api.Screener
import com.health.api.ScreenerResult
import com.health.api.SleepSummary
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import com.health.api.TrendDay
import com.health.api.Units
import com.health.api.WebhookEvent
import com.health.server.Services
import com.health.server.modules.EntryKind
import com.health.server.modules.Schedules
import com.health.server.util.Days
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/** The platform's part for the features that were there first. */
object CoreHooks {
    fun all(services: Services): List<FeatureHooks> = listOf(
        OverviewHooks(services), DeviceHooks(services), SleepHooks(services), ActivityHooks(services), BodyHooks(services),
        NutritionHooks(services), MindHooks(services), CycleHooks(services), ContinenceHooks(services), MedsHooks(services),
    )
}

private fun zoneOf(profile: Profile) = Days(Days.zoneOf(profile.timezone))

/** The trend rows for [from]..[to], in pieces of at most two years. */
internal suspend fun Services.trendRows(userId: String, from: LocalDate, to: LocalDate): List<TrendDay> {
    val rows = mutableListOf<TrendDay>()
    var start = from
    while (!start.isAfter(to)) {
        val end = minOf(to, start.plusDays(729))
        rows += days.trends(userId, start, end, null).days
        start = end.plusDays(1)
    }
    return rows
}

private fun List<TrendDay>.avg(f: (TrendDay) -> Number?): Double? = mapNotNull { f(it)?.toDouble() }.takeIf { it.isNotEmpty() }?.average()

private fun dates(from: LocalDate, to: LocalDate): List<LocalDate> =
    generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.toList()

// ---------------------------------------------------------------- Overview, mornings, devices

private class OverviewHooks(private val services: Services) : FeatureHooks {
    override val module: Module? = null

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val week = services.trendRows(userId, from, to)
        val before = services.trendRows(userId, from.minusDays(7), to.minusDays(7))
        val readiness = week.avg { it.readiness } ?: return null
        val lines = listOfNotNull(
            "Readiness averaged ${readiness.roundToInt()}" + (Say.change(readiness, before.avg { it.readiness }, { "${it.roundToInt()}" }, 1.0)?.let { ", $it" } ?: "") + ".",
            week.avg { it.restingHeartRate }?.let { rhr ->
                "Resting heart rate ${rhr.roundToInt()} bpm" + (Say.change(rhr, before.avg { it.restingHeartRate }, { "${it.roundToInt()} bpm" }, 0.9)?.let { ", $it" } ?: "") + "."
            },
            week.avg { it.hrv }?.let { hrv -> "HRV ${hrv.roundToInt()} ms" + (Say.change(hrv, before.avg { it.hrv }, { "${it.roundToInt()} ms" }, 1.5)?.let { ", $it" } ?: "") + "." },
        )
        val tone = when {
            readiness >= 75 -> "good"
            readiness < 60 -> "warn"
            else -> "info"
        }
        return DigestSection("Readiness", null, tone, lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val rows = services.trendRows(userId, from, to)
        val days = zoneOf(profile)
        val zone = days.zone
        val dates = ReportDates(from, to, zone)
        // The same number of days straight before: what the averages are set against.
        val before = services.trendRows(userId, from.minusDays(rows.size.toLong()), from.minusDays(1))
        val recordedDay = { d: TrendDay -> d.steps != null || d.sleepMinutes != null || d.restingHeartRate != null }
        val alerts = alertsIn(userId, from, to, days)
        val summary = listOfNotNull(
            "${Say.plural(rows.size, "day")}, ${Say.range(from, to)}. Something was recorded on ${rows.count(recordedDay)} of them.",
            recordedFrom(firstDayWith(rows, recordedDay), from),
            "Readiness, sleep and activity scores run from 0 to 100 and compare each day with the person's own recent days.",
            ALERTS_CAPTION.takeIf { alerts.isNotEmpty() },
            "Showing the $ALERT_ROWS most recent of ${alerts.size}.".takeIf { alerts.size > ALERT_ROWS },
        )
        val measures = listOf(
            Measure("Readiness", { it.readiness?.toDouble() }) { "${it.roundToInt()}" },
            Measure("Sleep score", { it.sleepScore?.toDouble() }) { "${it.roundToInt()}" },
            Measure("Time asleep", { it.sleepMinutes?.toDouble() }) { Say.minutes(it) },
            Measure("Steps", { it.steps?.toDouble() }) { Say.count(it) },
            Measure("Resting heart rate (bpm)", { it.restingHeartRate }) { "${it.roundToInt()}" },
            Measure("HRV (ms)", { it.hrv }) { "${it.roundToInt()}" },
            Measure("Weight", { it.weightKg }) { Say.weight(it, profile.units) },
        )
        val table = ReportTable(
            "Averages", listOf("", "Average", "Lowest", "Highest", "Previous ${rows.size} days", "Change"),
            measures.mapNotNull { it.row(rows, before) },
        ).compact()
        val alertTable = ReportTable(
            "Alerts in this period", listOf("Date", "What the app noticed", "Level"),
            alerts.take(ALERT_ROWS).map { a -> listOf(dates.day(a.start), a.title, levelText(a.level)) },
        )
        val chart = ReportChart(
            "Readiness and sleep score", "",
            listOf(
                "Readiness" to points(rows.map { LocalDate.parse(it.date) to it.readiness?.toDouble() }, zone),
                "Sleep score" to points(rows.map { LocalDate.parse(it.date) to it.sleepScore?.toDouble() }, zone),
            ),
        )
        return ReportSection(
            ReportSectionKey.OVERVIEW, summary, listOf(table, alertTable).filter { it.rows.isNotEmpty() },
            listOf(chart).filter { c -> c.series.any { it.second.size >= 2 } }, highlights(rows, before, alerts),
        )
    }

    /** One line of the averages table: its numbers, and the same measure over the days before. */
    private class Measure(val label: String, val pick: (TrendDay) -> Double?, val say: (Double) -> String) {
        fun row(rows: List<TrendDay>, before: List<TrendDay>): List<String>? {
            val v = rows.mapNotNull(pick).takeIf { it.isNotEmpty() } ?: return null
            val earlier = before.map(pick).mean()
            return listOf(
                label, say(v.average()), say(v.min()), say(v.max()),
                earlier?.let { say(it) } ?: "–",
                earlier?.let { signed(v.average() - it, say) } ?: "–",
            )
        }
    }

    /** What a first look needs: the resting heart rate and how steady it was, and how many heads-ups the app gave. */
    private fun highlights(rows: List<TrendDay>, before: List<TrendDay>, alerts: List<HealthAlert>): List<String> {
        val rhr = rows.mapNotNull { it.restingHeartRate }
        val earlier = before.avg { it.restingHeartRate }
        return listOfNotNull(
            rhr.takeIf { it.size >= 3 }?.let { v ->
                val spread = deviation(v) ?: 0.0
                val change = earlier?.let { v.average() - it }?.takeIf { abs(it) >= 3.0 }
                "Resting heart rate ${v.average().roundToInt()} bpm, ${if (spread <= 4.0) "steady" else "varied"} (±${spread.roundToInt()})" +
                    (change?.let { ", ${if (it > 0) "up" else "down"} ${abs(it).roundToInt()} on the days before" } ?: "") + "."
            },
            alerts.takeIf { it.isNotEmpty() }?.let { list ->
                val urgent = list.count { it.level == AlertLevel.URGENT }
                "${Say.plural(list.size, "heads-up")} from the app (not diagnoses)" + (if (urgent > 0) ", $urgent of them marked could need care now" else "") + "."
            },
        )
    }

    /** The heads-ups whose spell began in the period, newest first. */
    private suspend fun alertsIn(userId: String, from: LocalDate, to: LocalDate, days: Days): List<HealthAlert> = tolerate(emptyList()) {
        val back = (ChronoUnit.DAYS.between(from, days.today(services.clock())) + 1).toInt().coerceIn(1, 400)
        services.alerts.list(userId, back).alerts.filter { days.dateOf(it.start) in from..to && ReportAlerts.shown(it.kind) }.sortedByDescending { it.start }
    }

    private fun levelText(level: AlertLevel) = when (level) {
        AlertLevel.URGENT -> "Could need care now"
        AlertLevel.DOCTOR -> "Worth telling a doctor"
        AlertLevel.WATCH -> "Worth keeping an eye on"
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val zone = zoneOf(profile)
        val rows = services.trendRows(userId, from, to)
        // The export is everything the person logged, so water stays in it even while it's turned off.
        val daily = listOf(
            listOf(
                "date", "readiness", "sleep_score", "activity_score", "steps", "active_kcal", "resting_hr", "hrv_ms", "sleep_min", "deep_min",
                "rem_min", "spo2", "temperature_deviation_c", "weight_kg", "body_fat_pct", "kcal_eaten", "protein_g", "carbs_g", "fat_g",
            ) + listOf("water_ml", "workouts", "workout_min") + NUTRIENT_COLUMNS,
        ) + rows.map { d ->
            listOf(
                d.date, d.readiness?.toString().orEmpty(), d.sleepScore?.toString().orEmpty(), d.activityScore?.toString().orEmpty(), d.steps?.toString().orEmpty(),
                Csv.num(d.activeCalories, 0), Csv.num(d.restingHeartRate, 1), Csv.num(d.hrv, 1), d.sleepMinutes?.toString().orEmpty(), d.deepMinutes?.toString().orEmpty(),
                d.remMinutes?.toString().orEmpty(), Csv.num(d.spo2, 1), Csv.num(d.temperatureDeviation, 2), Csv.num(d.weightKg, 2), Csv.num(d.bodyFat, 1),
                Csv.num(d.calories, 0), Csv.num(d.protein, 1), Csv.num(d.carbs, 1), Csv.num(d.fat, 1),
            ) + listOf(d.waterMl?.toString().orEmpty(), d.workouts.toString(), d.workoutMinutes.toString()) +
                nutrientCells(d.fiber, d.sugar, d.saturatedFat, d.sodiumMg, d.micros)
        }
        val samples = services.records.samples(userId, zone.start(from), zone.end(to))
        val sampleRows = listOf(listOf("metric", "start", "end", "value", "unit", "source")) + samples.map {
            listOf(it.metric.name, Csv.iso(it.start, zone.zone), Csv.iso(it.end, zone.zone), Csv.num(it.value, 3), it.metric.unit, it.deviceName)
        }
        val checkIns = services.checkIns.range(userId, from, to).values.sortedBy { it.date }
        val checkInRows = listOf(listOf("date", "mood", "energy", "stress", "soreness", "tags", "note")) + checkIns.map {
            listOf(it.date, it.mood?.toString().orEmpty(), it.energy?.toString().orEmpty(), it.stress?.toString().orEmpty(), it.soreness?.toString().orEmpty(), it.tags.joinToString("; "), it.note.orEmpty())
        }
        return mapOf("daily.csv" to daily, "samples.csv" to sampleRows, "check-ins.csv" to checkInRows)
    }

    override suspend fun fhir(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<JsonObject> {
        val user = services.users.byId(userId) ?: return emptyList()
        val zone = zoneOf(profile).zone
        val rows = services.trendRows(userId, from, to)
        return listOf(Fhir.patient(userId, user.displayName)) + rows.flatMap { d ->
            val date = LocalDate.parse(d.date)
            listOfNotNull(
                d.restingHeartRate?.let {
                    Fhir.observation("rhr-${d.date}", userId, Fhir.Code("40443-4", "Heart rate --resting"), "vital-signs", it, "beats/minute", "/min", date = date, zone = zone)
                },
                d.spo2?.let {
                    Fhir.observation("spo2-${d.date}", userId, Fhir.Code("59408-5", "Oxygen saturation in Arterial blood by Pulse oximetry"), "vital-signs", it, "%", "%", date = date, zone = zone)
                },
            )
        }
    }

    /**
     * The day's check-in, for the timeline. Everyone has it, but it's shared only with Mind, so it
     * carries Mind when that's on (and no feature, so it's the person's own, when it isn't).
     */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        val module = Module.MIND.takeIf { it in profile.modules }
        return services.checkIns.range(userId, from, to).mapNotNull { (date, c) ->
            val detail = Feed.line(
                c.mood?.let { "mood $it of 5" }, c.energy?.let { "energy $it of 5" }, c.stress?.let { "stress $it of 5" },
                c.soreness?.let { "soreness $it of 5" }, Feed.words(c.tags),
            )?.let(Feed::capitalised) ?: c.note?.let { "With a note" } ?: return@mapNotNull null
            TimelineItem(
                Feed.id(TimelineKind.CHECK_IN, date), TimelineKind.CHECK_IN, zone.start(LocalDate.parse(date)), allDay = true,
                title = "Check-in", detail = detail, module = module, page = AppPage.TODAY, ref = date,
            )
        }
    }

    /** MORNING, and READINESS_LOW with it: once a day, when the night is in (or at 10:00). Webhooks only. */
    override suspend fun reminders(userId: String, profile: Profile, from: Long, to: Long): List<com.health.server.platform.Reminder> {
        val zone = zoneOf(profile)
        val now = to - 60_000
        val today = zone.dateOf(now)
        val key = "morning:$today"
        val scheduler = services.platform.scheduler
        if (scheduler.wasSent(userId, key)) return emptyList()
        // By the clock (right on the days the clocks change): nothing after 18:00, and 10:00 without a night.
        if (now >= zone.at(today, LocalTime.of(18, 0))) return emptyList()
        val stats = services.days.stats(userId, today, today, zone).lastOrNull()
        val sleepEnd = stats?.sleep?.end?.takeIf { it <= now && zone.dateOf(it) == today }
        val tenAm = zone.at(today, LocalTime.of(10, 0))
        val eventAt = sleepEnd ?: tenAm.takeIf { now >= it } ?: return emptyList()
        val at = eventAt.coerceIn(from, now)
        val day = services.days.summary(userId, today.toString())
        val readiness = day.readiness?.score
        val data = json(
            "date" to today.toString(), "readiness" to readiness, "readiness_label" to day.readiness?.label, "sleep_score" to day.sleep?.score,
            "sleep_minutes" to day.sleepSummary?.asleepMinutes, "resting_hr" to day.restingHeartRate, "hrv" to day.hrv,
        )
        val title = if (readiness != null) "Good morning: readiness $readiness" else "Good morning"
        val list = mutableListOf(Reminder(key, at, WebhookEvent.MORNING, title, "", title, "", data = data, push = false))
        if (readiness != null && readiness < 60) {
            list += Reminder(
                "readiness-low:$today", at, WebhookEvent.READINESS_LOW, "Readiness is low today ($readiness)", "A gentler day may help.",
                "Readiness is low today ($readiness)", "A gentler day may help.", data = data, push = false,
            )
        }
        return list
    }
}

private class DeviceHooks(private val services: Services) : FeatureHooks {
    override val module: Module? = null

    override suspend fun reminders(userId: String, profile: Profile, from: Long, to: Long): List<Reminder> {
        val zone = zoneOf(profile)
        val now = to - 60_000
        val today = zone.dateOf(now)
        return services.devices.list(userId).filter { it.kind != DeviceKind.MANUAL && it.kind != DeviceKind.FIT_FILE }.flatMap { d ->
            val synced = d.lastSyncAt ?: return@flatMap emptyList()
            val data = json("device" to d.name, "kind" to d.kind.name, "battery" to d.battery, "last_sync" to Csv.iso(synced, zone.zone))
            listOfNotNull(
                d.battery?.takeIf { it <= DeviceBattery.LOW && now - synced < DeviceBattery.FRESH_MS }?.let { battery ->
                    val title = "${d.name} is at $battery%"
                    Reminder("battery:${d.id}:$today", synced.coerceIn(from, now), WebhookEvent.DEVICE_BATTERY_LOW, title, "Time to charge it.", title, "Time to charge it.", data = data, push = false)
                },
                (now - synced).takeIf { it >= 24 * 3_600_000L && it < 7 * 24 * 3_600_000L }?.let {
                    val title = "${d.name} hasn't synced for a day"
                    Reminder("quiet:${d.id}:$synced", (synced + 24 * 3_600_000L).coerceIn(from, now), WebhookEvent.DEVICE_QUIET, title, "", title, "", data = data, push = false)
                },
            )
        }
    }
}

// ---------------------------------------------------------------- Sleep, activity, body, food

private class SleepHooks(private val services: Services) : FeatureHooks {
    override val module = Module.SLEEP

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val week = services.trendRows(userId, from, to)
        val before = services.trendRows(userId, from.minusDays(7), to.minusDays(7))
        val asleep = week.avg { it.sleepMinutes } ?: return null
        val nights = week.count { it.sleepMinutes != null }
        val lines = listOfNotNull(
            "${Say.minutes(asleep)} asleep a night on average (${Say.plural(nights, "night")} recorded)" +
                (Say.change(asleep, before.avg { it.sleepMinutes }, { Say.minutes(it) }, 10.0)?.let { ", $it" } ?: "") + ".",
            week.avg { it.sleepScore }?.let { s -> "Sleep score ${s.roundToInt()}" + (Say.change(s, before.avg { it.sleepScore }, { "${it.roundToInt()}" }, 1.0)?.let { ", $it" } ?: "") + "." },
            week.avg { it.deepMinutes }?.let { deep -> "Deep sleep ${Say.minutes(deep)} and REM ${Say.minutes(week.avg { it.remMinutes })} a night." },
        )
        val goal = profile.goals.sleepMinutes
        return DigestSection("Sleep", Module.SLEEP, if (asleep >= goal - 30) "good" else "info", lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection? {
        val zone = zoneOf(profile)
        val rows = services.trendRows(userId, from, to)
        val nights = rows.filter { it.sleepMinutes != null }
        if (nights.isEmpty()) return ReportSection(ReportSectionKey.SLEEP, listOf("No nights were recorded in this period."))
        val stats = services.days.stats(userId, from, to, zone)
        val dates = ReportDates(from, to, zone.zone)
        // How long falling asleep took is only known where the device told the stages apart: all zeros is "not measured", not "instantly".
        val latencies = stats.mapNotNull { it.sleep?.latencyMinutes }.takeIf { l -> l.any { it > 0 } }
        val asleep = nights.map { it.sleepMinutes!!.toDouble() }
        val goal = profile.goals.sleepMinutes
        val summary = listOfNotNull(
            "${Say.plural(nights.size, "night")} recorded. Time asleep averaged ${Say.minutes(asleep.average())} " +
                "(from ${Say.minutes(asleep.min())} to ${Say.minutes(asleep.max())}).",
            recordedFrom(firstDayWith(rows) { it.sleepMinutes != null }, from),
            nights.avg { it.deepMinutes }?.let { "Deep sleep averaged ${Say.minutes(it)} and REM ${Say.minutes(nights.avg { n -> n.remMinutes })}." },
            latencies?.let { "Falling asleep took ${Say.minutes(it.average())} on average." },
            "The goal set was ${Say.minutes(goal)} a night.",
        )
        val table = ReportTable(
            "By week", listOf("Week of", "Asleep", "Sleep score", "Deep", "REM"),
            weeklyFrom(
                rows, dates, { it.sleepMinutes != null },
                { w -> Say.minutes(w.avg { it.sleepMinutes }) },
                { w -> w.avg { it.sleepScore }?.roundToInt()?.toString() ?: "–" },
                { w -> Say.minutes(w.avg { it.deepMinutes }) },
                { w -> Say.minutes(w.avg { it.remMinutes }) },
            ),
        ).compact()
        // Bedtimes, in minutes after 6 pm so a night that starts after midnight sits next to one before it.
        val bedtimes = stats.mapNotNull { it.sleep?.start }.map { start ->
            val t = java.time.Instant.ofEpochMilli(start).atZone(zone.zone).toLocalTime().toSecondOfDay() / 60.0
            (if (t < 18 * 60) t + 24 * 60 else t) - 18 * 60
        }
        val highlights = listOfNotNull(
            "Slept ${Say.minutes(asleep.average())} a night on average over ${Say.plural(nights.size, "night")}; the shortest was ${Say.minutes(asleep.min())}.",
            bedtimes.takeIf { it.size >= 5 }?.let { b -> "Bedtime ${consistency(deviation(b) ?: 0.0)} (about ±${Say.minutes(deviation(b) ?: 0.0)} night to night)." },
            "Reached the ${Say.minutes(goal)} goal on ${nights.count { it.sleepMinutes!! >= goal }} of ${nights.size} nights.",
        )
        val chart = ReportChart(
            "Time asleep", "h",
            listOf("Asleep" to points(rows.map { LocalDate.parse(it.date) to it.sleepMinutes?.let { m -> m / 60.0 } }, zone.zone)),
            band = (profile.goals.sleepMinutes / 60.0).let { it..(it + 1.0) },
        )
        return ReportSection(ReportSectionKey.SLEEP, summary, listOf(table).filter { it.rows.isNotEmpty() }, listOf(chart), highlights)
    }

    private fun consistency(spreadMinutes: Double) = when {
        spreadMinutes <= 30 -> "was regular"
        spreadMinutes <= 60 -> "varied a little"
        else -> "varied a lot"
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val zone = zoneOf(profile)
        val stats = services.days.stats(userId, from, to, zone)
        val nights = stats.flatMap { listOfNotNull(it.sleep) + it.naps }.distinctBy { it.start }
        return mapOf(
            "sleep.csv" to listOf(
                listOf("start", "end", "asleep_min", "in_bed_min", "efficiency_pct", "deep_min", "rem_min", "light_min", "awake_min", "latency_min", "lowest_hr", "avg_hr", "avg_hrv_ms", "source"),
            ) + nights.map { s ->
                listOf(
                    Csv.iso(s.start, zone.zone), Csv.iso(s.end, zone.zone), s.asleepMinutes.toString(), s.inBedMinutes.toString(), s.efficiency.toString(),
                    s.deepMinutes.toString(), s.remMinutes.toString(), s.lightMinutes.toString(), s.awakeMinutes.toString(), s.latencyMinutes?.toString().orEmpty(),
                    Csv.num(s.lowestHeartRate, 0), Csv.num(s.avgHeartRate, 0), Csv.num(s.avgHrv, 0), s.source.orEmpty(),
                )
            },
        )
    }

    /** Each day's night (the one that ended that morning) and its naps, as the day works them out. */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        return services.days.stats(userId, from, to, zone).flatMap { day ->
            listOfNotNull(day.sleep?.let { night(it, TimelineKind.SLEEP, profile, zone) }) + day.naps.map { night(it, TimelineKind.NAP, profile, zone) }
        }
    }

    private fun night(s: SleepSummary, kind: TimelineKind, profile: Profile, zone: Days): TimelineItem {
        val score = if (kind == TimelineKind.SLEEP) com.health.server.insights.Scoring.sleep(s, profile.goals, zone.zone)?.score else null
        return TimelineItem(
            id = Feed.id(kind, s.sessionId ?: s.start), kind = kind, at = s.start, end = s.end,
            title = if (kind == TimelineKind.SLEEP) "Sleep" else "Nap",
            detail = Feed.line("${Feed.duration(s.asleepMinutes)} asleep", score?.let { "sleep score $it" }),
            module = Module.SLEEP, page = AppPage.SLEEP, ref = s.sessionId,
        )
    }

    override suspend fun fhir(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<JsonObject> {
        val zone = zoneOf(profile)
        return services.days.stats(userId, from, to, zone).mapNotNull { day ->
            day.sleep?.let { s ->
                Fhir.observation(
                    "sleep-${day.date}", userId, Fhir.Code("93832-4", "Sleep duration"), "activity", s.asleepMinutes / 60.0, "h", "h",
                    date = LocalDate.parse(day.date), zone = zone.zone,
                )
            }
        }
    }
}

private class ActivityHooks(private val services: Services) : FeatureHooks {
    override val module = Module.ACTIVITY

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val week = services.trendRows(userId, from, to)
        val before = services.trendRows(userId, from.minusDays(7), to.minusDays(7))
        val steps = week.avg { it.steps }
        val workouts = week.sumOf { it.workouts }
        if (steps == null && workouts == 0) return null
        val minutes = week.sumOf { it.workoutMinutes }
        val lines = listOfNotNull(
            steps?.let { s -> "${Say.count(s)} steps a day" + (Say.change(s, before.avg { it.steps }, { Say.count(it) }, 250.0)?.let { ", $it" } ?: "") + "." },
            if (workouts > 0) "${Say.plural(workouts, "workout")}, ${Say.minutes(minutes)} in all (the goal is ${profile.goals.workoutsPerWeek})." else "No workouts recorded.",
            week.count { (it.steps ?: 0) >= profile.goals.steps }.takeIf { steps != null }?.let { "Step goal reached on $it of 7 days." },
        )
        val good = workouts >= profile.goals.workoutsPerWeek || (steps ?: 0.0) >= profile.goals.steps
        return DigestSection("Activity", Module.ACTIVITY, if (good) "good" else "info", lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val zone = zoneOf(profile)
        val rows = services.trendRows(userId, from, to)
        val workouts = services.records.workouts(userId, zone.start(from), zone.end(to))
        val dates = ReportDates(from, to, zone.zone)
        val goal = profile.goals.steps
        val stepDays = rows.filter { it.steps != null }
        val active = { d: TrendDay -> d.steps != null || d.activeCalories != null || d.workouts > 0 }
        val summary = listOfNotNull(
            rows.avg { it.steps }?.let { "Steps averaged ${Say.count(it)} a day; the goal was ${Say.count(goal)}." },
            recordedFrom(firstDayWith(rows, active), from),
            "${Say.plural(workouts.size, "workout")} in this period, ${Say.minutes(workouts.sumOf { (it.end - it.start) / 60_000.0 })} in all.",
        )
        val weeks = ReportTable(
            "By week", listOf("Week of", "Steps a day", "Active kcal a day", "Workouts"),
            weeklyFrom(rows, dates, active, { w -> Say.count(w.avg { it.steps }) }, { w -> Say.count(w.avg { it.activeCalories }) }, { w -> w.sumOf { it.workouts }.toString() }),
        ).compact()
        val list = ReportTable(
            "Workouts", listOf("Date", "What", "Time", "Distance", "Effort"),
            workouts.sortedBy { it.start }.takeLast(60).map { w ->
                listOf(
                    dates.day(w.start), w.name ?: w.type.label, Say.minutes((w.end - w.start) / 60_000.0),
                    w.distanceM?.let { d -> if (profile.units == com.health.api.Units.IMPERIAL) "${Say.number(d / 1609.344)} mi" else "${Say.number(d / 1000)} km" } ?: "",
                    w.effort?.let { "$it/10" }.orEmpty(),
                )
            },
        ).compact(keep = 3)
        val chart = ReportChart("Steps", "", listOf("Steps" to points(rows.map { LocalDate.parse(it.date) to it.steps?.toDouble() }, zone.zone)))
        val highlights = listOfNotNull(
            rows.avg { it.steps }?.let { s ->
                "Steps ${Say.count(s)} a day on average against a goal of ${Say.count(goal)}; the goal was reached on ${stepDays.count { it.steps!! >= goal }} of ${stepDays.size} days."
            },
            workouts.takeIf { it.isNotEmpty() }?.let { "${Say.plural(it.size, "workout")}, ${Say.minutes(it.sumOf { w -> (w.end - w.start) / 60_000.0 })} in all." },
        )
        return ReportSection(ReportSectionKey.ACTIVITY, summary, listOfNotNull(weeks.takeIf { it.rows.isNotEmpty() }, list.takeIf { it.rows.isNotEmpty() }), listOf(chart), highlights)
    }

    /** Each workout, recorded or entered. */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        return services.records.workouts(userId, zone.start(from), zone.end(to)).map { w ->
            val distance = w.distanceM?.takeIf { it > 0 }?.let { d -> if (profile.units == Units.IMPERIAL) "${Say.number(d / 1609.344)} mi" else "${Say.number(d / 1000)} km" }
            TimelineItem(
                id = Feed.id(TimelineKind.WORKOUT, w.id ?: w.start), kind = TimelineKind.WORKOUT, at = w.start, end = w.end,
                title = w.name?.trim()?.ifEmpty { null } ?: w.type.label,
                detail = Feed.line(Feed.duration(((w.end - w.start) / 60_000).toInt()), distance, w.avgHeartRate?.let { "average ${it.roundToInt()} bpm" }),
                module = Module.ACTIVITY, page = AppPage.ACTIVITY, ref = w.id,
            )
        }
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val zone = zoneOf(profile)
        val workouts = services.records.workouts(userId, zone.start(from), zone.end(to))
        return mapOf(
            "workouts.csv" to listOf(listOf("start", "end", "type", "name", "distance_m", "active_kcal", "avg_hr", "max_hr", "steps", "effort", "note", "source")) +
                workouts.map { w ->
                    listOf(
                        Csv.iso(w.start, zone.zone), Csv.iso(w.end, zone.zone), w.type.name, w.name.orEmpty(), Csv.num(w.distanceM, 0), Csv.num(w.activeCalories, 0),
                        Csv.num(w.avgHeartRate, 0), Csv.num(w.maxHeartRate, 0), w.steps?.toString().orEmpty(), w.effort?.toString().orEmpty(), w.note.orEmpty(), w.source.orEmpty(),
                    )
                },
        )
    }

    override suspend fun fhir(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<JsonObject> {
        val zone = zoneOf(profile).zone
        return services.trendRows(userId, from, to).mapNotNull { d ->
            d.steps?.let {
                Fhir.observation("steps-${d.date}", userId, Fhir.Code("41950-7", "Number of steps in 24 hour Measured"), "activity", it.toDouble(), "steps", "{steps}/(24.h)", date = LocalDate.parse(d.date), zone = zone)
            }
        }
    }
}

private class BodyHooks(private val services: Services) : FeatureHooks {
    override val module = Module.BODY

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val weights = services.trendRows(userId, from, to).mapNotNull { it.weightKg }
        if (weights.isEmpty()) return null
        val last = weights.last()
        val line = if (weights.size >= 2) {
            val change = last - weights.first()
            "Weight ${Say.weight(last, profile.units)}, " + when {
                kotlin.math.abs(change) < 0.15 -> "steady over the week."
                change > 0 -> "up ${Say.weight(change, profile.units)} over the week."
                else -> "down ${Say.weight(-change, profile.units)} over the week."
            }
        } else "Weight ${Say.weight(last, profile.units)}."
        return DigestSection("Body", Module.BODY, "info", listOf(line))
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val zone = zoneOf(profile)
        val rows = services.trendRows(userId, from, to).filter { it.weightKg != null }
        if (rows.isEmpty()) return ReportSection(ReportSectionKey.BODY, listOf("No weights were recorded in this period."))
        val first = rows.first().weightKg!!
        val last = rows.last().weightKg!!
        val summary = listOfNotNull(
            "${Say.plural(rows.size, "weigh-in")}. From ${Say.weight(first, profile.units)} to ${Say.weight(last, profile.units)} " +
                "(lowest ${Say.weight(rows.minOf { it.weightKg!! }, profile.units)}, highest ${Say.weight(rows.maxOf { it.weightKg!! }, profile.units)}).",
            rows.mapNotNull { it.bodyFat }.takeIf { it.isNotEmpty() }?.let { "Body fat ${Say.number(it.first())}% to ${Say.number(it.last())}%." },
            profile.goals.targetWeightKg?.let { "The target set was ${Say.weight(it, profile.units)}." },
            recordedFrom(LocalDate.parse(rows.first().date), from),
        )
        val chart = ReportChart(
            "Weight", Say.weightUnit(profile.units),
            listOf("Weight" to points(rows.map { LocalDate.parse(it.date) to Say.weightValue(it.weightKg!!, profile.units) }, zone.zone)),
        )
        val change = last - first
        val highlights = listOf(
            if (rows.size == 1) "Weight ${Say.weight(last, profile.units)} (one weigh-in)."
            else "Weight ${Say.weight(last, profile.units)}, " + when {
                kotlin.math.abs(change) < 0.15 -> "about the same as at the start of the period."
                change > 0 -> "up ${Say.weight(change, profile.units)} over the period."
                else -> "down ${Say.weight(-change, profile.units)} over the period."
            },
        )
        return ReportSection(ReportSectionKey.BODY, summary, emptyList(), listOf(chart), highlights)
    }

    /** Each weigh-in, with the body fat measured with it. */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        val samples = services.records.samples(userId, zone.start(from), zone.end(to), listOf(Metric.WEIGHT, Metric.BODY_FAT))
        val fat = samples.filter { it.metric == Metric.BODY_FAT }
        return samples.filter { it.metric == Metric.WEIGHT }.distinctBy { it.start to it.value }.map { s ->
            val bodyFat = fat.firstOrNull { kotlin.math.abs(it.start - s.start) <= 60_000 }?.value
            TimelineItem(
                id = Feed.id(TimelineKind.WEIGHT, s.id), kind = TimelineKind.WEIGHT, at = s.start, title = "Weight",
                detail = Feed.line(Say.weight(s.value, profile.units), bodyFat?.let { "${Say.number(it)}% body fat" }),
                module = Module.BODY, page = AppPage.BODY, ref = s.id.toString(),
            )
        }
    }

    override suspend fun fhir(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<JsonObject> {
        val zone = zoneOf(profile)
        val samples = services.records.samples(userId, zone.start(from), zone.end(to), listOf(com.health.api.Metric.WEIGHT, com.health.api.Metric.BODY_FAT))
        return samples.map { s ->
            if (s.metric == com.health.api.Metric.WEIGHT) {
                Fhir.observation("weight-${s.id}", userId, Fhir.Code("29463-7", "Body weight"), "vital-signs", s.value, "kg", "kg", at = s.start, zone = zone.zone)
            } else {
                Fhir.observation("bodyfat-${s.id}", userId, Fhir.Code("41982-0", "Percentage of body fat Measured"), "vital-signs", s.value, "%", "%", at = s.start, zone = zone.zone)
            }
        }
    }
}

private class NutritionHooks(private val services: Services) : FeatureHooks {
    override val module = Module.NUTRITION

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val week = services.trendRows(userId, from, to)
        val logged = week.filter { (it.calories ?: 0.0) > 0 }
        val shown = services.days.showsWater(userId)
        val water = week.avg { it.waterMl?.takeIf { ml -> ml > 0 } }?.takeIf { shown }
        if (logged.isEmpty() && water == null) return null
        val lines = listOfNotNull(
            logged.takeIf { it.isNotEmpty() }?.let { days ->
                "Food logged on ${days.size} of 7 days: ${Say.count(days.avg { it.calories })} kcal and ${Say.count(days.avg { it.protein })} g of protein a day."
            },
            water?.let { "$WATER_LINE${Say.count(it)} ml a day (the goal is ${Say.count(profile.goals.waterMl)})." },
        )
        return DigestSection(if (shown) FOOD_AND_WATER else "Food", Module.NUTRITION, "info", lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val rows = services.trendRows(userId, from, to)
        val logged = rows.filter { (it.calories ?: 0.0) > 0 }
        val water = services.days.showsWater(userId)
        val dates = ReportDates(from, to, zoneOf(profile).zone)
        val eaten = { d: TrendDay -> (d.calories ?: 0.0) > 0 }
        val summary = if (logged.isEmpty()) listOf("No food was logged in this period.") else listOfNotNull(
            "Food was logged on ${logged.size} of ${rows.size} days. On those days: ${Say.count(logged.avg { it.calories })} kcal, " +
                "${Say.count(logged.avg { it.protein })} g protein, ${Say.count(logged.avg { it.carbs })} g carbohydrate and ${Say.count(logged.avg { it.fat })} g fat on average.",
            recordedFrom(firstDayWith(rows, eaten), from),
        ) + listOfNotNull(rows.avg { it.waterMl?.takeIf { ml -> ml > 0 } }?.takeIf { water }?.let { "Water averaged ${Say.count(it)} ml a day where logged." })
        // The share of calories from ultra-processed foods (NOVA group 4), where it shows for the person.
        val processing = if (logged.isNotEmpty() && com.health.server.food.processingShown(services, userId)) {
            services.foods.entries(userId, from, to).groupBy { it.date }.mapValues { (_, list) -> com.health.server.food.Nova.share(list) }
        } else {
            null
        }
        val processedTotal = processing?.values?.fold(com.health.api.ProcessedShare()) { a, b -> a + b }
        val processedLine = processedTotal?.let { com.health.server.food.Nova.say(it) }?.let { "Across the period, $it." }
        val highlights = listOfNotNull(
            logged.takeIf { it.isNotEmpty() }?.let { "Food logged on ${logged.size} of ${rows.size} days; ${Say.count(logged.avg { d -> d.calories })} kcal on an average day logged." },
            processedTotal?.let { com.health.server.food.Nova.say(it) }?.replaceFirstChar { it.uppercase() },
        )
        val waterColumn: (List<TrendDay>) -> String = { w -> Say.count(w.avg { it.waterMl?.takeIf { ml -> ml > 0 } }) }
        val processedColumn: (List<TrendDay>) -> String = { w ->
            val share = w.mapNotNull { processing?.get(it.date) }.fold(com.health.api.ProcessedShare()) { a, b -> a + b }.ultraShare
            share?.let { "${Math.round(it * 100)}%" } ?: "–"
        }
        val columns = listOf<(List<TrendDay>) -> String>(
            { w -> Say.count(w.filter { (it.calories ?: 0.0) > 0 }.avg { it.calories }) },
            { w -> Say.count(w.filter { (it.calories ?: 0.0) > 0 }.avg { it.protein }) },
            { w -> Say.count(w.filter { (it.calories ?: 0.0) > 0 }.avg { it.carbs }) },
            { w -> Say.count(w.filter { (it.calories ?: 0.0) > 0 }.avg { it.fat }) },
        ) + listOfNotNull(waterColumn.takeIf { water }, processedColumn.takeIf { processedLine != null })
        val table = ReportTable(
            "By week",
            listOf("Week of", "kcal", "Protein (g)", "Carbs (g)", "Fat (g)") + listOfNotNull("Water (ml)".takeIf { water }, "Ultra-processed".takeIf { processedLine != null }),
            weeklyFrom(rows, dates, eaten, *columns.toTypedArray()),
            note = "Ultra-processed: the share of the calories whose processing could be told (NOVA group 4).".takeIf { processedLine != null },
        ).compact()
        return ReportSection(ReportSectionKey.NUTRITION, summary + listOfNotNull(processedLine), listOf(table).filter { logged.isNotEmpty() && it.rows.isNotEmpty() }, emptyList(), highlights)
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val food = services.foods.entries(userId, from, to)
        val zone = zoneOf(profile).zone
        val files = mapOf(
            // Vitamins, minerals and the finer fats after the rest: empty where the food didn't carry them.
            "food.csv" to listOf(listOf("date", "meal", "name", "brand", "servings", "serving", "kcal", "protein_g", "carbs_g", "fat_g", "fiber_g", "sugar_g") + NUTRIENT_COLUMNS.drop(2) + listOf("nova_group", "nova_from")) +
                food.map { e ->
                    val n = e.nutrients
                    listOf(
                        e.date, e.meal.name, e.name, e.brand.orEmpty(), Csv.num(e.servings), e.serving, Csv.num(n.calories, 0), Csv.num(n.protein, 1),
                        Csv.num(n.carbs, 1), Csv.num(n.fat, 1), Csv.num(n.fiber, 1), Csv.num(n.sugar, 1),
                    ) + nutrientCells(n.fiber, n.sugar, n.saturatedFat, n.sodiumMg, n.micros).drop(2) +
                        listOf(e.processing?.nova?.toString().orEmpty(), e.processingFrom?.name?.lowercase().orEmpty())
                },
        )
        // Water that was logged is exported even while it's turned off: the export is everything.
        val water = services.db.tx {
            query("SELECT date, ml, at FROM water WHERE user_id = ? AND date >= ? AND date <= ? ORDER BY at", userId, from.toString(), to.toString()) {
                Triple(it.string("date"), it.int("ml"), it.long("at"))
            }
        }
        return files + ("water.csv" to listOf(listOf("date", "at", "ml")) + water.map { (date, ml, at) -> listOf(date, Csv.iso(at, zone), ml.toString()) })
    }

    /**
     * Each meal as one item (what was eaten, the meal and, unless numbers about food are off for
     * the person, its calories), and water (while it's on). A meal is at its first food logged that day.
     */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        val numbers = services.suggestions.numbers(userId)
        val showsWater = services.days.showsWater(userId)
        return dates(from, to).flatMap { date ->
            val (entries, water) = services.foods.day(userId, date)
            val start = zone.start(date)
            val end = zone.end(date)
            val meals = entries.groupBy { it.meal }.map { (meal, list) ->
                val at = list.mapNotNull { it.loggedAt }.filter { it in start until end }.minOrNull() ?: zone.at(date, MEAL_TIMES.getValue(meal))
                TimelineItem(
                    id = Feed.id(TimelineKind.MEAL, "$date:${meal.name}"), kind = TimelineKind.MEAL, at = at,
                    title = Feed.capitalised(Feed.words(list.map { it.name }) ?: meal.label),
                    detail = Feed.line(meal.label, "${Say.count(list.sumOf { it.nutrients.calories })} kcal".takeIf { numbers }),
                    module = Module.NUTRITION, page = AppPage.FOOD,
                )
            }
            val glasses = if (!showsWater) emptyList() else water.map { w ->
                TimelineItem(
                    id = Feed.id(TimelineKind.DRINK, "water:${w.id}"), kind = TimelineKind.DRINK, at = w.at ?: start, title = "Water",
                    detail = "${Say.count(w.ml)} ml", module = Module.NUTRITION, page = AppPage.FOOD, ref = w.id,
                )
            }
            meals + glasses
        }
    }

    /** Food so far today, with the meal it is now to add to: against the day's target, unless numbers about food are off. */
    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        val zone = zoneOf(profile)
        val today = zone.dateOf(at)
        val (entries, _) = services.foods.day(userId, today)
        val numbers = services.suggestions.numbers(userId)
        val meal = com.health.server.food.Suggestions.mealAt(java.time.Instant.ofEpochMilli(at).atZone(zone.zone).toLocalTime())
        val target = if (numbers) services.days.nutritionFor(userId, today).first.calories.takeIf { it > 0 } else null
        val eaten = entries.sumOf { it.nutrients.calories }
        val logged = Meal.entries.filter { m -> entries.any { it.meal == m } }
        val detail = when {
            entries.isEmpty() -> "Nothing logged yet"
            target != null -> "${Say.count(eaten)} of ${Say.count(target)} kcal"
            else -> Feed.capitalised(Feed.words(logged.map { it.label.lowercase() }, 4)!!) + " logged"
        }
        return listOf(
            NowItem(
                id = "food:$today", kind = NowKind.FOOD_TODAY, title = "Food today", detail = detail,
                progress = target?.let { (eaten / it).coerceIn(0.0, 1.0) },
                module = Module.NUTRITION, page = AppPage.FOOD,
                action = NowAction("Add", NowAction.FOOD_ADD, mapOf("meal" to meal.name, "date" to today.toString())),
                priority = 30,
            ),
        )
    }
}

/** When a meal is, for one logged on another day (so its time says nothing about the meal). */
private val MEAL_TIMES = mapOf(
    Meal.BREAKFAST to LocalTime.of(8, 0), Meal.LUNCH to LocalTime.of(12, 30), Meal.SNACK to LocalTime.of(15, 0), Meal.DINNER to LocalTime.of(18, 30),
)

/** Fibre, sugar, saturated fat, sodium and each micronutrient, as CSV columns ("iron_mg", "vitamin_d_ug"). */
internal val NUTRIENT_COLUMNS: List<String> =
    listOf("fiber_g", "sugar_g", "saturated_fat_g", "sodium_mg") + com.health.api.Micronutrient.entries.map { com.health.server.food.Micros.column(it) }

/** The cells for [NUTRIENT_COLUMNS]: empty where nothing logged carried that nutrient. */
internal fun nutrientCells(fiber: Double?, sugar: Double?, saturatedFat: Double?, sodiumMg: Double?, micros: Map<com.health.api.Micronutrient, Double>): List<String> =
    listOf(Csv.num(fiber, 1), Csv.num(sugar, 1), Csv.num(saturatedFat, 1), Csv.num(sodiumMg, 0)) +
        com.health.api.Micronutrient.entries.map { Csv.num(micros[it], 3) }

/** Food's digest section title with water, and how its water line starts, so a kept digest can lose them. */
private const val FOOD_AND_WATER = "Food and water"
private const val WATER_LINE = "Water "

/** A digest kept from before water was turned off, without its water line (the section is just "Food"). */
internal fun withoutWater(digest: com.health.api.Digest): com.health.api.Digest = digest.copy(
    sections = digest.sections.mapNotNull { s ->
        if (s.module != Module.NUTRITION || s.title != FOOD_AND_WATER) return@mapNotNull s
        s.copy(title = "Food", lines = s.lines.filterNot { it.startsWith(WATER_LINE) }).takeIf { it.lines.isNotEmpty() }
    },
)

// ---------------------------------------------------------------- Mind, cycle, bladder and bowel

private class MindHooks(private val services: Services) : FeatureHooks {
    override val module = Module.MIND

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val week = services.trendRows(userId, from, to)
        val before = services.trendRows(userId, from.minusDays(7), to.minusDays(7))
        val mood = week.avg { it.mood }
        val calm = week.sumOf { it.mindfulMinutes ?: 0.0 }
        if (mood == null && calm == 0.0) return null
        val lines = listOfNotNull(
            mood?.let { m -> "Mood averaged ${Say.number(m)} of 5" + (Say.change(m, before.avg { it.mood }, { Say.number(it) }, 0.2)?.let { ", $it" } ?: "") + "." },
            calm.takeIf { it > 0 }?.let { "${Say.minutes(it)} of calm practice." },
        )
        return DigestSection("Mind", Module.MIND, if ((mood ?: 3.0) < 2.5) "warn" else "info", lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val zone = zoneOf(profile)
        val rows = services.trendRows(userId, from, to)
        val results = services.entries.list(userId, EntryKind.SCREENER, from, to, ScreenerResult.serializer()).map { it.value }
        val sessions = services.entries.list(userId, EntryKind.MINDFUL, from, to, MindfulnessSession.serializer()).map { it.value }
        val summary = listOfNotNull(
            rows.avg { it.mood }?.let { "Mood (1 very low to 5 great) averaged ${Say.number(it)} on ${rows.count { r -> r.mood != null }} days." },
            rows.avg { it.anxiety }?.let { "Anxiety (1 to 5) averaged ${Say.number(it)}." },
            sessions.takeIf { it.isNotEmpty() }?.let { "${Say.plural(it.size, "calm practice session")}, ${Say.minutes(it.sumOf { s -> s.minutes })} in all." },
            "Questionnaire scores are a snapshot, not a diagnosis.".takeIf { results.isNotEmpty() },
        ).ifEmpty { listOf("Nothing was logged in this period.") }
        val dates = ReportDates(from, to, zone.zone)
        val table = ReportTable(
            "Questionnaires", listOf("Date", "Questionnaire", "Score", "Band"),
            results.sortedBy { it.at }.map { r -> listOf(dates.day(r.at), r.screener.label(), r.score.toString(), r.severity) },
        )
        val chart = ReportChart("Mood", "of 5", listOf("Mood" to points(rows.map { LocalDate.parse(it.date) to it.mood }, zone.zone)))
        val moods = rows.mapNotNull { it.mood }
        val highlights = listOfNotNull(
            moods.takeIf { it.isNotEmpty() }?.let { m -> "Mood averaged ${Say.number(m.average())} of 5 on ${Say.plural(m.size, "day")} (lowest day ${Say.number(m.min())}, highest ${Say.number(m.max())})." },
            rows.avg { it.anxiety }?.let { "Anxiety averaged ${Say.number(it)} of 5." },
        )
        return ReportSection(ReportSectionKey.MIND, summary, listOf(table).filter { it.rows.isNotEmpty() }, listOf(chart).filter { it.series[0].second.size >= 2 }, highlights)
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val zone = zoneOf(profile).zone
        val moods = services.entries.list(userId, EntryKind.MOOD, from, to, MoodEntry.serializer()).map { it.value }
        val results = services.entries.list(userId, EntryKind.SCREENER, from, to, ScreenerResult.serializer()).map { it.value }
        val sessions = services.entries.list(userId, EntryKind.MINDFUL, from, to, MindfulnessSession.serializer()).map { it.value }
        val journal = services.entries.list(userId, EntryKind.JOURNAL, from, to, JournalEntry.serializer()).map { it.value }
        return mapOf(
            "moods.csv" to listOf(listOf("at", "mood", "energy", "anxiety", "feelings", "context", "note")) + moods.map {
                listOf(Csv.iso(it.at, zone), it.mood.toString(), it.energy?.toString().orEmpty(), it.anxiety?.toString().orEmpty(), it.feelings.joinToString("; "), it.context.joinToString("; "), it.note.orEmpty())
            },
            "questionnaires.csv" to listOf(listOf("at", "questionnaire", "score", "band", "answers")) + results.map {
                listOf(Csv.iso(it.at, zone), it.screener.name, it.score.toString(), it.severity, it.answers.joinToString(" "))
            },
            "calm-practice.csv" to listOf(listOf("at", "kind", "minutes", "mood_before", "mood_after", "note")) + sessions.map {
                listOf(Csv.iso(it.at, zone), it.kind, Csv.num(it.minutes, 1), it.moodBefore?.toString().orEmpty(), it.moodAfter?.toString().orEmpty(), it.note.orEmpty())
            },
            "journal.csv" to listOf(listOf("at", "kind", "title", "text", "gratitude", "situation", "thought", "balanced_thought")) + journal.map {
                listOf(Csv.iso(it.at, zone), it.kind.name, it.title.orEmpty(), it.text, it.gratitude.joinToString("; "), it.thought?.situation.orEmpty(), it.thought?.thought.orEmpty(), it.thought?.balancedThought.orEmpty())
            },
        )
    }

    /**
     * Moods, calm practice and journal entries (by kind only, never what was written). With Mind's
     * energy budget and without Autism & ADHD (which shows the same days itself), the day's energy.
     */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        val moods = services.entries.list(userId, EntryKind.MOOD, from, to, MoodEntry.serializer()).map { s ->
            TimelineItem(
                Feed.id(TimelineKind.MOOD, s.id), TimelineKind.MOOD, s.value.at, title = "Mood",
                detail = Feed.line(MOOD_WORDS.getOrNull(s.value.mood - 1), Feed.words(s.value.feelings)),
                module = Module.MIND, page = AppPage.MIND, ref = s.id,
            )
        }
        val calm = services.entries.list(userId, EntryKind.MINDFUL, from, to, MindfulnessSession.serializer()).map { s ->
            TimelineItem(
                Feed.id(TimelineKind.CALM, s.id), TimelineKind.CALM, s.value.at, end = s.value.at + (s.value.minutes * 60_000).toLong(),
                title = CALM_NAMES[s.value.kind] ?: Feed.capitalised(s.value.kind.replace('-', ' ')),
                detail = Feed.duration(s.value.minutes.roundToInt()), module = Module.MIND, page = AppPage.MIND, ref = s.id,
            )
        }
        val journal = services.entries.list(userId, EntryKind.JOURNAL, from, to, JournalEntry.serializer()).map { s ->
            TimelineItem(Feed.id(TimelineKind.JOURNAL, s.id), TimelineKind.JOURNAL, s.value.at, title = s.value.kind.label, module = Module.MIND, page = AppPage.MIND, ref = s.id)
        }
        val energy = if (energyBudget(userId, profile)) {
            dates(from, to).mapNotNull { d -> services.neuro.energyOn(userId, d)?.let { Feed.energy(it, d, zone, Module.MIND, AppPage.MIND) } }
        } else {
            emptyList()
        }
        return moods + calm + journal + energy
    }

    /** Mind's energy budget for today (only without Autism & ADHD, which offers its own). */
    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        if (!energyBudget(userId, profile)) return emptyList()
        val today = zoneOf(profile).dateOf(at)
        return listOf(Feed.energyNow(services.neuro.energyOn(userId, today), today, Module.MIND, AppPage.MIND))
    }

    private suspend fun energyBudget(userId: String, profile: Profile) =
        Module.NEURO !in profile.modules && services.conditions.shows(userId, com.health.api.Fields.MIND_ENERGY_BUDGET)

    override suspend fun fhir(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<JsonObject> {
        val zone = zoneOf(profile).zone
        return services.entries.list(userId, EntryKind.SCREENER, from, to, ScreenerResult.serializer()).map { stored ->
            val r = stored.value
            val code = when (r.screener) {
                Screener.PHQ9 -> Fhir.Code("44261-6", "Patient Health Questionnaire 9 item (PHQ-9) total score [Reported]")
                Screener.GAD7 -> Fhir.Code("70274-6", "Generalized anxiety disorder 7 item (GAD-7) total score [Reported.PHQ]")
                else -> Fhir.Code(null, r.screener.label())
            }
            Fhir.observation("screener-${stored.id}", userId, code, "survey", r.score.toDouble(), "{score}", "{score}", at = r.at, zone = zone)
        }
    }
}

/** Mood 1 to 5, in words (as the apps say it). */
private val MOOD_WORDS = listOf("Very low", "Low", "Okay", "Good", "Great")

/** The calm practices the apps offer, by name. */
private val CALM_NAMES = mapOf(
    "box-breathing" to "Box breathing", "breathing-478" to "4-7-8 breathing", "coherent-breathing" to "Coherent breathing",
    "grounding" to "Grounding", "meditation" to "Meditation", "body-scan" to "Body scan",
)

private fun Screener.label() = when (this) {
    Screener.PHQ9 -> "PHQ-9"
    Screener.GAD7 -> "GAD-7"
    else -> "Edinburgh (EPDS)"
}

private class CycleHooks(private val services: Services) : FeatureHooks {
    override val module = Module.CYCLE

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val overview = runCatching { services.modules.cycle.overview(userId, 12, to) }.getOrNull() ?: return null
        val periodDays = overview.days.count { d -> d.flow != null && d.flow != com.health.api.Flow.SPOTTING && LocalDate.parse(d.date) in from..to }
        val lines = listOfNotNull(
            "${Say.plural(periodDays, "period day")} this week.".takeIf { periodDays > 0 },
            overview.prediction?.let { p -> "Next period likely around ${Say.shortDate(LocalDate.parse(p.nextPeriod))} (an estimate)." },
        )
        return lines.takeIf { it.isNotEmpty() }?.let { DigestSection("Cycle", Module.CYCLE, "info", it) }
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val overview = services.modules.cycle.overview(userId, (ChronoUnit.MONTHS.between(from, to) + 2).toInt().coerceIn(3, 120), to)
        val cycles = overview.cycles.filter { LocalDate.parse(it.start) in from..to }
        val summary = listOfNotNull(
            overview.averageCycle?.let { "Cycles averaged ${it.roundToInt()} days" + (overview.variation?.let { v -> ", varying by about ${Say.number(v)} days" } ?: "") + "." },
            overview.averagePeriod?.let { "Periods averaged ${it.roundToInt()} days." },
            overview.prediction?.let { p -> "Next period likely between ${Say.shortDate(LocalDate.parse(p.earliest))} and ${Say.shortDate(LocalDate.parse(p.latest))} (${p.confidence} confidence)." },
            overview.caveat,
        )
        val dates = ReportDates.of(profile.timezone, from, to)
        val table = ReportTable(
            "Cycles", listOf("Started", "Length", "Period", "Temperature rise"),
            cycles.map { c -> listOf(dates.day(c.start), c.length?.let { "$it days" } ?: "Current", "${c.periodLength} days", c.ovulation?.let { dates.day(it) }.orEmpty()) },
        ).compact()
        val highlights = listOfNotNull(
            overview.averageCycle?.let { "Cycles typically ${it.roundToInt()} days" + (overview.variation?.let { v -> ", varying by about ${Say.number(v)} days" } ?: "") + "." },
            overview.averagePeriod?.let { "Periods typically ${it.roundToInt()} days." },
        )
        val symptoms = overview.days.filter { LocalDate.parse(it.date) in from..to }.flatMap { it.symptoms }.groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.take(10)
        val symptomTable = ReportTable("Symptoms logged", listOf("Symptom", "Days"), symptoms.map { listOf(it.key, it.value.toString()) })
        return ReportSection(ReportSectionKey.CYCLE, summary, listOf(table, symptomTable).filter { it.rows.isNotEmpty() }, emptyList(), highlights)
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val days = services.modules.cycle.logged(userId, from, to)
        return mapOf(
            "cycle.csv" to listOf(listOf("date", "flow", "symptoms", "pain", "mucus", "ovulation_test", "temperature_c", "note")) + days.map { d: CycleDay ->
                listOf(d.date, d.flow?.name.orEmpty(), d.symptoms.joinToString("; "), d.pain?.toString().orEmpty(), d.mucus?.name.orEmpty(), d.ovulationTest?.name.orEmpty(), Csv.num(d.temperature, 2), d.note.orEmpty())
            },
        )
    }
}

private class ContinenceHooks(private val services: Services) : FeatureHooks {
    override val module = Module.CONTINENCE

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val week = services.trendRows(userId, from, to).filter { it.voids != null || it.leaks != null }
        if (week.isEmpty()) return null
        val before = services.trendRows(userId, from.minusDays(7), to.minusDays(7)).filter { it.voids != null || it.leaks != null }
        val leaks = week.sumOf { it.leaks ?: 0 }
        val lines = listOfNotNull(
            week.avg { it.voids }?.let { "${Say.number(it)} toilet trips a day, ${Say.number(week.avg { d -> d.nightVoids } ?: 0.0)} of them at night." },
            "${Say.plural(leaks, "leak")} this week" + (before.takeIf { it.isNotEmpty() }?.sumOf { it.leaks ?: 0 }?.let { ", against $it the week before" } ?: "") + ".",
        )
        return DigestSection("Bladder and bowel", Module.CONTINENCE, "info", lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val zone = zoneOf(profile)
        val days = services.modules.continence.daysOf(userId, from, to).filterValues { it.voids + it.leaks + it.bowel + it.pads > 0 }
        if (days.isEmpty()) return ReportSection(ReportSectionKey.CONTINENCE, listOf("Nothing was logged in this period."))
        val entries = services.entries.list(userId, EntryKind.CONTINENCE, from, to, ContinenceEntry.serializer()).map { it.value }
        val triggers = entries.filter { it.kind == com.health.api.ContinenceKind.LEAK }.flatMap { it.triggers }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        val list = days.values.toList()
        val summary = listOfNotNull(
            "${Say.plural(days.size, "day")} logged. On those days: ${Say.number(list.map { it.voids }.average())} toilet trips " +
                "(${Say.number(list.map { it.nightVoids }.average())} at night), ${Say.number(list.map { it.leaks }.average())} leaks and " +
                "${Say.number(list.map { it.bowel }.average())} bowel movements a day.",
            list.mapNotNull { it.voidedMl }.takeIf { it.isNotEmpty() }?.let { "Measured volume averaged ${it.average().roundToInt()} ml a day where recorded." },
            triggers.takeIf { it.isNotEmpty() }?.let { t -> "Leaks came most with: " + t.take(5).joinToString(", ") { "${it.key} (${it.value})" } + "." },
        )
        // What was drunk comes from water tracking: left out while it's turned off.
        val water = services.days.showsWater(userId)
        val dates = ReportDates(from, to, zone.zone)
        val table = ReportTable(
            "By day", listOf("Date", "Trips", "At night", "Leaks", "Bowel") + listOfNotNull("Fluid (ml)".takeIf { water }),
            days.toSortedMap().entries.toList().takeLast(31).map { (d, c) ->
                listOf(dates.day(d), c.voids.toString(), c.nightVoids.toString(), c.leaks.toString(), c.bowel.toString()) + listOfNotNull(c.fluidMl.toString().takeIf { water })
            },
        )
        val weeks = ((ChronoUnit.DAYS.between(from, to) + 1) / 7.0).coerceAtLeast(1.0)
        val totalLeaks = list.sumOf { it.leaks }
        val highlights = listOf(
            "${Say.number(totalLeaks / weeks)} leaks a week on average (${Say.plural(totalLeaks, "leak")} in all), and ${Say.number(list.map { it.voids }.average())} toilet trips a day on the days logged.",
        )
        val chart = ReportChart(
            "Toilet trips and leaks", "a day",
            listOf(
                "Trips" to points(days.entries.map { it.key to it.value.voids.toDouble() }, zone.zone),
                "Leaks" to points(days.entries.map { it.key to it.value.leaks.toDouble() }, zone.zone),
            ),
        )
        return ReportSection(ReportSectionKey.CONTINENCE, summary, listOf(table), listOf(chart).filter { days.size >= 2 }, highlights)
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val zone = zoneOf(profile).zone
        val entries = services.entries.list(userId, EntryKind.CONTINENCE, from, to, ContinenceEntry.serializer()).map { it.value }
        return mapOf(
            "bladder-bowel.csv" to listOf(listOf("at", "kind", "volume_ml", "urgency", "leak", "triggers", "bristol", "pain", "blood", "note")) + entries.map { e ->
                listOf(
                    Csv.iso(e.at, zone), e.kind.name, e.volumeMl?.toString().orEmpty(), e.urgency?.toString().orEmpty(), e.leak?.name.orEmpty(), e.triggers.joinToString("; "),
                    e.bristol?.toString().orEmpty(), e.pain.toString(), e.blood.toString(), e.note.orEmpty(),
                )
            },
        )
    }
}

// ---------------------------------------------------------------- Medications

private class MedsHooks(private val services: Services) : FeatureHooks {
    override val module = Module.MEDICATIONS

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val week = services.trendRows(userId, from, to)
        val due = week.sumOf { it.dosesDue ?: 0 }
        if (due == 0) return null
        val taken = week.sumOf { it.dosesTaken ?: 0 }
        val pct = (taken * 100.0 / due).roundToInt()
        val low = services.modules.meds.day(userId, to).lowStock
        val lines = listOfNotNull(
            "$taken of $due scheduled doses taken ($pct%).",
            low.takeIf { it.isNotEmpty() }?.let { "Running low: ${it.joinToString(", ") { m -> m.name }}." },
        )
        return DigestSection("Medications", Module.MEDICATIONS, if (pct >= 90) "good" else "info", lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection {
        val zone = zoneOf(profile)
        val meds = services.modules.meds.list(userId, all = true)
        val rows = services.trendRows(userId, from, to)
        val due = rows.sumOf { it.dosesDue ?: 0 }
        val taken = rows.sumOf { it.dosesTaken ?: 0 }
        // Typed in and from a connected record, each result once: the hormone ones are Hormone therapy's (where it's on).
        val targets = tolerate(emptyList()) { services.hormones.settings(userId).targets }
        val mine = ReportLabs.splitForReport(ReportLabs.inPeriod(services.modules.meds.labs(userId, 3650), zone, from, to), targets, profile.modules).medications
        val tests = ReportLabs.tests(mine, targets)
        val dates = ReportDates(from, to, zone.zone)
        val flagged = tests.filter { it.flag().isNotEmpty() }
        val summary = listOfNotNull(
            "${Say.plural(meds.count { it.active }, "medication")} in use.",
            due.takeIf { it > 0 }?.let { "$taken of $it scheduled doses were marked taken (${(taken * 100.0 / it).roundToInt()}%)." },
            tests.takeIf { it.isNotEmpty() }?.let { "${Say.plural(mine.size, "lab result")} in this period, on ${Say.plural(it.size, "test")}." },
        )
        val medTable = ReportTable(
            "Medications", listOf("Name", "Dose", "How often", "For", "Status"),
            meds.map { m -> listOf(m.name, m.dose.orEmpty(), scheduleText(m.schedule), m.purpose.orEmpty(), if (m.active) "Taking" else "Stopped") },
        ).compact(keep = 2)
        val labTable = ReportLabs.table("Lab results", tests, dates)
        val highlights = listOfNotNull(
            due.takeIf { it > 0 }?.let { "$taken of $it scheduled doses marked taken (${(taken * 100.0 / it).roundToInt()}%); ${it - taken} not marked taken." },
            flagged.takeIf { it.isNotEmpty() }?.let { f -> "Outside the reference range: " + f.take(4).joinToString(", ") { ReportLabs.brief(it) } + (if (f.size > 4) " and ${f.size - 4} more" else "") + "." },
        )
        return ReportSection(
            ReportSectionKey.MEDICATIONS, summary, listOf(medTable, labTable).filter { it.rows.isNotEmpty() }, ReportLabs.charts(tests, 3), highlights,
        )
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val zone = zoneOf(profile).zone
        val meds = services.modules.meds.list(userId, all = true)
        val names = meds.associate { it.id to it.name }
        val doses = services.modules.meds.doses(userId, from, to)
        val labs = services.modules.meds.labs(userId, 3650).filter { zoneOf(profile).dateOf(it.at) in from..to }
        return mapOf(
            "medications.csv" to listOf(listOf("name", "dose", "form", "schedule", "times", "purpose", "active", "stock", "started_on", "notes")) + meds.map { m ->
                listOf(m.name, m.dose.orEmpty(), m.form.name, scheduleText(m.schedule), m.schedule.times.joinToString(" "), m.purpose.orEmpty(), m.active.toString(), m.stock?.toString().orEmpty(), m.startedOn.orEmpty(), m.notes.orEmpty())
            },
            "doses.csv" to listOf(listOf("medication", "at", "status", "scheduled_for", "site", "note")) + doses.map { d: DoseLog ->
                listOf(names[d.medicationId] ?: d.medicationId, Csv.iso(d.at, zone), d.status.name, Csv.iso(d.scheduledFor, zone), d.site.orEmpty(), d.note.orEmpty())
            },
            "labs.csv" to listOf(listOf("at", "test", "value", "unit", "low", "high", "note")) + labs.map { l ->
                listOf(Csv.iso(l.at, zone), l.name, Csv.num(l.value, 3), l.unit, Csv.num(l.low, 3), Csv.num(l.high, 3), l.note.orEmpty())
            },
        )
    }

    override suspend fun fhir(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<JsonObject> {
        val zone = zoneOf(profile)
        val meds = services.modules.meds.list(userId, all = true).map { m ->
            Fhir.medicationStatement("med-${m.id}", userId, m.name, listOfNotNull(m.dose, scheduleText(m.schedule)).joinToString(", "), m.active, m.startedOn)
        }
        val labs = services.modules.meds.labs(userId, 3650).filter { zone.dateOf(it.at) in from..to }.map { l ->
            Fhir.observation("lab-${l.id}", userId, Fhir.Code(null, l.name), "laboratory", l.value, l.unit, null, at = l.at, zone = zone.zone, low = l.low, high = l.high)
        }
        return meds + labs
    }

    /**
     * Doses: due at the scheduled time; again every few minutes while unmarked; "missed" for
     * webhooks after a while. Refills once a day when doses left won't last long.
     */
    override suspend fun reminders(userId: String, profile: Profile, from: Long, to: Long): List<Reminder> {
        val prefs = profile.reminders
        val zone = zoneOf(profile)
        val meds = services.modules.meds.scheduled(userId).filter { it.med.reminders }
        if (meds.isEmpty()) return emptyList()
        val lookback = maxOf(prefs.missedAfterMinutes, prefs.remindAgainMinutes * prefs.remindAgainTimes).toLong() * 60_000
        val firstDay = zone.dateOf(from - lookback)
        val lastDay = zone.dateOf(to)
        val logs = services.modules.meds.doses(userId, firstDay.minusDays(1), lastDay.plusDays(1))
        val out = mutableListOf<Reminder>()
        for (scheduled in meds) {
            val med = scheduled.med
            if (med.schedule.kind == ScheduleKind.AS_NEEDED) continue
            for (day in dates(firstDay, lastDay)) {
                for (slot in scheduled.times(day, zone)) {
                    val marked = logs.any { it.medicationId == med.id && it.scheduledFor == slot }
                    if (marked) continue
                    val time = Say.time(slot, zone.zone)
                    val base = "dose:${med.id}:$slot"
                    val detailed = json("medication" to med.name, "dose" to med.dose, "scheduled_for" to Csv.iso(slot, zone.zone), "time" to time)
                    val plain = json("scheduled_for" to Csv.iso(slot, zone.zone), "time" to time)
                    val actions = listOf(ReminderAction("taken", "Taken"), ReminderAction("skip", "Skip"))
                    fun dose(key: String, at: Long, again: Boolean) = Reminder(
                        key = key, at = at, event = WebhookEvent.DOSE_DUE,
                        title = if (again) "Still to take: ${med.name}" else "Time for ${med.name}",
                        body = listOfNotNull(med.dose, time).joinToString(" · "),
                        privateTitle = if (again) "A $time medication is still to take" else "Time for your $time medication",
                        privateBody = "Tap to see which",
                        url = "/meds", actions = actions, data = plain, detailedData = detailed,
                        medicationId = med.id, scheduledFor = slot,
                    )
                    if (slot in from until to) out += dose(base, slot, again = false)
                    if (prefs.remindAgainMinutes > 0) {
                        for (n in 1..prefs.remindAgainTimes.coerceIn(0, 6)) {
                            val at = slot + n * prefs.remindAgainMinutes * 60_000L
                            if (at in from until to) out += dose("$base:again$n", at, again = true)
                        }
                    }
                    val missedAt = slot + prefs.missedAfterMinutes * 60_000L
                    if (prefs.missedAfterMinutes > 0 && missedAt in from until to) {
                        out += Reminder(
                            "missed:${med.id}:$slot", missedAt, WebhookEvent.DOSE_MISSED, "${med.name} wasn't marked ($time)", "",
                            "A $time medication wasn't marked", "", data = plain, detailedData = detailed, medicationId = med.id, scheduledFor = slot, push = false,
                        )
                    }
                }
            }
            // Refills: once a day at the chosen time, while doses left would last refillDays or fewer.
            val stock = med.stock
            val perDay = Schedules.perWeek(med.schedule) / 7.0
            if (stock != null && perDay > 0 && prefs.refillDays > 0) {
                val daysLeft = stock / perDay
                if (daysLeft <= prefs.refillDays) {
                    val time = runCatching { LocalTime.parse(prefs.refillTime) }.getOrDefault(LocalTime.of(10, 0))
                    for (day in dates(zone.dateOf(from), lastDay)) {
                        val at = day.atTime(time).atZone(zone.zone).toInstant().toEpochMilli()
                        if (at !in from until to) continue
                        val left = if (stock == 0) "None left" else "About ${Say.plural(daysLeft.toInt().coerceAtLeast(1), "day")} left ($stock)"
                        out += Reminder(
                            "refill:${med.id}:$day", at, WebhookEvent.REFILL, "Time to refill ${med.name}", left,
                            "Time to refill a medication", "Tap to see which", url = "/meds",
                            data = json("days_left" to daysLeft.roundToInt(), "doses_left" to stock),
                            detailedData = json("medication" to med.name, "days_left" to daysLeft.roundToInt(), "doses_left" to stock),
                            medicationId = med.id,
                        )
                    }
                }
            }
        }
        // Taken: a webhook when a dose is marked taken (within the window it was marked for).
        logs.filter { it.status == DoseStatus.TAKEN && it.at in from until to }.forEach { log ->
            val med = meds.firstOrNull { it.med.id == log.medicationId }?.med ?: return@forEach
            out += Reminder(
                "taken:${log.id}", log.at.coerceAtMost(to - 60_000), WebhookEvent.DOSE_TAKEN, "${med.name} taken", "", "A medication was taken", "",
                data = json("at" to Csv.iso(log.at, zone.zone)), detailedData = json("medication" to med.name, "dose" to med.dose, "at" to Csv.iso(log.at, zone.zone)),
                medicationId = med.id, scheduledFor = log.scheduledFor, push = false,
            )
        }
        return out
    }

    override suspend fun questions(userId: String, profile: Profile, since: LocalDate, to: LocalDate): List<com.health.api.SuggestedQuestion> = emptyList()

    /** Each dose marked taken or skipped (on the day it was scheduled for, or taken). */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        val meds = services.modules.meds.list(userId, all = true).associateBy { it.id }
        return services.modules.meds.doses(userId, from, to).map { Feed.dose(it, meds[it.medicationId], zone, Module.MEDICATIONS, AppPage.MEDS) }
    }

    /** Today's doses due within the hour, or whose time passed without a mark: Take. */
    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        val zone = zoneOf(profile)
        return services.modules.meds.day(userId, zone.dateOf(at)).due.mapNotNull { Feed.doseNow(it, at, zone, Module.MEDICATIONS, AppPage.MEDS) }
    }
}

internal fun scheduleText(s: com.health.api.MedSchedule): String = when (s.kind) {
    ScheduleKind.DAILY -> if (s.times.size == 1) "Daily at ${s.times[0]}" else "Daily at ${s.times.joinToString(", ")}"
    ScheduleKind.WEEKLY -> "Weekly (${s.weekdays.joinToString(", ") { java.time.DayOfWeek.of(it).getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.UK) }}) at ${s.times.joinToString(", ")}"
    ScheduleKind.EVERY_N_DAYS -> "Every ${s.everyDays} days at ${s.times.joinToString(", ")}"
    ScheduleKind.AS_NEEDED -> "As needed"
}
