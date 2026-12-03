package com.health.server.insights

import com.health.api.AlertFeedback
import com.health.api.AlertLevel
import com.health.api.AlertSettings
import com.health.api.AlertWatch
import com.health.api.ApiJson
import com.health.api.AppPage
import com.health.api.CyclePhase
import com.health.api.HealthAlert
import com.health.api.HealthAlerts
import com.health.api.IllnessFeedback
import com.health.api.Insight
import com.health.api.Metric
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.Profile
import com.health.api.SuggestedQuestion
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import com.health.api.WebhookEvent
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.platform.FeatureHooks
import com.health.server.platform.Feed
import com.health.server.platform.Reminder
import com.health.server.platform.json
import com.health.server.util.Random
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * Health alerts: the person's latest readings checked against [AlertRules] (at most once a minute,
 * whenever the apps ask or the scheduler goes round), each spell or night kept once (by its key)
 * and brought up to date as it goes on. What they say is sealed. A new alert, or one that becomes
 * more serious, is sent once by notification and webhook (see [reminders]); the phone also shows
 * those it hasn't yet. Never shared, never in the digest.
 */
class AlertService(private val services: Services) : FeatureHooks {
    override val module: Module? = null
    override val ownOnly: Boolean = true
    private val log = LoggerFactory.getLogger("samh.alerts")
    private val checked = ConcurrentHashMap<String, Long>()
    private val db get() = services.db
    private val clock get() = services.clock

    /** The person's settings, with the illness sensitivity and the alerts that start off always filled in. */
    suspend fun settings(userId: String): AlertSettings =
        (services.userSettings.get(userId, KEY, AlertSettings.serializer()) ?: AlertSettings()).let { it.copy(illnessSensitivity = it.sensitivity, extra = it.extras.copy(thermometer = it.extras.thermometer == true), emergencyAlarm = it.alarmArmed) }

    /** Saves [input], kept within its limits; without a sensitivity, [AlertSettings.extra] or its `thermometer` (an older app), the saved ones stay. */
    suspend fun putSettings(userId: String, input: AlertSettings): AlertSettings {
        val before = settings(userId)
        val sensitivity = input.illnessSensitivity ?: before.sensitivity
        // An app from before Thermometer readings sends its switches without it: the saved one stays.
        val extra = input.extra?.let { e -> if (e.thermometer == null) e.copy(thermometer = before.extras.thermometer) else e } ?: before.extras
        val alarm = input.emergencyAlarm ?: before.alarmArmed
        val saved = services.userSettings.put(userId, KEY, input.clamped().copy(illnessSensitivity = sensitivity, extra = extra, emergencyAlarm = alarm), AlertSettings.serializer())
        checked.remove(userId)
        return saved
    }

    /** What the person's answers have taught the illness check (sealed, theirs alone). */
    suspend fun tuning(userId: String): AlertRules.IllnessTuning =
        services.userSettings.get(userId, TUNING_KEY, AlertRules.IllnessTuning.serializer()) ?: AlertRules.IllnessTuning()

    /** Puts every sign back as it started. */
    suspend fun resetTuning(userId: String) {
        services.userSettings.delete(userId, TUNING_KEY)
        checked.remove(userId)
    }

