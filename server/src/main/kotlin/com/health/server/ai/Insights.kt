package com.health.server.ai

import com.health.api.AccessKind
import com.health.api.AiAuditEntry
import com.health.api.AiFix
import com.health.api.AiInsight
import com.health.api.AiInsightAction
import com.health.api.AiInsightFeedback
import com.health.api.AiInsightKind
import com.health.api.AiInsightSettings
import com.health.api.AiInsights
import com.health.api.ApiJson
import com.health.api.AppPage
import com.health.api.Metric
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.Profile
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import com.health.api.User
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.care.SharedView
import com.health.server.keys.KeyLocked
import com.health.server.platform.FeatureHooks
import com.health.server.platform.Feed
import com.health.server.util.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.time.LocalDate

/**
 * "What your assistant noticed": every few hours, for each person who turned it on, the app's own
 * data checks ([DataQuality]: no AI, nothing leaves the server) and, where the assistant is set up
 * and they consented to it, a short summary of their own data ([InsightDigest]) read by the model
 * they use, its notes checked ([InsightCheck]) before any is kept. Kept sealed in `ai_insights`
 * (under their own key where they have one), the person's own: never shared with viewers, never
 * offered to connector links or the assistant's tools. The model runs only when there's something
 * new to read, and each run is in the person's access history (counts only, never what it said).
 */
class InsightService(private val services: Services) : FeatureHooks {
    override val module: Module? = null
    override val ownOnly: Boolean = true
    private val log = LoggerFactory.getLogger("samh.ai")
    private val db get() = services.db
    private val clock get() = services.clock
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val round = Mutex()

    // ---------------------------------------------------------------- Settings

    /** Kept with the server's key (the scheduler reads who turned it on without theirs); only switches. */
    suspend fun settings(userId: String): AiInsightSettings =
        services.userSettings.get(userId, SETTINGS_KEY, AiInsightSettings.serializer()) ?: AiInsightSettings()

    suspend fun putSettings(user: User, input: AiInsightSettings): AiInsightSettings {
        val before = settings(user.id)
        if (input.enabled && !before.enabled && !services.ai.store.settings().allowInsights) {
            throw ApiError.forbidden("Your server's admin hasn't turned on the assistant's insights")
        }
        val saved = services.userSettings.put(user.id, SETTINGS_KEY, input, AiInsightSettings.serializer())
        if (before.enabled != saved.enabled) {
            services.access.record(user.id, AccessKind.ASSISTANT, if (saved.enabled) "Turned on what your assistant noticed: it reads a summary of your data every few hours" else "Turned off what your assistant noticed")
        }
        if (before.dataChecks != saved.dataChecks) {
            services.access.record(user.id, AccessKind.ASSISTANT, if (saved.dataChecks) "Turned on the checks on your data (on this server, no AI)" else "Turned off the checks on your data")
        }
        if (!saved.dataChecks) db.tx { update("DELETE FROM ai_insights WHERE user_id = ? AND kind = ?", user.id, AiInsightKind.DATA.name) }
        return saved
    }

    /** When it last ran for a person, and what it read then (a hash): sealed under their own key. */
    @Serializable
    private data class State(val lastRunAt: Long? = null, val digestHash: String? = null, val lastModelAt: Long? = null)

    private suspend fun state(userId: String) = services.userSettings.get(userId, STATE_KEY, State.serializer()) ?: State()

    // ---------------------------------------------------------------- What's kept

    /** What a row holds, sealed. */
    @Serializable
    private data class Body(
        val title: String,
        val body: String,
        val module: Module? = null,
        val page: AppPage? = null,
        val model: String? = null,
        val fix: AiFix? = null,
    )

    private class Row(
        val id: String, val key: String, val kind: AiInsightKind, val createdAt: Long, val updatedAt: Long,
        val seenAt: Long?, val dismissedAt: Long?, val feedback: AiInsightFeedback?, val data: String,
    )

    private fun context(userId: String, id: String) = "ai_insight:$userId:$id"

