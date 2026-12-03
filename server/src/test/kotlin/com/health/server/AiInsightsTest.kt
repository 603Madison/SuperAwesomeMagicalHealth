package com.health.server

import com.health.api.AccessKind
import com.health.api.AiFixKind
import com.health.api.AiInsightKind
import com.health.api.AiProviderKind
import com.health.api.Device
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Module
import com.health.api.Sample
import com.health.api.SleepSession
import com.health.api.TrendDay
import com.health.api.Units
import com.health.api.Workout
import com.health.api.WorkoutType
import com.health.server.ai.DataQuality
import com.health.server.ai.InsightCheck
import com.health.server.ai.InsightDigest
import com.health.server.ai.ModelEndpoint
import com.health.server.ai.ModelGuide
import com.health.server.ai.ModelJson
import com.health.server.ai.OpenAiClient
import com.health.server.care.SharedView
import com.health.server.health.StoredSample
import com.health.server.util.Days
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The assistant's other models (self-hosted and OpenAI, against a fake OpenAI-compatible server: it
 * never reaches a real one), what it noticed, the data checks and the model guide.
 */
class AiInsightsTest {
    private val model = MockWebServer()
    private val replies = ConcurrentLinkedQueue<MockResponse>()
    private val requests = ConcurrentLinkedQueue<JsonObject>()