    /**
     * When the person's hormone therapy last changed (a dose, a schedule, or one started), not in
     * the future; null without the Hormones feature or any change.
     */
    private suspend fun hormoneChange(userId: String, profile: Profile, now: Long): Long? {
        if (Module.HORMONES !in profile.modules) return null
        return try {
            services.hormones.changes(userId).map { it.at }.filter { it <= now }.maxOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Looks at the latest readings, keeps what's worth a heads-up, and returns the alerts that are new or more serious. */
    suspend fun check(userId: String, force: Boolean = false): List<HealthAlert> {
        val now = clock()
        if (!force && (checked[userId] ?: Long.MIN_VALUE) > now - CHECK_EVERY_MS) return emptyList()
        checked[userId] = now
        val settings = settings(userId)
        if (!settings.enabled) return emptyList()
        val zone = services.profiles.days(userId)
        val profile = services.profiles.get(userId)
        val records = services.records
        val x = settings.extras
        // The alerts that start off read only what they need, once turned on.
        val samples = records.samples(userId, now - LOOKBACK_MS - HOUR, now + MINUTE, listOf(Metric.HEART_RATE, Metric.STEPS, Metric.IRREGULAR_RHYTHM)) +
            records.samples(userId, now - 8 * DAY, now + MINUTE, listOf(Metric.SPO2)) +
            (if (x.fever || x.infection) records.samples(userId, now - LOOKBACK_MS - 29 * DAY, now + MINUTE, listOf(Metric.SKIN_TEMPERATURE)) else emptyList()) +
            (if (x.fever || x.infection || x.fastBreathing || x.glucose) records.samples(userId, now - LOOKBACK_MS - HOUR, now + MINUTE, listOf(Metric.RESPIRATORY_RATE)) else emptyList()) +
            (if (x.weightGain) records.samples(userId, now - 9 * DAY, now + MINUTE, listOf(Metric.WEIGHT)) else emptyList()) +
            // A week of a thermometer's readings: a fever's spell can last days.
            (if (x.thermometerReadings) records.samples(userId, now - 8 * DAY, now + MINUTE, listOf(Metric.BODY_TEMPERATURE)) else emptyList())
        val today = zone.today(now)
        val vitals = services.tracking.vitals
        val dizzy = if (x.bloodPressure && Module.SYMPTOMS in profile.modules) {
            try {
                services.tracking.symptoms.entries(userId, today.minusDays(2), today).filter { e -> DIZZY.any { it in e.symptom.lowercase() } }.map { it.at }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val luteal = Module.CYCLE in profile.modules && try {
            services.modules.cycle.today(userId, today).phase == CyclePhase.LUTEAL
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        val input = AlertRules.Input(
            now = now,
            samples = samples,
            sleep = records.sleep(userId, now - 8 * DAY, now + MINUTE),
            workouts = records.workouts(userId, now - LOOKBACK_MS - HOUR, now + MINUTE).map { it.start..it.end },
            devices = records.deviceRefs(userId),
            days = services.days.stats(userId, today.minusDays(35), today, zone),
            luteal = luteal,
            settings = settings,
            zone = zone,
            lookbackMs = LOOKBACK_MS,
            tuning = if (settings.illness) tuning(userId) else AlertRules.IllnessTuning(),
            hormoneChangeAt = if (settings.illness) hormoneChange(userId, profile, now) else null,
            // A month for a cuff's irregular-pulse flags (with the rhythm switch), the lookback for the rest.
            bloodPressure = when {
                settings.rhythm -> vitals.bloodPressure(userId, now - 30 * DAY, now + MINUTE)
                x.bloodPressure -> vitals.bloodPressure(userId, now - LOOKBACK_MS, now + MINUTE)
                else -> emptyList()
            },
            glucose = if (x.glucose) vitals.glucose(userId, now - LOOKBACK_MS, now + MINUTE) else emptyList(),
            dizzy = dizzy,
            units = profile.units,
            glucoseUnit = profile.vitalsTargets.glucoseUnit,
            kept = if (x.thermometerReadings) keptFevers(userId, now - 8 * DAY) else emptyList(),
        )
        return AlertRules.detect(input).mapNotNull { keep(userId, it, now) }
    }

    /** The person's possible-fever alerts that began since [since], as the rules need them (a thermometer reading takes over an open skin one). */
    private suspend fun keptFevers(userId: String, since: Long): List<AlertRules.Kept> = db.tx {
        query(
            "SELECT id, key, level, created_at, seen_at, dismissed_at, data FROM health_alerts WHERE user_id = ? AND kind = ? AND start_at >= ?",
            userId, com.health.api.AlertKind.POSSIBLE_FEVER.name, since,
        ) {
            it.string("key") to Stored(it.string("id"), AlertLevel.valueOf(it.string("level")), it.long("created_at"), it.longOrNull("seen_at"), it.longOrNull("dismissed_at"), it.string("data"))
        }
    }.mapNotNull { (key, s) -> open(userId, s)?.let { AlertRules.Kept(key, it.start, it.end, it.dismissedAt != null) } }

    private class Stored(val id: String, val level: AlertLevel, val createdAt: Long, val seenAt: Long?, val dismissedAt: Long?, val data: String)

    private fun context(userId: String, id: String) = "alert:$userId:$id"

    private fun open(userId: String, s: Stored): HealthAlert? = try {
        ApiJson.decodeFromString(HealthAlert.serializer(), services.personal.open(userId, s.data, context(userId, s.id)))
            .copy(id = s.id, level = s.level, createdAt = s.createdAt, seenAt = s.seenAt, dismissedAt = s.dismissedAt)
    } catch (e: com.health.server.keys.KeyLocked) {
        throw e
    } catch (e: Exception) {
        log.warn("An alert couldn't be opened: {}", e.javaClass.simpleName)
        null
    }

    private fun seal(userId: String, alert: HealthAlert) = services.personal.seal(userId, ApiJson.encodeToString(HealthAlert.serializer(), alert), context(userId, alert.id))

    private suspend fun stored(userId: String, where: String, vararg args: Any?): List<Stored> = db.tx {
        query("SELECT id, level, created_at, seen_at, dismissed_at, data FROM health_alerts WHERE user_id = ? AND $where ORDER BY created_at DESC", userId, *args) {
            Stored(it.string("id"), AlertLevel.valueOf(it.string("level")), it.long("created_at"), it.longOrNull("seen_at"), it.longOrNull("dismissed_at"), it.string("data"))
        }
    }

    /** Keeps [c]: a new alert, or the one with its key brought up to date. Returns it when it's new or more serious than before. */
    private suspend fun keep(userId: String, c: AlertRules.Candidate, now: Long): HealthAlert? {
        val old = stored(userId, "key = ?", c.key).firstOrNull()?.let { s -> open(userId, s)?.let { s to it } }
        if (old == null) {
            val alert = HealthAlert(Random.id(), c.kind, c.level, c.title, c.body, c.advice, c.evidence, c.start, c.end, c.devices, now, signs = c.signs)
            val inserted = db.tx {
                update(
                    "INSERT OR IGNORE INTO health_alerts (id, user_id, key, kind, level, start_at, created_at, updated_at, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    alert.id, userId, c.key, c.kind.name, c.level.name, c.start, now, now, seal(userId, alert),
                )
            }
            return alert.takeIf { inserted == 1 }
        }
        val (row, was) = old
        // Never less serious than it was: a spell that eases still happened.
        val level = if (severity(c.level) > severity(was.level)) c.level else was.level
        val worse = level != was.level
        val now2 = was.copy(
            level = level, title = c.title, body = c.body, advice = c.advice, evidence = c.evidence, start = c.start, end = c.end, devices = c.devices,
            seenAt = if (worse) null else was.seenAt, dismissedAt = if (worse) null else was.dismissedAt, feedback = if (worse) null else was.feedback,
            signs = c.signs, illnessFeedback = if (worse) null else was.illnessFeedback,
        )
        if (now2 == was) return null
        db.tx {
            update(
                "UPDATE health_alerts SET level = ?, start_at = ?, seen_at = ?, dismissed_at = ?, data = ? WHERE id = ? AND user_id = ?",
                level.name, c.start, now2.seenAt, now2.dismissedAt, seal(userId, now2), row.id, userId,
            )
            // More serious: it's told again (a notification goes out for each level once).
            if (worse) update("UPDATE health_alerts SET updated_at = ? WHERE id = ?", now, row.id)
        }
        return now2.takeIf { worse }
    }

    /** The last [days] of alerts, newest first, after a fresh look. */
    suspend fun list(userId: String, days: Int = 30): HealthAlerts {
        check(userId)
        val settings = settings(userId)
        val since = clock() - days.coerceIn(1, 400) * DAY
        val alerts = stored(userId, "created_at >= ?", since).mapNotNull { open(userId, it) }
        return HealthAlerts(alerts, settings, watching(userId, settings), LIMITS, checked[userId], AlertRules.tuned(tuning(userId)))
    }

    /** Not put away, from the last day and a half: for Today. */
    suspend fun active(userId: String): List<HealthAlert> {
        check(userId)
        if (!settings(userId).enabled) return emptyList()
        return stored(userId, "dismissed_at IS NULL AND updated_at >= ?", clock() - 36 * HOUR).mapNotNull { open(userId, it) }
    }

    /** Today's insights for [active] alerts, most serious first. */
    suspend fun insights(userId: String): List<Insight> = active(userId).sortedBy { it.level.ordinal }.map { a ->
        Insight(
            tone = if (a.level == AlertLevel.URGENT) "alert" else "warn",
            title = a.title,
            body = a.body.substringBefore(". ").let { if (it.endsWith(".")) it else "$it." },
            icon = when (a.kind) {
                com.health.api.AlertKind.LOW_OXYGEN, com.health.api.AlertKind.OXYGEN_DIPS, com.health.api.AlertKind.FAST_BREATHING -> "wind"
                com.health.api.AlertKind.GETTING_SICK, com.health.api.AlertKind.POSSIBLE_FEVER, com.health.api.AlertKind.INFECTION_SIGNS,
                com.health.api.AlertKind.LOW_TEMPERATURE -> "thermometer"
                else -> "heart-pulse"
            },
            link = AppPage.ALERTS,
        )
    }

    suspend fun seen(userId: String, id: String?) {
        val now = clock()
        val changed = db.tx {
            if (id == null) update("UPDATE health_alerts SET seen_at = ? WHERE user_id = ? AND seen_at IS NULL", now, userId)
            else update("UPDATE health_alerts SET seen_at = COALESCE(seen_at, ?) WHERE user_id = ? AND id = ?", now, userId, id)
        }
        if (id != null && changed == 0) throw ApiError.notFound("No such alert")
    }

    /**
     * Puts an alert away with what the person said. On an alert about getting ill, "I felt fine"
     * and "I was getting sick" tune the signs behind it ([AlertRules.learn]), once per answer.
     */
    suspend fun dismiss(userId: String, id: String, feedback: AlertFeedback?, illness: IllnessFeedback? = null): HealthAlert {
        val row = stored(userId, "id = ?", id).firstOrNull() ?: throw ApiError.notFound("No such alert")
        val now = clock()
        val was = open(userId, row) ?: throw ApiError.notFound("No such alert")
        val answer = illness?.takeIf { was.aboutIllness }
        val alert = was.copy(feedback = feedback, illnessFeedback = answer, dismissedAt = now, seenAt = row.seenAt ?: now)
        if (answer != null && answer != was.illnessFeedback) {
            val before = tuning(userId)
            val after = AlertRules.learn(before, AlertRules.signsOf(was), answer)
            if (after != before) {
                if (after.signs.isEmpty()) services.userSettings.delete(userId, TUNING_KEY)
                else services.userSettings.put(userId, TUNING_KEY, after, AlertRules.IllnessTuning.serializer())
                checked.remove(userId)
            }
        }
        db.tx { update("UPDATE health_alerts SET dismissed_at = ?, seen_at = ?, data = ? WHERE id = ? AND user_id = ?", now, alert.seenAt, seal(userId, alert), id, userId) }
        return alert
    }

    /** What the alerts can watch with the person's devices, said plainly. */
    private suspend fun watching(userId: String, settings: AlertSettings): List<AlertWatch> {
        val now = clock()
        val refs = services.records.deviceRefs(userId)
        val recent = services.records.samples(userId, now - 7 * DAY, now + MINUTE, listOf(Metric.HEART_RATE, Metric.SPO2, Metric.IRREGULAR_RHYTHM, Metric.RESTING_HEART_RATE, Metric.HRV))
        fun from(metric: Metric) = recent.filter { it.metric == metric }.map { refs[it.deviceId]?.name ?: it.deviceName }.distinct()
        val heart = from(Metric.HEART_RATE)
        val oxygen = from(Metric.SPO2)
        val rhythm = from(Metric.IRREGULAR_RHYTHM)
        val straps = Combine.straps(refs).mapNotNull { refs[it]?.name }
        val zone = services.profiles.days(userId)
        val today = zone.today(now)
        val nights = services.days.stats(userId, today.minusDays(28), today, zone).count { it.restingHr != null || it.hrv != null }
        fun list(names: List<String>) = names.joinToString(", ")
        return listOf(
            AlertWatch("Heart rate at rest, high and low", if (heart.isEmpty()) "Needs a device that measures heart rate" else "From ${list(heart)}", heart.isNotEmpty()),
            AlertWatch(
                "Heart rhythm",
                when {
                    !settings.rhythm -> "Turned off"
                    rhythm.isNotEmpty() -> "From ${list(rhythm)}, while it records. A blood pressure monitor's irregular-pulse flag too"
                    straps.isNotEmpty() -> "From ${list(straps)}, while it records. A blood pressure monitor's irregular-pulse flag too"
                    else -> "Needs a chest strap: a ring or watch can't tell. A blood pressure monitor's irregular-pulse flag is watched too"
                },
                settings.rhythm && (rhythm.isNotEmpty() || straps.isNotEmpty()),
            ),
            AlertWatch("Blood oxygen", if (oxygen.isEmpty()) "Needs a device that measures it" else "From ${list(oxygen)}", oxygen.isNotEmpty()),
            AlertWatch(
                "Signs of getting ill",
                when {
                    !settings.illness -> "Turned off"
                    nights < AlertRules.BASELINE_MIN -> "Learning your usual: ${AlertRules.BASELINE_MIN - nights} more nights"
                    else -> "Resting heart rate, HRV, temperature and breathing against your usual"
                },
                settings.illness && nights >= AlertRules.BASELINE_MIN,
            ),
        ) + extraWatching(userId, settings, refs, from(Metric.HEART_RATE), oxygen)
    }

    /**
     * Each alert that starts off, with what it watches for (its thresholds, plainly) whether it's on
     * or not, and where it's on, what it reads from or still needs.
     */
    private suspend fun extraWatching(userId: String, settings: AlertSettings, refs: Map<String, DeviceRef>, heart: List<String>, oxygen: List<String>): List<AlertWatch> {
        val x = settings.extras
        if (com.health.api.ExtraAlert.entries.none { x.on(it) }) return com.health.api.ExtraAlert.entries.map { AlertWatch(it.label, "Turned off. ${it.help}", false) }
        val now = clock()
        val recent = services.records.samples(userId, now - 30 * DAY, now + MINUTE, listOf(Metric.SKIN_TEMPERATURE, Metric.RESPIRATORY_RATE, Metric.WEIGHT, Metric.BODY_TEMPERATURE))
        fun from(metric: Metric, scale: Boolean = false) =
            recent.filter { it.metric == metric && (!scale || !it.manual) }.map { refs[it.deviceId]?.name ?: it.deviceName }.distinct()
        val skin = from(Metric.SKIN_TEMPERATURE)
        val breathing = from(Metric.RESPIRATORY_RATE)
        val scale = from(Metric.WEIGHT, scale = true)
        val thermometer = from(Metric.BODY_TEMPERATURE)
        val bp = if (x.bloodPressure) services.tracking.vitals.bloodPressure(userId, now - 30 * DAY, now + MINUTE).isNotEmpty() else false
        val glucose = if (x.glucose) services.tracking.vitals.glucose(userId, now - 30 * DAY, now + MINUTE).isNotEmpty() else false
        fun list(names: List<String>) = "From ${names.joinToString(", ")}."
        return com.health.api.ExtraAlert.entries.map { a ->
            val (has, source) = when (a) {
                com.health.api.ExtraAlert.FEVER -> (skin.isNotEmpty() || thermometer.isNotEmpty()) to
                    (if (skin.isEmpty() && thermometer.isEmpty()) "Needs a ring or watch that measures skin temperature, or a thermometer's readings." else list((skin + thermometer).distinct()))
                com.health.api.ExtraAlert.THERMOMETER -> thermometer.isNotEmpty() to
                    (if (thermometer.isEmpty()) "Needs a thermometer's readings: a Bluetooth thermometer, or entered by hand." else list(thermometer))
                com.health.api.ExtraAlert.INFECTION -> (skin.isNotEmpty() && heart.isNotEmpty()) to
                    (if (skin.isEmpty() || heart.isEmpty()) "Needs a ring or watch that measures skin temperature and heart rate, and breathing." else list((skin + heart + breathing).distinct()))
                com.health.api.ExtraAlert.FAST_BREATHING -> breathing.isNotEmpty() to (if (breathing.isEmpty()) "Needs a device that measures breathing rate." else list(breathing))
                com.health.api.ExtraAlert.OXYGEN_AT_REST -> oxygen.isNotEmpty() to (if (oxygen.isEmpty()) "Needs a device that measures blood oxygen." else list(oxygen))
                com.health.api.ExtraAlert.BLOOD_PRESSURE -> bp to (if (bp) "From your blood pressure readings." else "Needs blood pressure readings, from a monitor or entered in Vitals.")
                com.health.api.ExtraAlert.GLUCOSE -> glucose to (if (glucose) "From your glucose readings." else "Needs glucose readings, from a meter or sensor or entered in Vitals.")
                com.health.api.ExtraAlert.WEIGHT_GAIN -> scale.isNotEmpty() to (if (scale.isEmpty()) "Needs a scale that sends its weigh-ins." else list(scale))
            }
            when {
                !x.on(a) -> AlertWatch(a.label, "Turned off. ${a.help}", false)
                else -> AlertWatch(a.label, "$source ${a.help}", has)
            }
        }
    }

    // ---- Notifications and appointments ----

    override suspend fun reminders(userId: String, profile: Profile, from: Long, to: Long): List<Reminder> {
        check(userId)
        val settings = settings(userId)
        if (!settings.enabled) return emptyList()
        val due = db.tx {
            query("SELECT id, level, created_at, seen_at, dismissed_at, data, updated_at FROM health_alerts WHERE user_id = ? AND dismissed_at IS NULL AND updated_at >= ? AND updated_at < ?", userId, from, to) {
                Stored(it.string("id"), AlertLevel.valueOf(it.string("level")), it.long("updated_at"), it.longOrNull("seen_at"), it.longOrNull("dismissed_at"), it.string("data"))
            }
        }
        return due.mapNotNull { s ->
            val a = open(userId, s) ?: return@mapNotNull null
            Reminder(
                key = "alert:${a.id}:${a.level.name}",
                at = s.createdAt,
                event = WebhookEvent.HEALTH_ALERT,
                title = a.title,
                body = a.body.substringBefore(". ").let { if (it.endsWith(".")) it else "$it." },
                privateTitle = if (a.level == AlertLevel.URGENT) "An urgent health alert" else "A health alert",
                privateBody = "Open the app to see it",
                url = "/alerts",
                data = json("level" to a.level.name.lowercase()),
                detailedData = json("level" to a.level.name.lowercase(), "kind" to a.kind.name.lowercase(), "title" to a.title),
                push = settings.notify,
            )
        }
    }

    override suspend fun questions(userId: String, profile: Profile, since: LocalDate, to: LocalDate): List<SuggestedQuestion> {
        val zone = services.profiles.days(userId)
        val worth = setOf(AlertLevel.URGENT, AlertLevel.DOCTOR)
        val explained = setOf(AlertFeedback.ACTIVE, AlertFeedback.EXPECTED, AlertFeedback.DEVICE)
        return stored(userId, "created_at >= ? AND created_at < ?", zone.start(since), zone.end(to)).mapNotNull { open(userId, it) }
            .filter { it.level in worth && it.feedback !in explained }
            .distinctBy { it.kind }
            .map { a -> SuggestedQuestion("My ${a.kind.label.lowercase()} on ${zone.dateOf(a.start)}: what could cause it, and should it be checked?", a.body) }
    }

    // ---- Today's feed (the person's own: never shared)

    /** The alerts that began on the day, after a fresh look. Ones that could need care now say when to call emergency services. */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        if (!settings(userId).enabled) return emptyList()
        check(userId)
        val zone = services.profiles.days(userId)
        return stored(userId, "start_at >= ? AND start_at < ?", zone.start(from), zone.end(to)).mapNotNull { open(userId, it) }.map { a ->
            TimelineItem(
                Feed.id(TimelineKind.HEALTH_ALERT, a.id), TimelineKind.HEALTH_ALERT, a.start, end = a.end, title = a.title, detail = line(a),
                page = AppPage.ALERTS, ref = a.id,
            )
        }
    }

    /** Alerts not put away yet (from the last day and a half), with Open: most serious first. */
    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> = active(userId).map { a ->
        NowItem(
            id = "alert:${a.id}",
            kind = NowKind.HEALTH_ALERT,
            title = a.title,
            detail = line(a),
            page = AppPage.ALERTS,
            action = NowAction("Open", NowAction.ALERT_OPEN, mapOf("alertId" to a.id)),
            priority = when (a.level) {
                AlertLevel.URGENT -> 100
                AlertLevel.DOCTOR -> 90
                AlertLevel.WATCH -> 60
            },
            at = a.start,
        )
    }

    /** One line: for an alert that could need care now, when to call emergency services; otherwise what happened. */
    private fun line(a: HealthAlert): String {
        val sentences = (if (a.level == AlertLevel.URGENT) a.advice else a.body).split(Regex("(?<=\\.) ")).map { it.trim() }.filter { it.isNotEmpty() }
        val pick = if (a.level == AlertLevel.URGENT) sentences.firstOrNull { "emergency" in it.lowercase() } ?: AlertRules.EMERGENCY else sentences.firstOrNull() ?: a.title
        return if (pick.endsWith(".")) pick else "$pick."
    }

    companion object {
        const val KEY = "alerts.settings"

        /** What the person's answers taught the illness check ([AlertRules.IllnessTuning]): sealed, under their own key where they have one. */
        const val TUNING_KEY = "alerts.tuning"

        /** Symptoms noted that count as dizziness or faintness, with a low blood pressure. */
        private val DIZZY = listOf("dizz", "faint", "light-head", "lighthead", "light head", "vertigo")
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        private const val DAY = 24 * HOUR
        const val CHECK_EVERY_MS = MINUTE
        const val LOOKBACK_MS = 36 * HOUR

        /** Most serious highest. */
        fun severity(level: AlertLevel) = AlertLevel.entries.size - level.ordinal

        const val LIMITS = "These are a heads-up from consumer devices, not a diagnosis, and they can't catch everything: a ring or watch can't tell your heart's rhythm, " +
            "and a quiet day here doesn't mean all is well. If you feel unwell, trust that over any reading, and if it could be an emergency, call your local emergency number."
    }
}