    private suspend fun rows(userId: String, where: String = "1 = 1", vararg args: Any?): List<Row> = db.tx {
        query("SELECT * FROM ai_insights WHERE user_id = ? AND $where ORDER BY updated_at DESC", userId, *args) {
            Row(
                it.string("id"), it.string("key"), runCatching { AiInsightKind.valueOf(it.string("kind")) }.getOrDefault(AiInsightKind.PATTERN),
                it.long("created_at"), it.long("updated_at"), it.longOrNull("seen_at"), it.longOrNull("dismissed_at"),
                it.stringOrNull("feedback")?.let { f -> runCatching { AiInsightFeedback.valueOf(f) }.getOrNull() }, it.string("data"),
            )
        }
    }

    private fun open(userId: String, r: Row): AiInsight? = try {
        val b = ApiJson.decodeFromString(Body.serializer(), services.personal.open(userId, r.data, context(userId, r.id)))
        AiInsight(r.id, r.kind, b.title, b.body, b.module, b.page, b.model, r.createdAt, r.updatedAt, r.feedback, r.dismissedAt, b.fix)
    } catch (e: KeyLocked) {
        throw e
    } catch (e: Exception) {
        log.warn("An insight couldn't be opened: {}", e.javaClass.simpleName)
        null
    }

    /** Keeps one: new, or the one with its key brought up to date (put away stays put away). True if it's new. */
    private suspend fun keep(userId: String, key: String, kind: AiInsightKind, body: Body, now: Long): Boolean {
        val existing = db.tx { one("SELECT id FROM ai_insights WHERE user_id = ? AND key = ?", userId, key) { it.string("id") } }
        val id = existing ?: Random.id()
        val sealed = services.personal.seal(userId, ApiJson.encodeToString(Body.serializer(), body), context(userId, id))
        db.tx {
            if (existing == null) {
                update("INSERT INTO ai_insights (id, user_id, key, kind, created_at, updated_at, data) VALUES (?, ?, ?, ?, ?, ?, ?)", id, userId, key, kind.name, now, now, sealed)
            } else {
                update("UPDATE ai_insights SET kind = ?, data = ? WHERE id = ?", kind.name, sealed, id)
            }
        }
        return existing == null
    }

    // ---------------------------------------------------------------- For the apps

    /** The last fortnight's insights and today's data checks, newest first, with why nothing new is coming where it isn't. */
    suspend fun list(user: User, days: Int = 14): AiInsights {
        val settings = settings(user.id)
        val since = clock() - days.coerceIn(1, 90) * DAY
        val insights = rows(user.id, "(updated_at >= ? OR (kind = ? AND dismissed_at IS NULL))", since, AiInsightKind.DATA.name).mapNotNull { open(user.id, it) }
        val endpoint = com.health.server.keys.lockedOr(null) { services.ai.endpointFor(user.id) }
        return AiInsights(
            insights = insights,
            settings = settings,
            lastRunAt = state(user.id).lastRunAt,
            waiting = if (settings.enabled) waiting(user.id, endpoint) else null,
            model = endpoint?.label,
            cloud = endpoint?.cloud ?: false,
        )
    }

    /** Why the model isn't writing insights for this person, in words; null when it is. */
    private suspend fun waiting(userId: String, endpoint: ModelEndpoint?): String? = when {
        !services.ai.store.settings().allowInsights -> "Your server's admin has turned off the assistant's insights."
        endpoint == null -> "The assistant isn't set up on this server yet. The app's own data checks still work."
        services.ai.consentFor(userId, endpoint) == null -> "Turn on the assistant for yourself first, in Settings › AI assistant, and choose what it may see."
        !services.privacy.allows(userId, endpoint.path) -> "Paused in Settings › Where your data goes."
        else -> null
    }

    suspend fun act(user: User, id: String, action: AiInsightAction): AiInsight {
        val row = rows(user.id, "id = ?", id).firstOrNull() ?: throw ApiError.notFound("That insight isn't here any more")
        val now = clock()
        db.tx {
            if (action.feedback != null) update("UPDATE ai_insights SET feedback = ? WHERE id = ? AND user_id = ?", action.feedback!!.name, id, user.id)
            if (action.dismiss || action.feedback == AiInsightFeedback.FIXED) update("UPDATE ai_insights SET dismissed_at = COALESCE(dismissed_at, ?) WHERE id = ? AND user_id = ?", now, id, user.id)
        }
        return rows(user.id, "id = ?", row.id).firstOrNull()?.let { open(user.id, it) } ?: throw ApiError.notFound("That insight isn't here any more")
    }