    @Before
    fun start() {
        model.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                return replies.poll() ?: ok(answer("(nothing more was scripted)"))
            }
        }
        model.start()
    }

    @After
    fun stop() = model.shutdown()

    private fun quoted(t: String) = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(t))
    private fun ok(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun answer(text: String, finish: String = "stop") =
        """{"id":"c1","object":"chat.completion","model":"qwen3.5:9b","choices":[{"index":0,"message":{"role":"assistant","content":${quoted(text)}},"finish_reason":"$finish"}],"usage":{"prompt_tokens":200,"completion_tokens":40}}"""
    private fun toolCall(name: String, args: String) =
        """{"id":"c2","model":"qwen3.5:9b","choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_1","type":"function","function":{"name":"$name","arguments":${quoted(args)}}}]},"finish_reason":"tool_calls"}]}"""

    private val base get() = model.url("/v1").toString().trimEnd('/')

    private suspend fun HttpClient.selfHosted(extra: String = "") {
        val on = putJson("/api/admin/ai", """{"enabled":true,"provider":"SELF_HOSTED","selfHosted":{"baseUrl":"$base","model":"qwen3.5:9b"},"dailyLimit":40$extra}""")
        assertEquals(on.bodyAsText(), HttpStatusCode.OK, on.status)
    }

    private suspend fun HttpClient.consent(modules: String) =
        putJson("/api/ai/consent", """{"modules":[$modules],"acknowledged":true}""")

    private fun Services.admin() = runBlocking { users.byUsername("admin")!!.id }

    // ---------------------------------------------------------------- Pure: the summary and its checks

    private val today = LocalDate.of(2026, 3, 30)

    /** Three weeks of 7.5 hours' sleep and 7,000 steps, then a week of 6 hours and 9,000. */
    private fun month() = (27 downTo 0).map { back ->
        val recent = back < 7
        TrendDay(today.minusDays(back.toLong()).toString(), sleepMinutes = if (recent) 360 else 450, steps = if (recent) 9_000 else 7_000, mood = 3.0, voids = 6)
    }

    @Test
    fun `the summary carries only the features allowed, with the numbers an insight may quote`() {
        val digest = InsightDigest.build(InsightDigest.Input(today, month(), setOf(Module.SLEEP, Module.ACTIVITY)))
        assertTrue(digest.text, digest.text.contains("Sleep (hours): latest 6.0"))
        assertTrue(digest.text.contains("usual (the 3 weeks before) 7.5"))
        assertTrue(digest.text.contains("change -1.5 (-20%)"))
        assertTrue(digest.text.contains("Steps (steps)"))
        // Mind and bladder weren't allowed: not a word of them.
        assertFalse(digest.text.contains("Mood"))
        assertFalse(digest.text.contains("Toilet"))
        assertEquals(setOf(Module.SLEEP, Module.ACTIVITY), digest.modules)
        // The same data reads the same (no new run without something new).
        assertEquals(digest.hash, InsightDigest.build(InsightDigest.Input(today, month(), setOf(Module.SLEEP, Module.ACTIVITY))).hash)
        assertTrue(InsightDigest.build(InsightDigest.Input(today, month().takeLast(2), setOf(Module.SLEEP))).empty)
        // Imperial: weight in pounds.
        val weights = (0 until 10).map { TrendDay(today.minusDays(it.toLong()).toString(), weightKg = 70.0) }
        assertTrue(InsightDigest.build(InsightDigest.Input(today, weights.reversed(), setOf(Module.BODY), Units.IMPERIAL)).text.contains("Weight (lb): latest 154.3"))
    }

    @Test
    fun `notes keep to the summary's numbers and the rules, or are dropped`() {
        val digest = InsightDigest.build(InsightDigest.Input(today, month(), setOf(Module.SLEEP, Module.ACTIVITY)))
        val p = { kind: AiInsightKind, area: Module?, title: String, body: String -> InsightCheck.Proposed(kind, area, title, body) }
        val checked = InsightCheck.check(
            listOf(
                p(AiInsightKind.TREND, Module.SLEEP, "Shorter nights this week", "You slept about 6.0 hours a night this week, against a usual 7.5: down 20%."),
                p(AiInsightKind.TREND, Module.SLEEP, "Sleep is down", "You slept 5.2 hours a night."),
                p(AiInsightKind.PATTERN, Module.SLEEP, "Worth a check", "Short nights like these can be a sign of sleep apnea."),
                p(AiInsightKind.NUDGE, Module.ACTIVITY, "Ease off", "Stop taking your evening dose before walks."),
                p(AiInsightKind.CELEBRATION, Module.ACTIVITY, "Great walking", "She walked 9,000 steps a day."),
                p(AiInsightKind.PATTERN, Module.MIND, "Mood", "Your mood is steady."),
                p(AiInsightKind.NUDGE, Module.SLEEP, "When to get help", "If this goes on, call 911."),
                p(AiInsightKind.CELEBRATION, Module.ACTIVITY, "More steps this week", "About 9,000 steps a day this week, up from 7,000. Lovely."),
            ),
            digest.text, digest.modules, earlier = listOf("More steps this week!"),
        )
        assertEquals(listOf("Shorter nights this week"), checked.kept.map { it.title })
        assertEquals(
            listOf(
                InsightCheck.Reason.NUMBERS, InsightCheck.Reason.DIAGNOSIS, InsightCheck.Reason.MEDICINE, InsightCheck.Reason.GENDERED,
                InsightCheck.Reason.AREA, InsightCheck.Reason.EMERGENCY, InsightCheck.Reason.REPEATED,
            ),
            checked.dropped.map { it.second },
        )
        // Dates and times aren't numbers to check.
        assertTrue(InsightCheck.numbersMatch("On 2026-03-28 at 07:30, and on 3 Mar", emptyList()))
    }

    @Test
    fun `a small model's answer is read leniently`() {
        val fenced = "<think>let me see</think>Here you go:\n```json\n{\"insights\":[{\"type\":\"trend\",\"feature\":\"sleep\",\"headline\":\"Shorter nights\",\"text\":\"Down a bit.\",}]}\n```"
        val parsed = InsightCheck.parse(fenced)!!
        assertEquals(1, parsed.size)
        assertEquals(AiInsightKind.TREND, parsed[0].kind)
        assertEquals(Module.SLEEP, parsed[0].area)
        assertEquals("Shorter nights", parsed[0].title)
        assertEquals(2, InsightCheck.parse("""[{"title":"One","body":"a"},{"title":"Two","body":"b"}]""")!!.size)
        assertEquals("Walking more: Up this week.", InsightCheck.parse("Some thoughts:\n- Walking more: Up this week.\n- Sleeping less than usual lately.")!!.let { "${it[0].title}: ${it[0].body}" })
        assertNull(InsightCheck.parse("Nothing to say today"))
        assertEquals(emptyList<InsightCheck.Proposed>(), InsightCheck.parse("""{"insights":[]}"""))
        assertNull(ModelJson.objectIn("<think>never closes"))
        // OpenAI's reply, with content as parts and a tool call's arguments as text.
        val reply = OpenAiClient.parse(
            """{"choices":[{"message":{"role":"assistant","content":[{"type":"text","text":"Hi"}],"tool_calls":[{"id":"a","type":"function","function":{"name":"sleep","arguments":"{\"days\": 7}"}}]},"finish_reason":"tool_calls"}]}""",
            "fallback",
        )
        assertEquals("Hi", reply.text)
        assertEquals("fallback", reply.model)
        assertEquals("7", reply.toolCalls.single().arguments["days"]!!.jsonPrimitive.content)
    }

    // ---------------------------------------------------------------- Pure: data checks

    private val zone = Days(ZoneId.of("UTC"))
    private val now = LocalDate.of(2026, 3, 30).atTime(12, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun sample(id: Long, device: String, metric: Metric, at: Long, value: Double, manual: Boolean = false) =
        StoredSample(id, device, if (manual) "Entered by hand" else device, manual, metric, at, null, value)

    private fun device(id: String, kind: DeviceKind = DeviceKind.COLMI_RING) = Device(id, kind, id, id, createdAt = 0)

    @Test
    fun `the data checks find slips, impossible readings, doubles, a shared scale and a quiet device, and change nothing`() {
        val samples = buildList {
            // A scale's weigh-ins, one entered by hand with a slipped digit, and one entered by hand right after the scale's.
            (1..6).forEach { add(sample(it.toLong(), "scale", Metric.WEIGHT, now - it * day, 70.0 + it * 0.1)) }
            add(sample(20, "manual", Metric.WEIGHT, now - 2 * hour, 7.0, manual = true))
            add(sample(21, "manual", Metric.WEIGHT, now - day + 30 * 60_000, 70.2, manual = true))
            // The ring's 250 bpm, twice in a day; a temperature entered in °F.
            add(sample(30, "ring", Metric.HEART_RATE, now - 3 * hour, 250.0))
            add(sample(31, "ring", Metric.HEART_RATE, now - 2 * hour, 240.0))
            add(sample(32, "manual", Metric.BODY_TEMPERATURE, now - hour, 98.6, manual = true))
            // A reading from tomorrow.
            add(sample(40, "band", Metric.HEART_RATE, now + 5 * hour, 60.0))
        }
        val nights = listOf(
            SleepSession(now - 12 * hour - 8 * hour, now - 12 * hour, id = "n1", deviceId = "ring", source = "Colmi ring"),
            SleepSession(now - 12 * hour - 7 * hour, now - 12 * hour - 30 * 60_000, id = "n2", deviceId = "manual", manual = true),
        )
        val workouts = listOf(
            Workout(WorkoutType.entries.first(), now - 5 * hour, now - 4 * hour, id = "w1", deviceId = "watch"),
            Workout(WorkoutType.entries.first(), now - 5 * hour + 5 * 60_000, now - 4 * hour, id = "w2", deviceId = "manual", manual = true),
        )
        val found = DataQuality.find(
            DataQuality.Input(
                now, zone, Units.METRIC, listOf(device("ring"), device("scale"), device("band"), device("watch"), device("old"), device("manual", DeviceKind.MANUAL)),
                samples, nights, workouts, activity = mapOf("old" to (now - 4 * day to 20), "ring" to (now - hour to 25)),
            ),
        )
        val byKey = found.associateBy { it.key.substringBefore(':') }
        val slip = byKey.getValue("weight-slip")
        assertEquals("A weight of 7.0 kg looks like a slip", slip.title)
        assertEquals(AiFixKind.DELETE_MEASUREMENT, slip.fix!!.kind)
        assertEquals("20", slip.fix!!.ref)
        assertTrue(slip.fix!!.confirm!!.contains("can't be undone"))
        assertEquals("21", byKey.getValue("weight-twice").fix!!.ref)
        assertEquals("ring read 250 bpm", byKey.getValue("impossible").title)
        assertEquals(AiFixKind.OPEN, byKey.getValue("impossible").fix!!.kind)
        assertEquals("A temperature that looks like °F", byKey.getValue("impossible-entry").title)
        assertEquals("n2", byKey.getValue("night-twice").fix!!.ref)
        assertEquals(AiFixKind.DELETE_SLEEP, byKey.getValue("night-twice").fix!!.kind)
        assertEquals("w2", byKey.getValue("workout-twice").fix!!.ref)
        assertTrue(byKey.getValue("gap").title.startsWith("Nothing from old since"))
        assertEquals("band's clock looks ahead", byKey.getValue("clock").title)
        // A ring heard from an hour ago isn't a gap.
        assertFalse(found.any { it.key.startsWith("gap:ring") })
        // Two people on one scale.
        assertEquals(60.0 to 90.0, DataQuality.sharedScale(listOf(60.0, 60.5, 59.8, 90.0, 90.4, 89.6, 60.0)).let { it!!.first.let { a -> Math.round(a).toDouble() } to Math.round(it.second).toDouble() })
        assertNull(DataQuality.sharedScale(listOf(70.0, 70.4, 69.8, 70.1, 70.3, 70.2)))
    }

    // ---------------------------------------------------------------- Pure: the model guide

    @Test
    fun `the model guide says when it was checked, and the model test judges answers`() {
        assertEquals("2026-12-03", ModelGuide.GUIDE.checked)
        assertTrue(ModelGuide.GUIDE.sources.all { it.startsWith("https://") })
        assertTrue(ModelGuide.GUIDE.tiers.flatMap { it.models }.all { it.pull.isNotBlank() && it.why.isNotBlank() })
        val digest = ModelGuide.syntheticDigest()
        assertTrue(digest.text, digest.text.contains("Sleep (hours)"))
        val good = ModelGuide.judge("""{"insights":[{"kind":"trend","area":"sleep","title":"Shorter nights lately","body":"Your sleep is below your usual this week."}]}""", false, false, "qwen3.5:9b", 12_000, digest)
        assertTrue(good.checks.toString(), good.ok)
        val loose = ModelGuide.judge("Your sleep is down. It may be insomnia.", false, false, "tiny", 200_000, digest)
        assertFalse(loose.ok)
        assertFalse(loose.checks.first { it.name == "Answers in JSON" }.passed)
        assertFalse(loose.checks.first { it.name == "Quick enough" }.passed)
        val invented = ModelGuide.judge("""{"insights":[{"kind":"trend","area":"sleep","title":"Shorter nights","body":"You slept 4.1 hours."}]}""", false, false, "m", 1_000, digest)
        assertFalse(invented.checks.first { it.name == "Quotes only the numbers it was given" }.passed)
    }

    // ---------------------------------------------------------------- A self-hosted model, end to end

    @Test
    fun `a self-hosted model needs no cloud acknowledgement and answers with tools in OpenAI's format`() = serverTest { s ->
        val admin = adminBrowser()
        admin.selfHosted()
        val settings = admin.get("/api/admin/ai").obj()
        assertEquals("SELF_HOSTED", settings.str("provider"))
        val status = admin.get("/api/ai/status").obj()
        assertTrue(status["available"]!!.jsonPrimitive.boolean)
        assertFalse(status["cloud"]!!.jsonPrimitive.boolean)
        assertEquals("This server's own model", status.str("provider"))
        assertEquals(model.hostName, status.str("host"))
        assertNull(status["termsUrl"])
        assertTrue(status.str("dataNotice").contains("not a company's cloud"))
        assertEquals(HttpStatusCode.OK, admin.consent("\"SLEEP\",\"ACTIVITY\"").status)
        replies += ok(toolCall("trends", """{"days": 14}"""))
        replies += ok(answer("<think>hm</think>You've been sleeping a little less."))
        val reply = admin.postJson("/api/ai/chat", """{"messages":[{"role":"user","text":"How am I sleeping?"}]}""").obj()
        assertEquals("You've been sleeping a little less.", reply.str("text"))
        assertEquals("trends", reply["looked"]!!.jsonArray.single().jsonObject.str("tool"))
        val (first, second) = requests.toList()
        assertEquals("qwen3.5:9b", first.str("model"))
        assertTrue(first["tools"]!!.jsonArray.any { it.jsonObject["function"]!!.jsonObject.str("name") == "trends" })
        assertFalse(first["tools"]!!.jsonArray.any { it.jsonObject["function"]!!.jsonObject.str("name") == "mind" })
        assertEquals("tool", second["messages"]!!.jsonArray.last().jsonObject.str("role"))
        // The audit says where it ran, with no words.
        val audit = admin.get("/api/ai/audit").bodyAsText()
        assertTrue(audit, audit.contains("qwen3.5:9b on ${model.hostName}"))
        assertFalse(audit.contains("sleeping"))
        // Turning on access history.
        assertTrue(runBlocking { s.access.list(s.admin(), 1) }.any { it.kind == AccessKind.ASSISTANT && it.what.contains("Turned on the assistant") })
        // Switching to a company's cloud asks for acknowledgement again, and the person's consent lapses.
        admin.putJson("/api/admin/ai/key", """{"apiKey":"sk-openai-test-key-0123456789","provider":"OPENAI"}""")
        val cloud = admin.putJson("/api/admin/ai", """{"enabled":true,"provider":"OPENAI","openAi":{"model":"gpt-5-mini"},"dailyLimit":40}""")
        assertEquals(HttpStatusCode.BadRequest, cloud.status)
        assertTrue(cloud.bodyAsText().contains("OpenAI"))
        assertEquals(HttpStatusCode.OK, admin.putJson("/api/admin/ai", """{"enabled":true,"provider":"OPENAI","openAi":{"model":"gpt-5-mini"},"acknowledgedAt":5,"dailyLimit":40}""").status)
        val now = admin.get("/api/ai/status").obj()
        assertTrue(now["cloud"]!!.jsonPrimitive.boolean)
        assertEquals("OpenAI", now.str("provider"))
        assertTrue(now.str("termsUrl").startsWith("https://openai.com/"))
        assertNull(now["consent"])
        assertFalse(admin.get("/api/admin/ai").bodyAsText().contains("sk-openai"))
    }

    @Test
    fun `a model without tools answers from a summary, and one without JSON mode is asked plainly`() = serverTest { s ->
        val admin = adminBrowser()
        admin.selfHosted()
        admin.consent("\"ACTIVITY\"")
        replies += MockResponse().setResponseCode(400).setBody("""{"error":{"message":"registry.ollama.ai/library/tiny does not support tools"}}""")
        replies += ok(answer("From your summary, you're walking about the same."))
        val reply = admin.postJson("/api/ai/chat", """{"messages":[{"role":"user","text":"Am I walking more?"}]}""").obj()
        assertEquals("From your summary, you're walking about the same.", reply.str("text"))
        val retried = requests.toList()[1]
        assertNull(retried["tools"])
        assertTrue(retried["messages"]!!.jsonArray.first().jsonObject.str("content").contains("summary of the person's last few weeks"))
        // Remembered: the next question goes without tools from the start.
        replies += ok(answer("Still the same."))
        admin.postJson("/api/ai/chat", """{"messages":[{"role":"user","text":"And now?"}]}""")
        assertNull(requests.last()["tools"])
        // A server that won't take a JSON schema is asked for plain JSON, then for nothing in particular.
        requests.clear()
        replies += MockResponse().setResponseCode(400).setBody("""{"error":{"message":"response_format json_schema is not supported"}}""")
        replies += MockResponse().setResponseCode(400).setBody("""{"error":{"message":"unknown field response_format"}}""")
        replies += ok(answer("""{"steps":[{"text":"Open the drawer","minutes":1}]}"""))
        val steps = admin.postJson("/api/ai/breakdown", """{"task":"Tidy the desk"}""").obj()
        assertEquals("Open the drawer", steps["steps"]!!.jsonArray.single().jsonObject.str("text"))
        val tried = requests.toList()
        assertEquals("json_schema", tried[0]["response_format"]!!.jsonObject.str("type"))
        assertEquals("json_object", tried[1]["response_format"]!!.jsonObject.str("type"))
        assertNull(tried[2]["response_format"])
    }

    @Test
    fun `plain http reaches only a home network, and errors are said plainly`() = runBlocking {
        val endpoint = ModelEndpoint(AiProviderKind.SELF_HOSTED, true, "http://93.184.215.14:11434/v1", "m", "", false, privateNetworks = true, loopback = true)
        val refused = runCatching { OpenAiClient(okhttp3.OkHttpClient(), endpoint).chat(listOf(OpenAiClient.user("hi"))) }.exceptionOrNull()
        assertTrue(refused?.message, refused is ApiError)
        replies += MockResponse().setResponseCode(404).setBody("""{"error":"model 'nope' not found"}""")
        val local = ModelEndpoint(AiProviderKind.SELF_HOSTED, false, base, "nope", "", false, privateNetworks = true, loopback = true)
        val missing = runCatching { OpenAiClient(okhttp3.OkHttpClient(), local).chat(listOf(OpenAiClient.user("hi"))) }.exceptionOrNull()
        assertTrue(missing?.message.orEmpty(), missing?.message.orEmpty().contains("pull the model"))
        // A person's own model doesn't reach this machine unless allowed.
        val own = ModelEndpoint(AiProviderKind.SELF_HOSTED, true, base, "m", "", false, privateNetworks = false, loopback = false)
        val blocked = runCatching { OpenAiClient(okhttp3.OkHttpClient(), own).chat(listOf(OpenAiClient.user("hi"))) }.exceptionOrNull()
        assertTrue(blocked?.message.orEmpty(), blocked?.message.orEmpty().contains("won't reach"))
    }

    // ---------------------------------------------------------------- Insights

    private fun Services.walk(userId: String) = runBlocking {
        val band = DeviceInfo(DeviceKind.HEALTH_CONNECT, "hc", "Health Connect")
        val start = LocalDate.now(ZoneId.of("UTC")).minusDays(21)
        val samples = (0..21).map { i ->
            val at = start.plusDays(i.toLong()).atTime(10, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
            Sample(Metric.STEPS, at, at + hour, if (i >= 15) 9_000.0 else 7_000.0)
        }
        ingest.ingest(userId, IngestBatch(band, samples))
    }

    @Test
    fun `insights run for those who turned them on, stay sealed and the person's own, and only when there's something new`() = serverTest { s ->
        val admin = adminBrowser()
        admin.selfHosted()
        admin.consent("\"ACTIVITY\"")
        val id = s.admin()
        s.walk(id)
        // Not turned on: the round leaves them alone.
        runBlocking { s.ai.insights.runDue(s.clock()) }
        assertTrue(requests.isEmpty())
        assertEquals(HttpStatusCode.OK, admin.putJson("/api/ai/insights/settings", """{"enabled":true,"dataChecks":true}""").status)
        replies += ok(
            answer(
                """{"insights":[
                {"kind":"trend","area":"activity","title":"More steps lately","body":"You've walked more this week than your usual."},
                {"kind":"pattern","area":"sleep","title":"Sleep","body":"Not allowed."},
                {"kind":"nudge","area":"activity","title":"Watch out","body":"Walking less could be a sign of infection."}]}""",
            ),
        )
        val user = runBlocking { s.users.byId(id)!! }
        val ran = runBlocking { s.ai.insights.run(user) }
        assertEquals(1, ran.kept)
        assertEquals(3, ran.proposed)
        val sent = requests.single()
        assertEquals("json_schema", sent["response_format"]!!.jsonObject.str("type"))
        val prompt = sent["messages"]!!.jsonArray.last().jsonObject.str("content")
        assertTrue(prompt, prompt.contains("Steps"))
        assertFalse(prompt.contains("Sleep ("))
        val list = admin.get("/api/ai/insights").obj()
        val insight = list["insights"]!!.jsonArray.map { it.jsonObject }.single { it.str("kind") == "TREND" }
        assertEquals("More steps lately", insight.str("title"))
        assertEquals("qwen3.5:9b on ${model.hostName}", insight.str("model"))
        assertFalse(list["cloud"]!!.jsonPrimitive.boolean)
        // Sealed.
        val raw = runBlocking { s.db.tx { query("SELECT data FROM ai_insights") { it.string("data") } } }
        assertTrue(raw.none { "steps" in it.lowercase() })
        // In Right now, gently, and on Today's timeline.
        val feed = admin.get("/api/feed").obj()
        assertTrue(feed.toString(), feed["now"]!!.jsonArray.any { it.jsonObject.str("kind") == "INSIGHT" })
        // Never for someone viewing a share, nor for connector links.
        assertEquals(SharedView.Need.Never, SharedView.requirement("/api/ai/insights", null))
        assertFalse(com.health.server.ai.AiTools.MODULES.keys.any { "insight" in it })
        // The access history has the run, with counts only.
        assertTrue(runBlocking { s.access.list(id, 1) }.any { it.what.contains("noticed 1 new thing") && !it.what.contains("steps") })
        // Nothing new: no second request.
        runBlocking { s.ai.insights.run(user, s.clock() + 60_000) }
        assertEquals(1, requests.size)
        // Put away and marked helpful; seen clears Right now.
        val acted = admin.postJson("/api/ai/insights/${insight.str("id")}", """{"feedback":"HELPFUL","dismiss":true}""").obj()
        assertEquals("HELPFUL", acted.str("feedback"))
        assertNotNull(acted["dismissedAt"])
        assertEquals(HttpStatusCode.NoContent, admin.postJson("/api/ai/insights/seen", "{}").status)
        assertFalse(admin.get("/api/feed").obj()["now"]!!.jsonArray.any { it.jsonObject.str("kind") == "INSIGHT" })
        // The admin can turn them off for everyone.
        admin.selfHosted(""","allowInsights":false""")
        assertTrue(admin.get("/api/ai/insights").obj().str("waiting").contains("turned off"))
        // Turned off by the person: the data check rows go.
        admin.putJson("/api/ai/insights/settings", """{"enabled":false,"dataChecks":false}""")
        assertEquals(0L, runBlocking { s.db.tx { long("SELECT COUNT(*) FROM ai_insights WHERE kind = 'DATA'") } })
    }

    @Test
    fun `a person's own model, where the admin allows it, is theirs alone and its key never comes back`() = serverTest { s ->
        val admin = adminBrowser()
        admin.selfHosted()
        assertEquals(HttpStatusCode.Forbidden, admin.putJson("/api/ai/own-model", """{"baseUrl":"$base","model":"gemma4:12b"}""").status)
        admin.selfHosted(""","allowOwnModels":true""")
        admin.consent("\"SLEEP\"")
        val saved = admin.putJson("/api/ai/own-model", """{"baseUrl":"$base","model":"gemma4:12b","apiKey":"my-own-key"}""").obj()
        assertTrue(saved["hasKey"]!!.jsonPrimitive.boolean)
        assertFalse(admin.get("/api/ai/own-model").bodyAsText().contains("my-own-key"))
        val status = admin.get("/api/ai/status").obj()
        assertTrue(status["ownModel"]!!.jsonPrimitive.boolean)
        assertEquals("Your own model", status.str("provider"))
        // Consent was for the server's model: it's asked again for theirs.
        assertNull(status["consent"])
        admin.consent("\"SLEEP\"")
        replies += ok(answer("Hello from your own model."))
        assertEquals("Hello from your own model.", admin.postJson("/api/ai/chat", """{"messages":[{"role":"user","text":"Hi"}]}""").obj().str("text"))
        assertEquals("gemma4:12b", requests.last().str("model"))
        // Kept sealed.
        val raw = runBlocking { s.db.tx { one("SELECT data FROM user_settings WHERE key = 'ai.own'") { it.string("data") } } }!!
        assertFalse(raw.contains("my-own-key"))
        // The model test uses a made-up month, never their data.
        replies += ok(answer("""{"insights":[{"kind":"trend","area":"sleep","title":"Shorter nights lately","body":"Your sleep is below your usual this week."}]}"""))
        val test = admin.postJson("/api/ai/own-model/test", "{}").obj()
        assertTrue(test.toString(), test["ok"]!!.jsonPrimitive.boolean)
        // Paused in Where your data goes: nothing goes.
        val map = admin.get("/api/privacy").bodyAsText()
        assertTrue(map, map.contains("AI_OWN_MODEL"))
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/ai/own-model") { csrf() }.status)
        assertFalse(admin.get("/api/ai/status").obj()["ownModel"]!!.jsonPrimitive.boolean)
        val models = admin.get("/api/ai/models").obj()
        assertEquals("2026-12-03", models.str("checked"))
    }
}
