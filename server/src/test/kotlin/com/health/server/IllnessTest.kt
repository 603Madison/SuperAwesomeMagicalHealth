package com.health.server

import com.health.api.FieldChoices
import com.health.api.Fields
import com.health.api.IllnessCheckIn
import com.health.api.IllnessEpisode
import com.health.api.IllnessLike
import com.health.api.IllnessOnset
import com.health.api.IllnessPicture
import com.health.api.IllnessStart
import com.health.api.IllnessSymptom
import com.health.api.IllnessTest
import com.health.api.IllnessTestKind
import com.health.api.IllnessTestResult
import com.health.api.IllnessTrend
import com.health.api.IllnessView
import com.health.api.LifeStage
import com.health.api.LifeStageInfo
import com.health.api.Metric
import com.health.api.Module
import com.health.api.MyCondition
import com.health.api.MyConditions
import com.health.api.NowAction
import com.health.api.NowKind
import com.health.api.Profile
import com.health.api.Role
import com.health.api.Sample
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.TimelineKind
import com.health.api.WebhookEvent
import com.health.server.auth.SessionStore
import com.health.server.insights.IllnessRules
import com.health.server.keys.KeyCrypto
import com.health.server.keys.RecoveryKey
import com.health.server.tracking.IllnessHooks
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Feeling ill with a cold, flu or COVID: which it looks most like (tests outweigh everything), the
 * stage and trend, the longer-than-usual nudge, when to get help, and the episode on the server:
 * sealed (under the person's own key where they have one), in Today, and filtered for a share.
 */
class IllnessTest {
    private val zone = ZoneId.of("America/New_York")
    /** A Tuesday. */
    private val onsetDay = LocalDate.of(2026, 12, 1)
    private fun at(date: LocalDate, hour: Int) = LocalDateTime.of(date, LocalTime.of(hour, 0)).atZone(zone).toInstant().toEpochMilli()
    private fun day(n: Int, hour: Int = 9) = at(onsetDay.plusDays(n - 1L), hour)
    private val hour = 3_600_000L

    private fun check(n: Int, vararg symptoms: Pair<IllnessSymptom, Int>, feeling: Int? = null, temp: Double? = null, hour: Int = 9) =
        IllnessCheckIn(day(n, hour), symptoms.associate { it.first.name to it.second }, feeling = feeling, temperatureC = temp)

    private fun input(
        checkIns: List<IllnessCheckIn>,
        onsetKind: IllnessOnset? = null,
        tests: List<IllnessTest> = emptyList(),
        now: Long = day(2, 20),
        temps: List<Pair<Long, Double>> = emptyList(),
        risk: List<String> = emptyList(),
        exposure: List<IllnessLike> = emptyList(),
        end: Long? = null,
    ) = IllnessRules.Input(
        episode = IllnessEpisode(onset = day(1, 8), end = end, onsetKind = onsetKind, tests = tests, exposure = exposure, id = "e1"),
        checkIns = checkIns, temperatures = temps + checkIns.mapNotNull { c -> c.temperatureC?.let { c.at to it } }, now = now, zone = zone, risk = risk,
    )

    private fun assertKind(p: IllnessPicture) {
        val all = (listOf(p.headline, p.onlyATest, p.testAdvice.orEmpty()) + p.reasons.map { it.text }).joinToString(" ")
        assertFalse(all, all.contains("%"))
        assertFalse(all, all.lowercase().contains("you have "))
        assertEquals(IllnessPicture.ONLY_A_TEST, p.onlyATest)
    }

    // ---- Which it looks most like ----

    @Test
    fun `sudden, feverish, achy and exhausted looks most like flu, with its reasons and never a percentage`() {
        val i = input(listOf(check(1, IllnessSymptom.FEVER to 2, IllnessSymptom.BODY_ACHES to 3, IllnessSymptom.TIREDNESS to 3, IllnessSymptom.CHILLS to 2, IllnessSymptom.COUGH to 1)), IllnessOnset.SUDDEN)
        val p = IllnessRules.picture(i)
        assertEquals(IllnessLike.FLU, p.mostLike)
        assertEquals("Most like flu", p.headline)
        assertTrue(IllnessLike.COVID in p.alsoPossible)
        assertTrue(p.reasons.any { it.like == IllnessLike.FLU && it.text.contains("suddenly") })
        assertTrue(p.reasons.any { it.like == IllnessLike.COVID && it.supports })
        assertFalse(p.tested)
        assertTrue(p.testAdvice!!.contains("48 hours"))
        assertKind(p)
    }

    @Test
    fun `gradual, sneezing and a runny nose without a fever looks most like a cold`() {
        val p = IllnessRules.picture(input(listOf(check(1, IllnessSymptom.SORE_THROAT to 2, IllnessSymptom.SNEEZING to 2, IllnessSymptom.RUNNY_NOSE to 2, IllnessSymptom.TIREDNESS to 1)), IllnessOnset.GRADUAL))
        assertEquals(IllnessLike.COLD, p.mostLike)
        assertEquals("Most like a cold", p.headline)
        assertTrue(p.reasons.first().supports)
        assertKind(p)
    }

    @Test
    fun `a lost sense of taste or smell leans towards COVID`() {
        val p = IllnessRules.picture(input(listOf(check(2, IllnessSymptom.TASTE_SMELL to 2, IllnessSymptom.FEVER to 1, IllnessSymptom.COUGH to 2))))
        assertEquals(IllnessLike.COVID, p.mostLike)
        assertTrue(p.reasons.any { it.text.contains("taste or smell") })
        assertKind(p)
    }

    @Test
    fun `nothing logged yet is too early to say`() {
        val p = IllnessRules.picture(input(emptyList()))
        assertNull(p.mostLike)
        assertEquals("Too early to say", p.headline)
        assertKind(p)
    }

    @Test
    fun `a positive test outweighs every symptom`() {
        val coldLike = listOf(check(1, IllnessSymptom.SNEEZING to 3, IllnessSymptom.RUNNY_NOSE to 3, IllnessSymptom.SORE_THROAT to 2))
        val covid = IllnessRules.picture(input(coldLike, IllnessOnset.GRADUAL, tests = listOf(IllnessTest(day(2), IllnessTestKind.COVID_HOME, IllnessTestResult.POSITIVE, "t1"))))
        assertEquals(IllnessLike.COVID, covid.mostLike)
        assertTrue(covid.tested)
        assertEquals("Your COVID test was positive", covid.headline)
        assertTrue(covid.alsoPossible.isEmpty())
        assertKind(covid)

        val flu = IllnessRules.picture(input(coldLike, tests = listOf(IllnessTest(day(1, 15), IllnessTestKind.FLU, IllnessTestResult.POSITIVE, "t2"))))
        assertEquals(IllnessLike.FLU, flu.mostLike)
        assertEquals("Your flu test was positive", flu.headline)

        // The line for Care and Today says the test, not "most like".
        val i = input(coldLike, tests = listOf(IllnessTest(day(2), IllnessTestKind.COVID_HOME, IllnessTestResult.POSITIVE, "t1")))
        val pic = IllnessRules.picture(i)
        assertTrue(IllnessRules.line(i, pic, IllnessRules.course(i, pic)).contains("COVID test positive"))
    }

    @Test
    fun `one negative home test early isn't conclusive (test again in 48 hours), and two negatives count for much more`() {
        val symptoms = listOf(check(1, IllnessSymptom.TASTE_SMELL to 2, IllnessSymptom.FEVER to 2, IllnessSymptom.COUGH to 2))
        val one = IllnessRules.picture(input(symptoms, tests = listOf(IllnessTest(day(1, 18), IllnessTestKind.COVID_HOME, IllnessTestResult.NEGATIVE, "a"))))
        // Still most like COVID: one early negative isn't the final word.
        assertEquals(IllnessLike.COVID, one.mostLike)
        assertFalse(one.tested)
        assertTrue(one.testAdvice!!, one.testAdvice!!.contains("48 hours"))
        assertTrue(one.reasons.any { !it.supports && it.text.contains("isn't the final word") })

        val two = IllnessRules.picture(
            input(symptoms, now = day(4, 20), tests = listOf(
                IllnessTest(day(1, 18), IllnessTestKind.COVID_HOME, IllnessTestResult.NEGATIVE, "a"),
                IllnessTest(day(3, 18), IllnessTestKind.COVID_HOME, IllnessTestResult.NEGATIVE, "b"),
            )),
        )
        assertTrue(two.reasons.any { it.text.contains("Two negative home tests") })
        assertTrue(two.mostLike != IllnessLike.COVID)

        val pcr = IllnessRules.picture(input(symptoms, tests = listOf(IllnessTest(day(2), IllnessTestKind.COVID_PCR, IllnessTestResult.NEGATIVE, "p"))))
        assertTrue(pcr.mostLike != IllnessLike.COVID && IllnessLike.COVID !in pcr.alsoPossible)

        // A negative quick flu test doesn't rule flu out.
        val flu = IllnessRules.picture(input(listOf(check(1, IllnessSymptom.FEVER to 2, IllnessSymptom.BODY_ACHES to 3)), IllnessOnset.SUDDEN, tests = listOf(IllnessTest(day(1, 12), IllnessTestKind.FLU, IllnessTestResult.NEGATIVE, "f"))))
        assertTrue(flu.reasons.any { it.text.contains("isn't ruled out") })
    }

    @Test
    fun `someone they were around counts`() {
        val p = IllnessRules.picture(input(listOf(check(1, IllnessSymptom.COUGH to 1, IllnessSymptom.SORE_THROAT to 1)), exposure = listOf(IllnessLike.COVID)))
        assertTrue(p.reasons.any { it.text == "You were around someone with COVID." })
        assertTrue(p.mostLike == IllnessLike.COVID || IllnessLike.COVID in p.alsoPossible)
    }

    // ---- Stage, trend and what's next ----

    @Test
    fun `a cold's stages, and when people usually feel better`() {
        val checks = listOf(check(1, IllnessSymptom.SORE_THROAT to 2, IllnessSymptom.SNEEZING to 1, IllnessSymptom.RUNNY_NOSE to 1))
        val i = input(checks, IllnessOnset.GRADUAL, now = day(2, 20))
        val p = IllnessRules.picture(i)
        val c = IllnessRules.course(i, p)
        assertEquals(2, c.day)
        assertEquals("Usually the worst days of a cold", c.stage)
        assertTrue(c.betterBy!!, c.betterBy!!.contains("day 7 to 10") && c.betterBy!!.contains("Mon 7 Dec"))
        assertTrue(c.next.any { it.contains("cough", ignoreCase = true) })
        assertNull(c.callDoctor)
        assertEquals(IllnessTrend.UNKNOWN, c.trend)
        assertTrue(c.aroundOthers.contains("24 hours") && c.aroundOthers.contains("5 days"))
    }

    @Test
    fun `easing, getting worse, and worse again after getting better`() {
        val easing = input(listOf(check(1, IllnessSymptom.COUGH to 3, IllnessSymptom.FEVER to 2, feeling = 1), check(2, IllnessSymptom.COUGH to 2, feeling = 3, hour = 10), check(3, IllnessSymptom.COUGH to 1, feeling = 4)), now = day(3, 20))
        assertEquals(IllnessTrend.EASING, IllnessRules.trend(easing))
        // Easing and no fever for a day: back to usual activities, by the guidance.
        val p = IllnessRules.picture(easing)
        assertTrue(IllnessRules.course(easing, p).aroundOthers.startsWith("Your symptoms are easing"))

        val worse = input(listOf(check(1, IllnessSymptom.COUGH to 1, feeling = 4), check(2, IllnessSymptom.COUGH to 2, IllnessSymptom.FEVER to 2, IllnessSymptom.BODY_ACHES to 2, feeling = 2)))
        assertEquals(IllnessTrend.WORSENING, IllnessRules.trend(worse))

        val again = input(
            listOf(
                check(1, IllnessSymptom.COUGH to 3, IllnessSymptom.SORE_THROAT to 2, IllnessSymptom.TIREDNESS to 2, feeling = 2),
                check(3, IllnessSymptom.COUGH to 1, feeling = 4),
                check(5, IllnessSymptom.COUGH to 3, IllnessSymptom.TIREDNESS to 2, IllnessSymptom.SHORT_OF_BREATH to 1, feeling = 2),
            ),
            now = day(5, 20),
        )
        assertEquals(IllnessTrend.WORSE_AGAIN, IllnessRules.trend(again))
        val course = IllnessRules.course(again, IllnessRules.picture(again))
        assertTrue(course.callDoctor!!, course.callDoctor!!.contains("second infection") && course.callDoctor!!.contains("emergency number"))

        // A fever that went, then came back, counts too.
        val fever = input(
            listOf(check(1, IllnessSymptom.FEVER to 2, IllnessSymptom.COUGH to 2), check(2, IllnessSymptom.COUGH to 2), check(3, IllnessSymptom.COUGH to 2, hour = 20), check(4, IllnessSymptom.FEVER to 2, IllnessSymptom.COUGH to 2)),
            now = day(4, 20),
        )
        assertTrue(IllnessRules.feverReturned(fever))
    }

    @Test
    fun `taking longer than usual is a gentle nudge to call a doctor`() {
        val checks = listOf(check(1, IllnessSymptom.SORE_THROAT to 2, IllnessSymptom.SNEEZING to 2, IllnessSymptom.RUNNY_NOSE to 2), check(11, IllnessSymptom.RUNNY_NOSE to 2, IllnessSymptom.SNEEZING to 2))
        val i = input(checks, IllnessOnset.GRADUAL, now = day(12, 9))
        val c = IllnessRules.course(i, IllnessRules.picture(i))
        assertEquals("Longer than a cold usually lasts", c.stage)
        assertEquals("This is taking longer than a cold usually does: worth a call to your doctor.", c.callDoctor)

        // Within the usual course: nothing.
        val early = input(checks.take(1), IllnessOnset.GRADUAL, now = day(5, 9))
        assertNull(IllnessRules.course(early, IllnessRules.picture(early)).callDoctor)

        // A fever for more than 3 days.
        val fever = input((1..4).map { check(it, IllnessSymptom.FEVER to 2, IllnessSymptom.COUGH to 2) }, now = day(4, 20))
        assertEquals("A fever for more than 3 days is worth a call to your doctor.", IllnessRules.course(fever, IllnessRules.picture(fever)).callDoctor)

        // Over: no nudge.
        val ended = input(checks, IllnessOnset.GRADUAL, now = day(14, 9), end = day(12, 9))
        val endedCourse = IllnessRules.course(ended, IllnessRules.picture(ended))
        assertNull(endedCourse.callDoctor)
        assertTrue(endedCourse.stage.startsWith("Feeling better since"))
    }

    // ---- When to get help ----

    @Test
    fun `when to get help is always there, and the early call only for someone at higher risk, never naming a medicine`() {
        val checks = listOf(check(1, IllnessSymptom.FEVER to 2, IllnessSymptom.BODY_ACHES to 2))
        val plain = IllnessRules.help(input(checks), IllnessRules.picture(input(checks)))
        assertEquals("Call your local emergency number now if you have:", plain.emergencyTitle)
        assertTrue(plain.emergency.any { it.contains("Trouble breathing") })
        assertTrue(plain.emergency.any { it.contains("blue") })
        assertTrue(plain.doctor.any { it.contains("comes back or gets worse") })
        assertNull(plain.earlyCall)

        val risky = input(checks, risk = listOf("you're 65 or over"))
        val help = IllnessRules.help(risky, IllnessRules.picture(risky))
        val text = help.earlyCall!!
        assertTrue(text, text.contains("within 2 days") && text.contains("5 to 7 days") && text.contains("Thu 3 Dec"))
        assertEquals(listOf("you're 65 or over"), help.earlyReasons)
        listOf(" mg", "take ", "Tamiflu", "oseltamivir", "Paxlovid").forEach { assertFalse(text, text.contains(it, ignoreCase = true)) }

        // Past the 2 days for flu, no date in the past: it can still help later.
        val day4 = input(checks, risk = listOf("you're 65 or over"), now = day(4))
        val later = IllnessRules.help(day4, IllnessRules.picture(day4)).earlyCall!!
        assertTrue(later, later.contains("can still help later") && !later.contains("Thu 3 Dec"))

        // After the first week, no early call.
        val late = input(checks, risk = listOf("you're 65 or over"), now = day(9))
        assertNull(IllnessRules.help(late, IllnessRules.picture(late)).earlyCall)
    }

    @Test
    fun `who may be at higher risk`() {
        assertEquals(
            listOf("you're 65 or over", "pregnancy", "Asthma", "Type 2 diabetes"),
            IllnessRules.risk(70, pregnant = true, recentBirth = false, conditions = listOf("Asthma", "Migraine", "Type 2 diabetes")),
        )
        assertTrue(IllnessRules.risk(30, pregnant = false, recentBirth = false, conditions = listOf("ADHD")).isEmpty())
        val (pregnant, birth) = IllnessHooks.pregnancyRisk(LifeStageInfo(LifeStage.POSTPARTUM, birthDate = "2026-11-25"), LocalDate.of(2026, 12, 3))
        assertFalse(pregnant)
        assertTrue(birth)
    }

    @Test
    fun `the facts for the assistant are numbers and facts only`() {
        val c = check(2, IllnessSymptom.COUGH to 2, IllnessSymptom.FEVER to 1).copy(note = "my own words", other = listOf("earache"))
        val i = input(listOf(c), IllnessOnset.SUDDEN, temps = listOf(day(2, 8) to 38.4))
        val p = IllnessRules.picture(i)
        val f = IllnessRules.facts(i, p, IllnessRules.course(i, p))
        assertEquals(2, f.day)
        assertEquals(38.4, f.highestTemperatureC!!, 0.01)
        assertEquals(mapOf("COUGH" to 2, "FEVER" to 1), f.latest)
        assertFalse(com.health.api.ApiJson.encodeToString(com.health.api.IllnessFacts.serializer(), f).contains("my own words"))
    }

    // ---- On the server ----

    private var clock = day(1, 18)
    private fun services() = testServices(clock = { clock }).also { s ->
        s.keys.argon2 = KeyCrypto.Argon2(memoryKiB = 256, iterations = 1, parallelism = 1)
        s.keys.inBackground = false
        runBlocking {
            s.bootstrap()
            s.profiles.put(s.users.byUsername("admin")!!.id, Profile(timezone = zone.id, modules = Module.DEFAULT, birthYear = 1950))
        }
    }

    @Test
    fun `an episode from start to feeling better, in Today, the report and the reminders`() = serverTest(services()) { s ->
        val admin = adminBrowser()
        val me = s.users.byUsername("admin")!!.id
        // Starting turns Symptoms on.
        val started = admin.postJson("/api/illness", """{"onset":${day(1, 8)},"onsetKind":"SUDDEN","checkIn":{"at":${day(1, 17)},"symptoms":{"FEVER":2,"BODY_ACHES":3,"TIREDNESS":3},"feeling":1}}""")
        assertEquals(started.bodyAsText(), HttpStatusCode.OK, started.status)
        val view = com.health.api.ApiJson.decodeFromString(IllnessView.serializer(), started.bodyAsText())
        val id = view.episode.id!!
        assertTrue(Module.SYMPTOMS in s.profiles.get(me).modules)
        assertEquals(IllnessLike.FLU, view.picture.mostLike)
        assertTrue(view.checkedInToday)
        assertEquals("Feeling ill · day 1 · most like flu", view.line)
        // Born 1950: the early call, with why.
        assertNotNull(view.help.earlyCall)
        assertTrue(view.help.earlyReasons.contains("you're 65 or over"))
        // A second one isn't started while this one's open.
        assertEquals(HttpStatusCode.BadRequest, admin.postJson("/api/illness", """{"onset":${day(1, 9)}}""").status)

        // The next morning: Right now asks for today's check-in.
        clock = day(2, 9)
        val profile = s.profiles.get(me)
        val hooks = s.hooks.filterIsInstance<IllnessHooks>().single()
        val now = hooks.now(me, profile, clock).single()
        assertEquals(NowKind.ILLNESS_CHECK_IN, now.kind)
        assertEquals(NowAction.ILLNESS_CHECK_IN, now.action!!.action)
        assertEquals(id, now.action!!.ids["episodeId"])
        val feed = admin.get("/api/feed").bodyAsText()
        assertTrue(feed, feed.contains("ILLNESS_CHECK_IN"))
        assertEquals(HttpStatusCode.OK, admin.postJson("/api/illness/$id/checkins", """{"at":${day(2, 9)},"symptoms":{"FEVER":1,"COUGH":2},"feeling":2,"temperatureC":38.3,"helps":["rest","fluids"]}""").status)
        assertTrue(hooks.now(me, profile, clock).isEmpty())
        // Hidden in the fields: nothing nudges.
        s.conditions.putChoices(me, FieldChoices(hide = setOf(Fields.SYMPTOMS_ILLNESS)))
        clock = day(3, 9)
        assertTrue(hooks.now(me, profile, clock).isEmpty())
        s.conditions.putChoices(me, FieldChoices())

        // A negative home test: a reminder 48 hours on, and Right now once it's due.
        assertEquals(HttpStatusCode.OK, admin.postJson("/api/illness/$id/tests", """{"at":${day(3, 9)},"kind":"COVID_HOME","result":"NEGATIVE"}""").status)
        val reminder = hooks.reminders(me, profile, day(5, 8), day(5, 10)).single()
        assertEquals(WebhookEvent.ILLNESS_RETEST, reminder.event)
        assertFalse(reminder.privateTitle.contains("COVID"))
        clock = day(5, 10)
        assertTrue(hooks.now(me, profile, clock).any { it.title == "Time for another COVID test" })

        // The timeline: began, check-ins, the test.
        val items = hooks.timeline(me, profile, onsetDay, onsetDay.plusDays(4))
        assertTrue(items.all { it.kind == TimelineKind.ILLNESS && it.module == Module.SYMPTOMS })
        assertTrue(items.any { it.title == "Started feeling ill" })
        assertTrue(items.any { it.title == "COVID home test" && it.detail == "Negative" })
        assertTrue(items.any { it.title == "Feeling ill: day 2" && it.detail!!.contains("38.3 °C") })

        // Feeling better.
        clock = day(6, 12)
        val ended = admin.postJson("/api/illness/$id/end", "{}").bodyAsText()
        assertTrue(ended, ended.contains("Felt ill for 6 days"))
        val overview = admin.get("/api/illness").bodyAsText()
        val parsed = com.health.api.ApiJson.decodeFromString(com.health.api.IllnessOverview.serializer(), overview)
        assertNull(parsed.open)
        assertEquals(1, parsed.past.size)
        assertTrue(hooks.timeline(me, profile, onsetDay.plusDays(5), onsetDay.plusDays(5)).any { it.title == "Feeling better" })

        // The report, the export, the digest and appointment questions.
        val report = hooks.report(me, profile, onsetDay, onsetDay.plusDays(6))!!
        assertTrue(report.summary.single(), report.summary.single().startsWith("Ill from 1 Dec 2026 to 6 Dec 2026 (6 days)"))
        assertEquals(2, report.tables.single().rows.size)
        assertEquals(setOf("illness.csv", "illness-checkins.csv"), hooks.export(me, profile, onsetDay, onsetDay.plusDays(6)).keys)
        assertTrue(hooks.digest(me, profile, onsetDay.minusDays(1), onsetDay.plusDays(5))!!.lines.single().startsWith("Felt ill for 6 days"))
        assertTrue(hooks.questions(me, profile, onsetDay, onsetDay.plusDays(10)).isNotEmpty())

        // Deleted: gone, with its check-ins.
        assertEquals(HttpStatusCode.OK, admin.delete("/api/illness/$id") { csrf() }.status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/illness/$id").status)
        assertTrue(s.illness.checkIns(me, onsetDay.minusDays(1), onsetDay.plusDays(10)).isEmpty())
    }

    @Test
    fun `a share sees the episode, devices' readings only as far as they're shared, and never what makes someone higher risk`() = serverTest(services()) { s ->
        val admin = adminBrowser()
        val me = s.users.byUsername("admin")!!.id
        s.profiles.put(me, s.profiles.get(me).copy(modules = Module.entries.toSet()))
        s.conditions.put(me, MyConditions(listOf(MyCondition("custom:asthma", "Asthma"))))
        s.ingest.manualSample(me, Sample(Metric.BODY_TEMPERATURE, day(1, 12), value = 38.9))
        admin.postJson("/api/illness", """{"onset":${day(1, 8)},"checkIn":{"at":${day(1, 17)},"symptoms":{"COUGH":2},"note":"private words"}}""")
        val own = admin.get("/api/illness").bodyAsText()
        assertTrue(own, own.contains("38.9") && own.contains("Asthma"))

        runBlocking { s.users.create("sam", "Sam", password = "sam-password-123") }
        assertEquals(HttpStatusCode.OK, admin.postJson("/api/shares", """{"username":"sam","modules":["SYMPTOMS"]}""").status)
        val viewer = browser().also { it.post("/api/auth/login") { json("""{"username":"sam","password":"sam-password-123"}""") } }
        val seen = viewer.get("/api/illness") { header("X-SAMH-View", me) }
        assertEquals(HttpStatusCode.OK, seen.status)
        val text = seen.bodyAsText()
        assertTrue(text.contains("Feeling ill"))
        assertFalse(text, text.contains("38.9"))
        assertFalse(text, text.contains("Asthma"))
        assertFalse(text, text.contains("you're 65 or over"))
        // Read only.
        assertEquals(HttpStatusCode.Forbidden, viewer.post("/api/illness") { csrf(); header("X-SAMH-View", me); json("""{"onset":${day(1, 8)}}""") }.status)

        // With Blood pressure & glucose shared too, the thermometer's reading.
        admin.postJson("/api/shares", """{"username":"sam","modules":["SYMPTOMS","VITALS"]}""")
        assertTrue(viewer.get("/api/illness") { header("X-SAMH-View", me) }.bodyAsText().contains("38.9"))

        // Without Symptoms, nothing.
        admin.postJson("/api/shares", """{"username":"sam","modules":["VITALS"]}""")
        assertEquals(HttpStatusCode.Forbidden, viewer.get("/api/illness") { header("X-SAMH-View", me) }.status)
    }

    @Test
    fun `sealed like every symptom, under the person's own key where they have one`() = serverTest(services()) { s ->
        val sam = s.users.create(username = "sam", displayName = "Sam", role = Role.USER, oidcIssuer = "https://id.example.org", oidcSubject = "sub-sam")
        val phone = s.sessions.create(sam.id, SessionKind.APP, "Phone", meta = SessionStore.Meta("203.0.113.7", SignInMethod.SSO))
        s.profiles.put(sam.id, Profile(timezone = zone.id, modules = Module.DEFAULT + Module.SYMPTOMS))
        suspend fun postAs(token: String, path: String, body: String) = client.post(path) { header(HttpHeaders.Authorization, "Bearer $token"); json(body) }
        // Turn on their own key.
        val setup = postAs(phone, "/api/keys/start", "{}").obj()
        val recovery = setup.str("recoveryKey")
        val typed = setup["confirmGroups"]!!.jsonArray.map { it.jsonPrimitive.int }.joinToString(",") { "\"${RecoveryKey.group(recovery, it)}\"" }
        assertEquals(HttpStatusCode.OK, postAs(phone, "/api/keys/confirm", """{"setupId":"${setup.str("setupId")}","groups":[$typed]}""").status)

        val made = postAs(phone, "/api/illness", """{"onset":${day(1, 8)},"checkIn":{"at":${day(1, 17)},"symptoms":{"COUGH":2},"note":"sealed words"}}""")
        assertEquals(made.bodyAsText(), HttpStatusCode.OK, made.status)
        val rows = s.db.tx { query("SELECT id, kind, data FROM entries WHERE user_id = ? AND kind IN ('ILLNESS', 'ILLNESS_CHECKIN')", sam.id) { Triple(it.string("id"), it.string("kind"), it.string("data")) } }
        assertEquals(setOf("ILLNESS", "ILLNESS_CHECKIN"), rows.map { it.second }.toSet())
        rows.forEach { (id, _, data) ->
            assertTrue(data, data.startsWith("u1:"))
            assertFalse(data.contains("sealed words"))
            // Never the server's key.
            assertThrows(Exception::class.java) { s.box.open(data, "entry:${sam.id}:$id") }
        }
        // A new sign-in, not approved yet: locked, never an error.
        val laptop = s.sessions.create(sam.id, SessionKind.WEB, "Laptop", meta = SessionStore.Meta("203.0.113.8", SignInMethod.SSO))
        assertEquals(HttpStatusCode.Locked, client.get("/api/illness") { header(HttpHeaders.Authorization, "Bearer $laptop") }.status)
        // And Today's feed goes on without it.
        assertEquals(HttpStatusCode.OK, client.get("/api/feed") { header(HttpHeaders.Authorization, "Bearer $laptop") }.status)
    }
}