    /** The person has seen the card: Right now stops showing what's on it. */
    suspend fun seen(user: User) {
        db.tx { update("UPDATE ai_insights SET seen_at = ? WHERE user_id = ? AND seen_at IS NULL", clock(), user.id) }
    }

    // ---------------------------------------------------------------- Today

    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        if (!settings(userId).enabled) return emptyList()
        val zone = services.profiles.days(userId)
        return rows(userId, "created_at >= ? AND created_at < ? AND kind <> ?", zone.start(from), zone.end(to), AiInsightKind.DATA.name).mapNotNull { open(userId, it) }.map { i ->
            TimelineItem(Feed.id(TimelineKind.INSIGHT, i.id), TimelineKind.INSIGHT, i.createdAt, title = i.title, detail = "Your assistant noticed · ${i.model ?: "your model"}", page = AppPage.BODY, ref = i.id)
        }
    }

    /** New and not seen yet (from the last day and a half): one at a time, gently. */
    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        val settings = settings(userId)
        if (!settings.enabled && !settings.dataChecks) return emptyList()
        val fresh = rows(userId, "seen_at IS NULL AND dismissed_at IS NULL AND updated_at >= ?", at - 36 * HOUR).mapNotNull { open(userId, it) }
            .filter { it.kind != AiInsightKind.DATA || settings.dataChecks }
        val pick = fresh.firstOrNull { it.kind == AiInsightKind.DATA } ?: fresh.firstOrNull() ?: return emptyList()
        return listOf(
            NowItem(
                id = "insight:${pick.id}",
                kind = NowKind.INSIGHT,
                title = pick.title,
                detail = if (pick.kind == AiInsightKind.DATA) "From the checks on your data" else "Your assistant noticed",
                page = AppPage.BODY,
                action = NowAction("Open", NowAction.INSIGHT_OPEN, mapOf("insightId" to pick.id)),
                priority = if (pick.kind == AiInsightKind.DATA) 35 else 25,
                at = pick.createdAt,
            ),
        )
    }

    // ---------------------------------------------------------------- Running

    /** Starts a round in the background (the scheduler calls this each minute: only those due run). */
    fun startRound(now: Long) {
        if (round.isLocked || !services.ha.runsJobs) return
        scope.launch { runCatching { runDue(now) }.onFailure { log.warn("The insights round failed: {}", it.javaClass.simpleName) } }
    }

    /** Everyone who turned insights or data checks on and is due. */
    suspend fun runDue(now: Long) {
        if (!round.tryLock()) return
        try {
            for (user in services.users.list()) {
                if (user.disabled) continue
                val settings = runCatching { settings(user.id) }.getOrNull() ?: continue
                if (!settings.enabled && !settings.dataChecks) continue
                try {
                    // With their own key, only while it's in hand: otherwise it waits for one of their devices.
                    services.keys.background(user.id, JOB) {
                        val state = state(user.id)
                        if (state.lastRunAt == null || now - state.lastRunAt >= EVERY) run(user, now)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Insights for one person failed: {}", e.javaClass.simpleName)
                }
            }
        } finally {
            round.unlock()
        }
    }

    /** "Look now": a run straight away, at most every few minutes. */
    suspend fun runNow(user: User): Ran {
        val now = clock()
        val last = state(user.id).lastRunAt
        if (last != null && now - last < 5 * 60_000L) throw ApiError.tooMany("It looked a moment ago; try again in a few minutes")
        return run(user, now)
    }

    /** What one run did: data findings kept, notes the model proposed, and how many passed the checks. */
    data class Ran(val findings: Int, val proposed: Int, val kept: Int, val model: String?, val skipped: String? = null)

    /** One run for [user] now (the scheduler's, or "Look now"). */
    suspend fun run(user: User, now: Long = clock()): Ran {
        val settings = settings(user.id)
        val state = state(user.id)
        var findings = 0
        if (settings.dataChecks) findings = dataChecks(user, now)
        if (!settings.enabled) {
            services.userSettings.put(user.id, STATE_KEY, state.copy(lastRunAt = now), State.serializer())
            return Ran(findings, 0, 0, null, "Insights are off")
        }
        val endpoint = services.ai.endpointFor(user.id)
        val consent = endpoint?.let { services.ai.consentFor(user.id, it) }
        val why = when {
            !services.ai.store.settings().allowInsights -> "Turned off by the admin"
            endpoint == null -> "No model set up"
            consent == null -> "No consent for this model"
            !services.privacy.allows(user.id, endpoint.path) -> "Paused"
            else -> null
        }
        if (why != null || endpoint == null || consent == null) {
            services.userSettings.put(user.id, STATE_KEY, state.copy(lastRunAt = now), State.serializer())
            return Ran(findings, 0, 0, null, why)
        }
        val modules = consent.modules - AiTools.NEVER
        val earlier = rows(user.id, "updated_at >= ? AND kind <> ?", now - 21 * DAY, AiInsightKind.DATA.name).mapNotNull { open(user.id, it) }.map { it.title }
        val input = digestInput(user.id, modules, now)
        val digest = InsightDigest.build(input.copy(earlier = earlier))
        val hash = InsightDigest.build(input).hash
        // Nothing new since it last read: no request (a day on, it looks again anyway).
        if (digest.empty || (hash == state.digestHash && state.lastModelAt != null && now - state.lastModelAt < DAY)) {
            services.userSettings.put(user.id, STATE_KEY, state.copy(lastRunAt = now), State.serializer())
            return Ran(findings, 0, 0, null, if (digest.empty) "Not enough data yet" else "Nothing new")
        }
        val answer = services.ai.complete(endpoint, InsightPrompt.SYSTEM, InsightPrompt.request(digest.text), InsightPrompt.SCHEMA, 3_000)
        val proposed = if (answer.refused) emptyList() else InsightCheck.parse(answer.text).orEmpty()
        val checked = InsightCheck.check(proposed, digest.text, digest.modules, earlier)
        val label = if (endpoint.kind == com.health.api.AiProviderKind.SELF_HOSTED) "${answer.model} on ${endpoint.host ?: "a home network"}" else answer.model
        var fresh = 0
        for (p in checked.kept) {
            val key = "ai:${p.area?.let(InsightDigest::area) ?: "general"}:${InsightCheck.normal(p.title)}"
            val page = p.area?.let { AppPage.of(it) }
            if (keep(user.id, key, p.kind, Body(p.title, p.body, p.area, page, label), now)) fresh++
        }
        if (checked.dropped.isNotEmpty()) log.info("Insights: {} of {} notes didn't pass the checks ({})", checked.dropped.size, proposed.size, checked.dropped.map { it.second }.distinct().joinToString())
        services.ai.store.audit(user.id, AiAuditEntry(now, AiStore.INSIGHTS_KIND, digest.modules, emptyList(), label, answer.inputTokens, answer.outputTokens))
        services.access.daily(
            user.id, "ai.insights", AccessKind.ASSISTANT,
            "The assistant read a summary of ${digest.modules.size} feature${if (digest.modules.size == 1) "" else "s"} (${endpoint.who}) and noticed $fresh new thing${if (fresh == 1) "" else "s"}",
        )
        services.userSettings.put(user.id, STATE_KEY, State(now, hash, now), State.serializer())
        return Ran(findings, proposed.size, checked.kept.size, label)
    }

    /** The summary's input for [modules] of the person's own data (also what a model without tools answers from). */
    private suspend fun digestInput(userId: String, modules: Set<Module>, now: Long): InsightDigest.Input {
        val zone = services.profiles.days(userId)
        val today = zone.dateOf(now)
        val days = services.days.trends(userId, null, today, InsightDigest.DAYS).days.map { SharedView.limit(it, modules) }
        val alerts = runCatching { services.alerts.list(userId, 14).alerts }.getOrElse { if (it is KeyLocked) throw it else emptyList() }
            .map { "${it.title} (${zone.dateOf(it.start)})" }
        val notes = if (settings(userId).dataChecks) rows(userId, "kind = ? AND dismissed_at IS NULL", AiInsightKind.DATA.name).mapNotNull { open(userId, it) }.map { it.title } else emptyList()
        return InsightDigest.Input(today, days, modules, services.profiles.get(userId).units, alerts, notes)
    }

    /** The summary a model without tools answers questions from. */
    suspend fun digest(userId: String, modules: Set<Module>): InsightDigest.Digest = InsightDigest.build(digestInput(userId, modules, clock()))

    /** The app's own checks: kept as DATA rows; ones no longer found go (unless put away, so they don't come back). */
    private suspend fun dataChecks(user: User, now: Long): Int {
        val from = now - DataQuality.LOOKBACK_DAYS * DAY
        val records = services.records
        val heartFrom = now - 7 * DAY
        val samples = records.samples(user.id, from, now + DAY, listOf(Metric.WEIGHT, Metric.SPO2, Metric.BODY_TEMPERATURE)) +
            records.samples(user.id, heartFrom, now + DAY, listOf(Metric.HEART_RATE))
        val activity = db.tx {
            query(
                "SELECT device_id, MAX(start) AS last, COUNT(DISTINCT start / 86400000) AS days FROM samples WHERE user_id = ? AND start >= ? AND start <= ? GROUP BY device_id",
                user.id, from, now + DAY,
            ) { it.string("device_id") to (it.long("last") to it.int("days")) }
        }.toMap()
        val found = DataQuality.find(
            DataQuality.Input(
                now = now,
                days = services.profiles.days(user.id),
                units = services.profiles.get(user.id).units,
                devices = services.devices.list(user.id),
                samples = samples,
                sleep = records.sleep(user.id, from, now + DAY),
                workouts = records.workouts(user.id, from, now + DAY),
                activity = activity,
            ),
        )
        val keys = found.map { "data:${it.key}" }.toSet()
        for (f in found) keep(user.id, "data:${f.key}", AiInsightKind.DATA, Body(f.title, f.body, f.module, f.fix?.page, null, f.fix), now)
        db.tx {
            val gone = query("SELECT id, key, dismissed_at FROM ai_insights WHERE user_id = ? AND kind = ?", user.id, AiInsightKind.DATA.name) {
                Triple(it.string("id"), it.string("key"), it.longOrNull("dismissed_at"))
            }.filter { (_, key, dismissed) -> key !in keys && (dismissed == null || now - dismissed > 30 * DAY) }
            gone.forEach { (id) -> update("DELETE FROM ai_insights WHERE id = ?", id) }
        }
        // Old notes from the model go after three months.
        db.tx { update("DELETE FROM ai_insights WHERE user_id = ? AND kind <> ? AND updated_at < ?", user.id, AiInsightKind.DATA.name, now - 90 * DAY) }
        return found.size
    }

    companion object {
        const val JOB = "The assistant's insights"
        const val SETTINGS_KEY = com.health.server.keys.UserSettingsKeys.AI_INSIGHTS
        const val STATE_KEY = "ai.insights.state"
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR

        /** How often each person's run comes round. */
        const val EVERY = 3 * HOUR
    }
}

