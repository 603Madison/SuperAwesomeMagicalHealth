package com.health.server.tracking

import com.health.api.AppPage
import com.health.api.ConditionStatus
import com.health.api.DigestSection
import com.health.api.DoseStatus
import com.health.api.IllnessCheckIn
import com.health.api.IllnessEpisode
import com.health.api.IllnessOverview
import com.health.api.IllnessPast
import com.health.api.IllnessSignDay
import com.health.api.IllnessStart
import com.health.api.IllnessSymptom
import com.health.api.IllnessTest
import com.health.api.IllnessTestKind
import com.health.api.IllnessTestResult
import com.health.api.IllnessUsual
import com.health.api.IllnessView
import com.health.api.LifeStage
import com.health.api.Metric
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.Profile
import com.health.api.ReportSectionKey
import com.health.api.ScheduleKind
import com.health.api.SuggestedQuestion
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import com.health.api.Units
import com.health.api.WebhookEvent
import com.health.server.ApiError
import com.health.server.health.Ingest
import com.health.server.health.ProfileStore
import com.health.server.health.Records
import com.health.server.insights.DayService
import com.health.server.insights.IllnessRules
import com.health.server.keys.lockedOr
import com.health.server.modules.EntryKind
import com.health.server.modules.EntryStore
import com.health.server.platform.FeatureHooks
import com.health.server.platform.Feed
import com.health.server.platform.Reminder
import com.health.server.platform.ReportChart
import com.health.server.platform.ReportSection
import com.health.server.platform.ReportTable
import com.health.server.util.Days
import com.health.server.util.Random
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Feeling ill with a cold, flu or COVID (part of Symptoms): an episode with its check-ins and home
 * tests, sealed like every other symptom ([EntryStore], under the person's own key where they have
 * one), and the picture [IllnessRules] works out from them and from what devices measured. Someone
 * viewing a share with Symptoms sees the episode; device readings only as far as Sleep (overnight
 * signs) or Blood pressure & glucose (a thermometer) are shared too, medicines only with
 * Medications, and never what makes the person higher risk.
 *
 * A temperature typed in a check-in is also kept as a thermometer reading ([Metric.BODY_TEMPERATURE],
 * on the person's "Entered by hand" device, through [ingest]), so it counts for likely body
 * temperature and the thermometer alerts like one typed in from +. Changing or deleting the
 * check-in (or the illness) changes or takes away that reading. Check-ins from before this keep
 * their temperature on the check-in only, and the picture reads both, counting one that's both once.
 */
class IllnessService(
    private val entries: EntryStore,
    private val profiles: ProfileStore,
    private val days: DayService,
    private val records: Records,
    private val ingest: Ingest,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Why someone may be at higher risk (set at start-up: their age, a pregnancy, their conditions). */
    var risk: suspend (userId: String, date: LocalDate) -> List<String> = { _, _ -> emptyList() }

    /** As-needed medicines taken in a span, by name (set at start-up, from Medications). */
    var medicines: suspend (userId: String, from: Long, to: Long) -> List<String> = { _, _, _ -> emptyList() }

    // ---- Reading ----

    /** Episodes that began in [from]..[to]. */
    suspend fun episodes(userId: String, from: LocalDate, to: LocalDate): List<IllnessEpisode> =
        entries.list(userId, EntryKind.ILLNESS, from, to, IllnessEpisode.serializer()).map { it.value.copy(id = it.id, date = it.date.toString()) }

    /** Episodes that touch [from]..[to] (one began up to [LOOKBACK_DAYS] before and lasted into it). */
    suspend fun overlapping(userId: String, from: LocalDate, to: LocalDate): List<IllnessEpisode> {
        val zone = profiles.days(userId)
        return episodes(userId, from.minusDays(LOOKBACK_DAYS), to).filter { e ->
            !zone.dateOf(e.onset).isAfter(to) && e.end.let { it == null || !zone.dateOf(it).isBefore(from) }
        }
    }

    suspend fun episode(userId: String, id: String): IllnessEpisode =
        entries.get(userId, EntryKind.ILLNESS, id, IllnessEpisode.serializer())?.let { it.value.copy(id = it.id, date = it.date.toString()) }
            ?: throw ApiError.notFound("No such illness")

    /** The one still going, if any (begun in the last [LOOKBACK_DAYS] days). */
    suspend fun open(userId: String): IllnessEpisode? {
        val today = profiles.days(userId).today(clock())
        return episodes(userId, today.minusDays(LOOKBACK_DAYS), today).lastOrNull { it.end == null }
    }

    suspend fun checkIns(userId: String, e: IllnessEpisode): List<IllnessCheckIn> {
        val zone = profiles.days(userId)
        val to = zone.dateOf(e.end ?: clock()).plusDays(1)
        return entries.list(userId, EntryKind.ILLNESS_CHECKIN, zone.dateOf(e.onset).minusDays(1), to, IllnessCheckIn.serializer())
            .filter { it.value.episodeId == e.id }.map { it.value.copy(id = it.id, date = it.date.toString()) }
    }

    /** Check-ins of any episode in [from]..[to]. */
    suspend fun checkIns(userId: String, from: LocalDate, to: LocalDate): List<IllnessCheckIn> =
        entries.list(userId, EntryKind.ILLNESS_CHECKIN, from, to, IllnessCheckIn.serializer()).map { it.value.copy(id = it.id, date = it.date.toString()) }

    // ---- Writing (every write says which days changed) ----

    suspend fun start(userId: String, input: IllnessStart): IllnessView {
        val now = clock()
        if (open(userId) != null) throw ApiError.badRequest("You're already tracking feeling ill: check in on that one, or say you feel better first")
        checkTime(input.onset, now, "When it began")
        // Starting from the + or an alert turns Symptoms on, as choosing a condition does.
        val profile = profiles.get(userId)
        if (Module.SYMPTOMS !in profile.modules) profiles.put(userId, profile.copy(modules = profile.modules + Module.SYMPTOMS))
        val episode = IllnessEpisode(
            onset = input.onset, onsetKind = input.onsetKind, exposure = input.exposure.distinct(),
            note = input.note?.trim()?.take(4000)?.ifBlank { null },
        )
        val zone = profiles.days(userId)
        val id = entries.put(userId, EntryKind.ILLNESS, null, zone.dateOf(episode.onset), episode.onset, episode, IllnessEpisode.serializer())
        days.changedDate(userId, zone.dateOf(episode.onset))
        input.checkIn?.let { saveCheckIn(userId, id, it) }
        return view(userId, id)
    }

    /** Changes when it began, how, who they were around, the note, or the end. Tests stay as they are. */
    suspend fun update(userId: String, id: String, input: IllnessEpisode): IllnessView {
        val before = episode(userId, id)
        val now = clock()
        checkTime(input.onset, now, "When it began")
        input.end?.let { if (it < input.onset) throw ApiError.badRequest("Feeling better comes after it began") }
        val e = before.copy(
            onset = input.onset, end = input.end?.coerceAtMost(now), onsetKind = input.onsetKind, exposure = input.exposure.distinct(),
            note = input.note?.trim()?.take(4000)?.ifBlank { null }, id = null, date = null,
        )
        write(userId, id, before, e)
        return view(userId, id)
    }

    suspend fun end(userId: String, id: String, at: Long?): IllnessView {
        val before = episode(userId, id)
        val end = (at ?: clock()).coerceAtMost(clock())
        if (end < before.onset) throw ApiError.badRequest("Feeling better comes after it began")
        write(userId, id, before, before.copy(end = end, id = null, date = null))
        return view(userId, id)
    }

    suspend fun delete(userId: String, id: String) {
        val e = episode(userId, id)
        val zone = profiles.days(userId)
        checkIns(userId, e).forEach { c ->
            c.id?.let { entries.delete(userId, EntryKind.ILLNESS_CHECKIN, it) }
            c.date?.let { days.changedDate(userId, LocalDate.parse(it)) }
            ingest.replaceManualReading(userId, Metric.BODY_TEMPERATURE, reading(c), null)
        }
        entries.delete(userId, EntryKind.ILLNESS, id)
        days.changedDate(userId, zone.dateOf(e.onset))
        e.end?.let { days.changedDate(userId, zone.dateOf(it)) }
    }

    suspend fun saveCheckIn(userId: String, episodeId: String, input: IllnessCheckIn, id: String? = null): IllnessCheckIn {
        episode(userId, episodeId)
        val c = validated(input, clock()).copy(episodeId = episodeId)
        val zone = profiles.days(userId)
        val date = zone.dateOf(c.at)
        val before = id?.let {
            val was = entries.get(userId, EntryKind.ILLNESS_CHECKIN, it, IllnessCheckIn.serializer()) ?: throw ApiError.notFound("No such check-in")
            if (was.value.episodeId != episodeId) throw ApiError.notFound("No such check-in")
            if (was.date != date) days.changedDate(userId, was.date)
            was.value
        }
        val saved = entries.put(userId, EntryKind.ILLNESS_CHECKIN, id, date, c.at, c, IllnessCheckIn.serializer())
        days.changedDate(userId, date)
        // Its temperature is a thermometer reading too (the one it had before goes, if it changed).
        ingest.replaceManualReading(userId, Metric.BODY_TEMPERATURE, before?.let(::reading), reading(c))
        return c.copy(id = saved, date = date.toString())
    }

    suspend fun deleteCheckIn(userId: String, episodeId: String, id: String) {
        val before = entries.get(userId, EntryKind.ILLNESS_CHECKIN, id, IllnessCheckIn.serializer())
        if (before == null || before.value.episodeId != episodeId) throw ApiError.notFound("No such check-in")
        days.changedDate(userId, entries.delete(userId, EntryKind.ILLNESS_CHECKIN, id))
        ingest.replaceManualReading(userId, Metric.BODY_TEMPERATURE, reading(before.value), null)
    }

    suspend fun addTest(userId: String, episodeId: String, input: IllnessTest): IllnessView {
        val before = episode(userId, episodeId)
        checkTime(input.at, clock(), "When you tested")
        if (before.tests.size >= MAX_TESTS) throw ApiError.badRequest("That's a lot of tests for one illness")
        val test = input.copy(id = Random.id())
        write(userId, episodeId, before, before.copy(tests = (before.tests + test).sortedBy { it.at }, id = null, date = null), test.at)
        return view(userId, episodeId)
    }

    suspend fun deleteTest(userId: String, episodeId: String, testId: String): IllnessView {
        val before = episode(userId, episodeId)
        val test = before.tests.firstOrNull { it.id == testId } ?: throw ApiError.notFound("No such test")
        write(userId, episodeId, before, before.copy(tests = before.tests - test, id = null, date = null), test.at)
        return view(userId, episodeId)
    }

    private suspend fun write(userId: String, id: String, before: IllnessEpisode, after: IllnessEpisode, touched: Long? = null) {
        val zone = profiles.days(userId)
        entries.put(userId, EntryKind.ILLNESS, id, zone.dateOf(after.onset), after.onset, after, IllnessEpisode.serializer())
        setOfNotNull(before.onset, after.onset, before.end, after.end, touched).map(zone::dateOf).distinct().forEach { days.changedDate(userId, it) }
    }

    // ---- What it looks like ----

    /**
     * The episode and what's worked out about it. [scope]: what a viewer of a share may see (null
     * for the person themselves).
     */
    suspend fun view(userId: String, id: String, scope: Set<Module>? = null): IllnessView = view(userId, episode(userId, id), scope)

    suspend fun view(userId: String, e: IllnessEpisode, scope: Set<Module>? = null): IllnessView {
        val (input, checkIns) = input(userId, e, scope)
        val picture = IllnessRules.picture(input)
        val course = IllnessRules.course(input, picture)
        val zone = profiles.days(userId)
        val today = zone.today(clock())
        val medicinesShown = scope == null || Module.MEDICATIONS in scope
        return IllnessView(
            episode = e,
            checkIns = checkIns,
            picture = picture,
            course = course,
            help = IllnessRules.help(input, picture),
            days = input.days,
            usual = input.usual,
            signs = IllnessRules.signs(input),
            medicines = if (medicinesShown && Module.MEDICATIONS in profiles.get(userId).modules) {
                lockedOr(emptyList()) { medicines(userId, e.onset, e.end ?: clock()) }
            } else emptyList(),
            checkedInToday = checkIns.any { it.date == today.toString() },
            line = IllnessRules.line(input, picture, course),
        )
    }

    /** The rules' input: the check-ins, temperatures and device signs [scope] may see. */
    suspend fun input(userId: String, e: IllnessEpisode, scope: Set<Module>? = null): Pair<IllnessRules.Input, List<IllnessCheckIn>> {
        val now = clock()
        val profile = profiles.get(userId)
        val zone = Days(Days.zoneOf(profile.timezone))
        val checkIns = checkIns(userId, e).sortedBy { it.at }
        val until = minOf(now, e.end ?: now)
        val onsetDate = zone.dateOf(e.onset)
        val lastDate = zone.dateOf(until).coerceAtLeast(onsetDate)
        val thermometer = scope == null || Module.VITALS in scope
        val overnight = scope == null || Module.SLEEP in scope
        val readings = if (thermometer) {
            records.samples(userId, e.onset - DAY, until + MINUTE, listOf(Metric.BODY_TEMPERATURE)).map { it.start to it.value }
        } else emptyList()
        // A check-in's temperature is kept as a reading too (not one saved before that was): the same time and value count once.
        val temperatures = (readings + checkIns.mapNotNull(::reading)).distinct().sortedBy { it.first }
        val stats = if (overnight) days.stats(userId, onsetDate.minusDays(USUAL_DAYS + 2), lastDate, zone).associateBy { LocalDate.parse(it.date) } else emptyMap()
        val before = stats.filterKeys { it.isBefore(onsetDate.minusDays(2)) }.values
        fun median(list: List<Double>): Double? = list.sorted().takeIf { it.size >= 5 }?.let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
        val usual = if (overnight) {
            IllnessUsual(median(before.mapNotNull { it.restingHr }), median(before.mapNotNull { it.hrv }), median(before.mapNotNull { it.respiratoryRate }))
                .takeIf { it.restingHr != null || it.hrv != null || it.breathing != null }
        } else null
        val loads = checkIns.groupBy { zone.dateOf(it.at) }.mapValues { (_, l) -> l.maxOf(IllnessRules::load) }
        val signDays = generateSequence(onsetDate) { it.plusDays(1) }.takeWhile { !it.isAfter(lastDate) }.map { d ->
            val s = stats[d]
            IllnessSignDay(
                date = d.toString(),
                temperatureC = temperatures.filter { zone.dateOf(it.first) == d }.maxOfOrNull { it.second },
                restingHr = s?.restingHr, hrv = s?.hrv, breathing = s?.respiratoryRate, skinTemp = s?.tempDeviation ?: s?.skinDeviation,
                load = loads[d],
            )
        }.toList()
        val risk = if (scope == null) lockedOr(emptyList()) { risk(userId, zone.today(now)) } else emptyList()
        return IllnessRules.Input(
            episode = e, checkIns = checkIns, temperatures = temperatures, days = signDays, usual = usual,
            now = now, zone = zone.zone, risk = risk, fahrenheit = profile.units == Units.IMPERIAL,
        ) to checkIns
    }

    suspend fun overview(userId: String, scope: Set<Module>? = null): IllnessOverview {
        val today = profiles.days(userId).today(clock())
        val all = episodes(userId, today.minusDays(HISTORY_DAYS), today)
        val open = all.lastOrNull { it.end == null }
        return IllnessOverview(
            open = open?.let { view(userId, it, scope) },
            past = all.filter { it.end != null }.reversed().take(30).map { past(userId, it, scope) },
        )
    }

    private suspend fun past(userId: String, e: IllnessEpisode, scope: Set<Module>?): IllnessPast {
        val (input, _) = input(userId, e, scope)
        val picture = IllnessRules.picture(input)
        val course = IllnessRules.course(input, picture)
        return IllnessPast(e.id!!, e.onset, e.end, course.day, picture.mostLike, picture.tested, IllnessRules.line(input, picture, course))
    }

    companion object {
        private const val MINUTE = 60_000L
        private const val DAY = 24 * 60 * MINUTE
        /** An episode still open after this many days is left out of "open" (and the timeline's look back). */
        const val LOOKBACK_DAYS = 90L
        const val HISTORY_DAYS = 3 * 365L
        private const val USUAL_DAYS = 28L
        private const val MAX_TESTS = 30

        /** A check-in's temperature as a reading: when, and °C. */
        fun reading(c: IllnessCheckIn): Pair<Long, Double>? = c.temperatureC?.let { c.at to it }

        private fun checkTime(at: Long, now: Long, what: String) {
            if (at > now + 60 * MINUTE || at < 946_684_800_000L) throw ApiError.badRequest("$what: that time doesn't look right")
        }

        private fun tags(list: List<String>, max: Int) = list.map { it.trim().lowercase().take(60) }.filter { it.isNotEmpty() }.distinct().take(max)

        fun validated(c: IllnessCheckIn, now: Long): IllnessCheckIn {
            checkTime(c.at, now, "When you checked in")
            val known = IllnessSymptom.entries.map { it.name }.toSet()
            c.symptoms.forEach { (k, v) ->
                if (k !in known) throw ApiError.badRequest("Which symptom is $k?")
                if (v !in 0..3) throw ApiError.badRequest("How bad is from 0 to 3")
            }
            c.feeling?.let { if (it !in 1..5) throw ApiError.badRequest("How you feel is from 1 to 5") }
            c.temperatureC?.let { if (it !in 30.0..45.0) throw ApiError.badRequest("That temperature doesn't look right (it's in °C)") }
            return c.copy(
                symptoms = c.symptoms.filterValues { it > 0 }, other = tags(c.other, 10), helps = tags(c.helps, 20),
                note = c.note?.trim()?.take(4000)?.ifBlank { null }, id = null, date = null,
            )
        }
    }
}

/**
 * Feeling ill in Today (a check-in in Right now while it's open, and the timeline), the digest, the
 * report, the export, a reminder to test again, and appointment questions. With Symptoms.
 */
class IllnessHooks(
    private val illness: IllnessService,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Whether the person shows feeling ill (Fields.SYMPTOMS_ILLNESS): off, nothing nudges. */
    private val shown: suspend (String) -> Boolean = { true },
) : FeatureHooks {
    override val module = Module.SYMPTOMS

    private fun zoneOf(profile: Profile) = Days(Days.zoneOf(profile.timezone))
    private fun dayN(e: IllnessEpisode, at: Long, zone: Days) = ChronoUnit.DAYS.between(zone.dateOf(e.onset), zone.dateOf(at)).toInt() + 1

    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zoneOf(profile)
        fun inRange(at: Long) = zone.dateOf(at).let { !it.isBefore(from) && !it.isAfter(to) }
        return illness.overlapping(userId, from, to).flatMap { e ->
            val id = e.id!!
            buildList {
                if (inRange(e.onset)) add(
                    TimelineItem(
                        Feed.id(TimelineKind.ILLNESS, "start:$id"), TimelineKind.ILLNESS, e.onset, title = "Started feeling ill",
                        detail = Feed.line(e.onsetKind?.label, e.exposure.takeIf { it.isNotEmpty() }?.let { l -> "around someone with ${Feed.words(l.map { it.name1 })}" }),
                        module = Module.SYMPTOMS, page = AppPage.ILLNESS, ref = id,
                    ),
                )
                illness.checkIns(userId, e).filter { inRange(it.at) }.forEach { c ->
                    val worst = c.symptoms.entries.sortedByDescending { it.value }.mapNotNull { (k, _) -> IllnessSymptom.entries.firstOrNull { it.name == k }?.label?.lowercase() }
                    add(
                        TimelineItem(
                            Feed.id(TimelineKind.ILLNESS, c.id!!), TimelineKind.ILLNESS, c.at, title = "Feeling ill: day ${dayN(e, c.at, zone)}",
                            detail = Feed.line(Feed.words(worst + c.other, 3)?.let(Feed::capitalised), c.feeling?.let { FEELINGS[it - 1] }, c.temperatureC?.let { IllnessRules.temperature(it, profile.units == Units.IMPERIAL) }),
                            module = Module.SYMPTOMS, page = AppPage.ILLNESS, ref = id,
                        ),
                    )
                }
                e.tests.filter { inRange(it.at) }.forEach { t ->
                    add(TimelineItem(Feed.id(TimelineKind.ILLNESS, "test:${t.id}"), TimelineKind.ILLNESS, t.at, title = t.kind.label, detail = t.result.label, module = Module.SYMPTOMS, page = AppPage.ILLNESS, ref = id))
                }
                e.end?.takeIf(::inRange)?.let { end ->
                    add(TimelineItem(Feed.id(TimelineKind.ILLNESS, "end:$id"), TimelineKind.ILLNESS, end, title = "Feeling better", detail = "After ${Say(dayN(e, end, zone), "day")}", module = Module.SYMPTOMS, page = AppPage.ILLNESS, ref = id))
                }
            }
        }
    }

    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        if (!shown(userId)) return emptyList()
        val e = illness.open(userId) ?: return emptyList()
        val view = illness.view(userId, e)
        val id = e.id!!
        val retest = retestDue(e, at)
        return buildList {
            if (!view.checkedInToday) add(
                NowItem(
                    id = "illness:$id:${zoneOf(profile).today(at)}", kind = NowKind.ILLNESS_CHECK_IN, title = "How are you feeling today?", detail = view.line,
                    module = Module.SYMPTOMS, page = AppPage.ILLNESS, action = NowAction("Check in", NowAction.ILLNESS_CHECK_IN, mapOf("episodeId" to id)),
                    priority = if (view.course.callDoctor != null) 72 else 60,
                ),
            ) else if (view.course.callDoctor != null) add(
                NowItem(
                    id = "illness:$id:doctor", kind = NowKind.ILLNESS_CHECK_IN, title = "Worth a call to your doctor", detail = view.course.callDoctor,
                    module = Module.SYMPTOMS, page = AppPage.ILLNESS, priority = 72,
                ),
            )
            if (retest != null && retest <= at) add(
                NowItem(
                    id = "illness:$id:retest:$retest", kind = NowKind.ILLNESS_CHECK_IN, title = "Time for another COVID test", detail = "48 hours after a negative home test",
                    module = Module.SYMPTOMS, page = AppPage.ILLNESS, priority = 58, at = retest,
                ),
            )
        }
    }

    /** When to test again after a negative COVID home test, while ill and without a later COVID test (FDA, via the CDC: 48 hours apart). */
    private fun retestDue(e: IllnessEpisode, now: Long): Long? {
        if (e.end != null) return null
        val covid = e.tests.filter { it.kind != IllnessTestKind.FLU }.sortedBy { it.at }
        val last = covid.lastOrNull() ?: return null
        if (last.kind != IllnessTestKind.COVID_HOME || last.result != IllnessTestResult.NEGATIVE) return null
        // Two negatives 48 hours apart are enough.
        if (covid.count { it.result == IllnessTestResult.NEGATIVE && it.kind == IllnessTestKind.COVID_HOME } >= 2 && last.at - covid.first().at >= 40 * 3_600_000L) return null
        return (last.at + 48 * 3_600_000L).takeIf { now - it < 24 * 3_600_000L }
    }

    override suspend fun reminders(userId: String, profile: Profile, from: Long, to: Long): List<Reminder> {
        if (!shown(userId)) return emptyList()
        val e = illness.open(userId) ?: return emptyList()
        val at = retestDue(e, to) ?: return emptyList()
        if (at !in from until to) return emptyList()
        return listOf(
            Reminder(
                key = "illness:retest:${e.tests.last().id}", at = at, event = WebhookEvent.ILLNESS_RETEST,
                title = "Time for another COVID test", body = "It's 48 hours since a negative home test. Two negatives, 48 hours apart, tell you more than one.",
                privateTitle = "A reminder", privateBody = "", url = "/symptoms/illness",
            ),
        )
    }

    override suspend fun digest(userId: String, profile: Profile, from: LocalDate, to: LocalDate): DigestSection? {
        val list = illness.overlapping(userId, from, to)
        if (list.isEmpty()) return null
        val lines = list.map { e ->
            val v = illness.view(userId, e)
            val zone = zoneOf(profile)
            val end = e.end
            when {
                end != null && !zone.dateOf(end).isAfter(to) -> "Felt ill for ${Say(v.course.day, "day")}${v.picture.mostLike?.let { ", ${inline(v.picture.headline)}" } ?: ""}; feeling better since ${DAY_NAME.format(zone.dateOf(end))}."
                else -> "Feeling ill since ${DAY_NAME.format(zone.dateOf(e.onset))} (day ${v.course.day})${v.picture.mostLike?.let { ", ${inline(v.picture.headline)}" } ?: ""}."
            }
        }
        return DigestSection("Feeling ill", Module.SYMPTOMS, "info", lines)
    }

    override suspend fun report(userId: String, profile: Profile, from: LocalDate, to: LocalDate): ReportSection? {
        val list = illness.overlapping(userId, from, to)
        if (list.isEmpty()) return null
        val zone = zoneOf(profile)
        val f = profile.units == Units.IMPERIAL
        val views = list.map { illness.view(userId, it) }
        val summary = views.map { v ->
            val e = v.episode
            val span = "${DATE.format(zone.dateOf(e.onset))} to ${e.end?.let { DATE.format(zone.dateOf(it)) } ?: "now"} (${Say(v.course.day, "day")})"
            listOfNotNull(
                "Ill from $span: ${inline(v.picture.headline)}.",
                e.tests.takeIf { it.isNotEmpty() }?.joinToString("; ", "Tests: ", ".") { "${if (it.kind == IllnessTestKind.FLU) "flu test" else it.kind.label} ${it.result.label.lowercase()} on ${DATE.format(zone.dateOf(it.at))}" },
                v.course.feverDays.takeIf { it > 0 }?.let { "A fever on ${Say(it, "day")}${v.days.mapNotNull { d -> d.temperatureC }.maxOrNull()?.let { t -> ", highest ${IllnessRules.temperature(t, f)}" } ?: ""}." },
                v.signs.takeIf { it.isNotEmpty() }?.joinToString("; ", "Devices: ", "."),
                v.medicines.takeIf { it.isNotEmpty() }?.joinToString(", ", "Medicines logged: ", "."),
            ).joinToString(" ")
        }
        val rows = views.flatMap { v ->
            v.checkIns.map { c ->
                listOf(
                    com.health.server.platform.ReportDates(from, to, zone.zone).dayTime(c.at),
                    c.symptoms.entries.sortedByDescending { it.value }.joinToString(", ") { (k, l) -> "${IllnessSymptom.entries.firstOrNull { it.name == k }?.label?.lowercase() ?: k} ($l/3)" }.ifEmpty { "–" },
                    c.feeling?.let { FEELINGS[it - 1] } ?: "–",
                    c.temperatureC?.let { IllnessRules.temperature(it, f) } ?: "–",
                    c.helps.joinToString(", ").ifEmpty { "–" },
                )
            }
        }
        val points = views.flatMap { v -> v.days.mapNotNull { d -> d.load?.let { com.health.api.Point(zone.start(LocalDate.parse(d.date)), it.toDouble()) } } }
        return ReportSection(
            ReportSectionKey.SYMPTOMS,
            summary,
            if (rows.isNotEmpty()) listOf(ReportTable("Feeling ill: check-ins", listOf("When", "Symptoms (of 3)", "Feeling", "Temperature", "What helped"), rows)) else emptyList(),
            if (points.size >= 2) listOf(ReportChart("Feeling ill: how unwell each day", "symptoms added up", listOf("How unwell" to points))) else emptyList(),
        )
    }

    override suspend fun export(userId: String, profile: Profile, from: LocalDate, to: LocalDate): Map<String, List<List<String>>> {
        val list = illness.overlapping(userId, from, to)
        if (list.isEmpty()) return emptyMap()
        val zone = zoneOf(profile)
        fun stamp(ms: Long) = STAMP.format(Instant.ofEpochMilli(ms).atZone(zone.zone))
        val episodes = listOf(listOf("id", "onset", "end", "how_it_began", "exposure", "tests", "note")) + list.map { e ->
            listOf(e.id.orEmpty(), stamp(e.onset), e.end?.let(::stamp).orEmpty(), e.onsetKind?.name.orEmpty(), e.exposure.joinToString("; ") { it.name },
                e.tests.joinToString("; ") { "${stamp(it.at)} ${it.kind.name} ${it.result.name}" }, e.note.orEmpty())
        }
        val checkIns = listOf(listOf("episode", "time", "symptoms", "other", "feeling_1_to_5", "temperature_c", "helps", "note")) + list.flatMap { e ->
            illness.checkIns(userId, e).map { c ->
                listOf(e.id.orEmpty(), stamp(c.at), c.symptoms.entries.joinToString("; ") { "${it.key}=${it.value}" }, c.other.joinToString("; "), c.feeling?.toString().orEmpty(),
                    c.temperatureC?.toString().orEmpty(), c.helps.joinToString("; "), c.note.orEmpty())
            }
        }
        return mapOf("illness.csv" to episodes, "illness-checkins.csv" to checkIns)
    }

    override suspend fun questions(userId: String, profile: Profile, since: LocalDate, to: LocalDate): List<SuggestedQuestion> {
        val list = illness.overlapping(userId, since, to)
        if (list.isEmpty()) return emptyList()
        val zone = zoneOf(profile)
        return list.takeLast(2).flatMap { e ->
            val v = illness.view(userId, e)
            buildList {
                val like = v.picture.mostLike?.let { " (${inline(v.picture.headline)})" }.orEmpty()
                val doctor = v.course.callDoctor
                if (doctor != null) {
                    add(SuggestedQuestion("I've been ill for ${Say(v.course.day, "day")}$like and it isn't clearing up as it usually would. What should I do?", doctor, Module.SYMPTOMS))
                } else if (e.end != null) {
                    add(SuggestedQuestion("I was ill for ${Say(v.course.day, "day")} from ${DATE.format(zone.dateOf(e.onset))}$like. Is there anything I should watch for now?", v.line, Module.SYMPTOMS))
                }
                if (v.help.earlyReasons.isNotEmpty()) {
                    add(SuggestedQuestion("If I get flu or COVID, should I call you straight away about treatment?", "Treatments work best started early", Module.SYMPTOMS))
                }
            }
        }.distinctBy { it.text }
    }

    companion object {
        val FEELINGS = listOf("feeling very unwell", "feeling unwell", "feeling so-so", "feeling a little better", "feeling well")
        private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
        private val DAY_NAME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH)
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

        /** A headline inside a sentence: "most like a cold", "your COVID test was positive". */
        fun inline(headline: String) = headline.replaceFirstChar { it.lowercase() }

        /** "1 day", "3 days". */
        private fun Say(n: Int, word: String) = "$n ${if (n == 1) word else word + "s"}"

        /** Whether a condition is one the person lives with now (not one in the past). */
        fun current(status: ConditionStatus?) = status != ConditionStatus.PAST

        /** As-needed medicines taken, from [doses] and the person's [meds]: "Paracetamol × 3". */
        fun medicines(doses: List<com.health.api.DoseLog>, meds: List<com.health.api.Medication>): List<String> {
            val asNeeded = meds.filter { it.schedule.kind == ScheduleKind.AS_NEEDED }.associateBy { it.id }
            return doses.filter { it.status == DoseStatus.TAKEN }.mapNotNull { asNeeded[it.medicationId]?.name }
                .groupingBy { it }.eachCount().map { (name, n) -> if (n == 1) name else "$name × $n" }
        }

        /** Whether [stage] makes someone higher risk on [today]: pregnant, or a birth in the last 2 weeks (CDC). */
        fun pregnancyRisk(stage: com.health.api.LifeStageInfo?, today: LocalDate): Pair<Boolean, Boolean> {
            if (stage == null) return false to false
            val pregnant = stage.stage == LifeStage.PREGNANT
            val birth = stage.stage == LifeStage.POSTPARTUM && stage.birthDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let { !it.isBefore(today.minusDays(14)) } == true
            return pregnant to birth
        }

    }
}