/** What the model is asked, and the shape of its answer. Shared with the model test. */
object InsightPrompt {
    val SYSTEM = """
        You look over a short summary of one person's own health data, from an app they run themselves, and point out up to
        three things they may find useful: a trend, a pattern between two things, something small worth trying, or something
        going well. Rules:
        - Use only numbers that appear in the summary, as written (rounded is fine). Never work out or invent a number.
        - Only write about the areas the summary says you may mention.
        - You are not a doctor. Never name a condition or illness, diagnose, or suggest starting, stopping or changing any
          medicine or dose. Don't give emergency advice and don't go over the health alerts the app already raised.
        - Don't repeat anything listed as already noticed or as a data note.
        - Be kind, plain and brief: a title of under ten words and one to three short sentences. Never assume anyone's gender
          or body; no judgement about weight, food or effort.
        - If nothing is worth saying, return an empty list.
        Answer with JSON only, like: {"insights":[{"kind":"trend","area":"sleep","title":"…","body":"…"}]}
        kind is one of trend, pattern, nudge, celebration; area is one of the areas you may mention.
    """.trimIndent()

    fun request(digest: String) = "Here is the summary.\n\n$digest"

    val SCHEMA: JsonObject = Json.parseToJsonElement(
        """{"type":"object","properties":{"insights":{"type":"array","items":{"type":"object","properties":{""" +
            """"kind":{"type":"string","enum":["trend","pattern","nudge","celebration"]},"area":{"type":"string"},"title":{"type":"string"},"body":{"type":"string"}},""" +
            """"required":["kind","area","title","body"],"additionalProperties":false}}},"required":["insights"],"additionalProperties":false}""",
    ).jsonObject
}
