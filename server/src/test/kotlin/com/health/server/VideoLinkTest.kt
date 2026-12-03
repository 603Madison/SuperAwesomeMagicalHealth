package com.health.server

import com.health.api.ApiJson
import com.health.api.Appointment
import com.health.api.Fields
import com.health.api.FieldChoices
import com.health.api.Module
import com.health.api.MyConditions
import com.health.api.NowAction
import com.health.api.Profile
import com.health.api.ReminderPrefs
import com.health.api.ReportSectionKey
import com.health.api.TimelineKind
import com.health.api.VideoLinks
import com.health.server.care.AppointmentsService
import com.health.server.care.SharedView
import com.health.server.conditions.ConditionsService
import com.health.server.platform.Scheduler
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * A video visit's link on an appointment: https only, kept sealed, Join on Today for the person's
 * own apps, and never anywhere else: not to someone viewing a share, the AI connector or the
 * assistant, reports, exports, digests, webhooks or push.
 */
class VideoLinkTest {
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 20)
    private fun at(date: LocalDate, hour: Int, minute: Int = 0) = LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
    private var now = at(today, 15)

    /** Its passcode is the part that must never get out. */
    private val link = "https://zoom.us/j/81234567890?pwd=SecretPass123"
    private val secret = "SecretPass123"

    private fun services() = testServices(clock = { now }).also { s ->
        runBlocking {
            s.bootstrap()
            s.profiles.put(s.users.byUsername("admin")!!.id, Profile(timezone = zone.id, modules = Module.entries.toSet()))
        }
    }

    private fun Services.admin() = runBlocking { users.byUsername("admin")!!.id }
    private fun Services.profile() = runBlocking { profiles.get(admin()) }

    // ---- The link itself

    @Test
    fun `only https links to a real host are kept`() {
        assertEquals(link, VideoLinks.clean("  $link \n"))
        assertEquals("https://meet.google.com/abc-defg-hij", VideoLinks.clean("HTTPS://meet.google.com/abc-defg-hij"))
        listOf(
            "http://zoom.us/j/1", "javascript:alert(1)", "data:text/html,hi", "zoom.us/j/1", "ftp://zoom.us/j/1", "https://", "https://localhost/x",
            "https://zoom.us@elsewhere.example/j/1", "https://zoom us/j/1", "https://zoom.us/j/1 and more", "https://zoom.us/<script>", "not a link",
            "https://[::1]/x", "https://" + "a".repeat(VideoLinks.MAX_LENGTH) + ".com",
        ).forEach { assertNull(it, VideoLinks.clean(it)) }
        assertEquals("zoom.us", VideoLinks.host(link))
        assertEquals("meet.google.com", VideoLinks.host("https://www.Meet.Google.com/abc"))
        assertNull(VideoLinks.host("http://zoom.us"))
    }

    @Test
    fun `a pasted invitation gives up its link, and says so`() {
        val invite = "Dr Patel is inviting you to a scheduled Zoom meeting.\nJoin Zoom Meeting\n$link.\nMeeting ID: 812 3456 7890"
        assertEquals(link, VideoLinks.find(invite))
        assertEquals(link to true, VideoLinks.picked(invite))
        assertEquals("https://doxy.me/drpatel", VideoLinks.find("Your visit (https://doxy.me/drpatel), see you then"))
        // A link on its own, or one still being typed, is left as it is.
        assertEquals(link to false, VideoLinks.picked(link))
        assertEquals("https://zo" to false, VideoLinks.picked("https://zo"))
        assertEquals("Riverside" to false, VideoLinks.picked("Riverside"))
        // Only https: an http link among words isn't picked out.
        assertNull(VideoLinks.find("Join at http://zoom.us/j/1 please"))
    }

    @Test
    fun `the server keeps only https links, trimmed, sealed, and says why it refuses one`() = runBlocking {
        val s = services()
        val id = s.admin()
        val saved = s.appointments.save(id, Appointment(at(today, 17), "Telehealth check-in", videoLink = "  $link  "))
        assertEquals(link, saved.videoLink)
        assertEquals(link, s.appointments.get(id, saved.id!!).videoLink)
        // Blank is none; leaving it out takes it away.
        assertNull(s.appointments.save(id, Appointment(at(today, 17), "Visit", videoLink = "   ")).videoLink)
        assertNull(s.appointments.save(id, saved.copy(videoLink = null), saved.id).videoLink)
        for (bad in listOf("http://zoom.us/j/1", "javascript:alert(1)", "data:text/html,<b>hi</b>", "zoom.us/j/1", "Join $link", "https://zoom.us@evil.example/j/1", "https://" + "a".repeat(2100) + ".com")) {
            try {
                s.appointments.save(id, Appointment(at(today, 17), "Visit", videoLink = bad))
                fail("kept $bad")
            } catch (e: ApiError) {
                assertEquals(bad, 400, e.status.value)
                assertTrue(e.message, e.message!!.contains("link"))
            }
        }
        // Sealed with the rest of the appointment.
        s.appointments.save(id, Appointment(at(today, 18), "Another", videoLink = link))
        val raw = s.db.tx { query("SELECT data FROM entries") { it.string("data") } }
        assertTrue(raw.isNotEmpty())
        assertTrue(raw.none { secret in it || "zoom.us" in it })
    }

    @Test
    fun `the field is on by default where appointments are`() {
        assertEquals(Module.APPOINTMENTS, Fields.ALL[Fields.APPOINTMENTS_VIDEO]!!.first)
        assertTrue(Fields.APPOINTMENTS_VIDEO in ConditionsService.layout(MyConditions(), FieldChoices()).effective)
        assertFalse(Fields.APPOINTMENTS_VIDEO in ConditionsService.layout(MyConditions(), FieldChoices(hide = setOf(Fields.APPOINTMENTS_VIDEO))).effective)
    }

    // ---- Join, in the person's own apps

    @Test
    fun `Right now offers Join from 15 minutes before until it ends, saying where it goes`() = runBlocking {
        val s = services()
        val id = s.admin()
        val a = s.appointments.save(id, Appointment(at(today, 16), "Telehealth check-in", 30, "Dr Patel", videoLink = link))
        s.appointments.save(id, Appointment(at(today, 16, 30), "In person", 30))

        fun item() = runBlocking { s.feed.feed(id, "today").now.single { it.id == "appointment:${a.id}" } }
        now = at(today, 15, 40)
        assertEquals(NowAction.APPOINTMENT_OPEN, item().action!!.action)
        now = at(today, 15, 45)
        val soon = item()
        assertEquals(NowAction.APPOINTMENT_JOIN, soon.action!!.action)
        assertEquals("Join", soon.action!!.label)
        assertEquals(link, soon.action!!.ids["url"])
        assertEquals(a.id, soon.action!!.ids["appointmentId"])
        assertEquals("Starts at 4:00 PM · with Dr Patel · opens zoom.us", soon.detail)
        now = at(today, 16, 10)
        assertEquals("Now, until 4:30 PM · with Dr Patel · opens zoom.us", item().detail)
        // The one in person never has Join.
        assertTrue(s.feed.feed(id, "today").now.filter { it.action?.action == NowAction.APPOINTMENT_JOIN }.all { it.id == "appointment:${a.id}" })
        // The timeline has it for Join until it's over.
        assertEquals(link, s.feed.feed(id, "today").items.single { it.ref == a.id }.videoLink)
        now = at(today, 16, 31)
        assertTrue(s.feed.feed(id, "today").now.none { it.id == "appointment:${a.id}" })
        val row = s.feed.feed(id, "today").items.single { it.ref == a.id }
        assertEquals(TimelineKind.APPOINTMENT, row.kind)
        assertNull(row.videoLink)
    }

    @Test
    fun `a reminder near the time has Join, which opens the app, never the link`() = runBlocking {
        val s = services()
        val id = s.admin()
        val a = s.appointments.save(id, Appointment(at(today, 17), "Telehealth check-in", with = "Dr Patel", videoLink = link, remindBefore = listOf(1440, 60)))
        val hour = s.appointments.reminders(id, s.profile(), at(today, 15, 55), at(today, 16, 5)).single()
        assertEquals(listOf("join", "open"), hour.actions.map { it.action })
        assertEquals("/appointments?join=${a.id}", hour.url)
        val day = s.appointments.reminders(id, s.profile(), at(today.minusDays(1), 16, 55), at(today.minusDays(1), 17, 5)).single()
        assertEquals(listOf("open"), day.actions.map { it.action })
        assertEquals("/appointments", day.url)
        for (r in listOf(hour, day)) {
            val words = listOf(r.title, r.body, r.privateTitle, r.privateBody, r.url, r.data.toString(), r.detailedData.toString()).joinToString("\n")
            assertFalse(words, words.contains(secret) || words.contains("zoom"))
            // What a browser gets by push, with names or without.
            for (names in listOf(true, false)) {
                val pushed = ApiJson.encodeToString(com.health.api.PushMessage.serializer(), Scheduler.message(r, ReminderPrefs(showNames = names)))
                assertFalse(pushed, pushed.contains(secret) || pushed.contains("zoom"))
            }
        }
    }

    // ---- Never anywhere else

    @Test
    fun `reports, exports and digests never carry the link`() = runBlocking {
        val s = services()
        val id = s.admin()
        s.appointments.save(id, Appointment(at(today.minusDays(2), 10), "Telehealth check-in", 30, "Dr Patel", "Video call", notes = "Went well.", videoLink = link))
        s.appointments.save(id, Appointment(at(today.plusDays(2), 10), "Follow-up", 30, "Dr Patel", videoLink = link))
        val profile = s.profile()
        val from = today.minusDays(30)
        val sections = s.platform.reports.sections(id, profile, from, today, listOf(ReportSectionKey.APPOINTMENTS))
        assertTrue(sections.toString().contains("Telehealth check-in"))
        assertFalse(sections.toString(), sections.toString().contains(secret) || sections.toString().contains("zoom"))
        assertTrue(s.platform.reports.pdf(id, from, today, setOf(ReportSectionKey.APPOINTMENTS)).isNotEmpty())
        val csv = s.platform.exports.csvFiles(id, from, today)
        assertTrue(csv.containsKey("appointments.csv"))
        assertFalse(csv.toString().contains(secret) || csv.toString().contains("zoom"))
        val fhir = s.platform.exports.fhir(id, from, today).toString()
        assertFalse(fhir.contains(secret) || fhir.contains("zoom"))
        val digest = s.platform.digests.build(id, profile, today.minusDays(today.dayOfWeek.value - 1L))
        val text = digest.toString()
        assertTrue(text, text.contains("Follow-up") || text.contains("Telehealth"))
        assertFalse(text, text.contains(secret) || text.contains("zoom"))
    }

    @Test
    fun `the AI connector's and the assistant's appointments tool never has the link`() = runBlocking {
        val s = services()
        val user = s.users.byUsername("admin")!!
        s.appointments.save(user.id, Appointment(at(today.plusDays(1), 10), "Telehealth check-in", with = "Dr Patel", videoLink = link))
        val mcp = com.health.server.mcp.McpServer(s)
        val call = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            put("params", buildJsonObject { put("name", "appointments"); put("arguments", buildJsonObject {}) })
        }
        val text = mcp.handle(com.health.server.mcp.McpServer.Caller(user, false, setOf(Module.APPOINTMENTS)), call).toString()
        assertTrue(text, text.contains("Telehealth check-in"))
        assertFalse(text, text.contains(secret) || text.contains("zoom"))
        // The assistant runs the same tool (AiTools.MODULES), so it gets the same words.
        assertEquals(Module.APPOINTMENTS, com.health.server.ai.AiTools.MODULES["appointments"])
        val direct = com.health.server.care.CareText.appointments(s, user, 30)
        assertFalse(direct, direct.contains(secret))
    }

    @Test
    fun `a day shown through a share never has the link`() {
        val day = com.health.api.DaySummary(
            today.toString(),
            modules = com.health.api.ModulesToday(appointments = listOf(Appointment(at(today, 16), "Check-up", videoLink = link))),
        )
        val seen = SharedView.limit(day, setOf(Module.APPOINTMENTS))
        assertEquals("Check-up", seen.modules.appointments!!.single().title)
        assertNull(seen.modules.appointments!!.single().videoLink)
        val feed = com.health.api.DayFeed(
            today.toString(),
            items = listOf(com.health.api.TimelineItem("appointment:a", TimelineKind.APPOINTMENT, at(today, 16), title = "Check-up", module = Module.APPOINTMENTS, videoLink = link)),
        )
        assertNull(SharedView.limit(feed, setOf(Module.APPOINTMENTS)).items.single().videoLink)
    }

    @Test
    fun `someone viewing a share sees the appointment, never its link`() = serverTest(services()) { s ->
        val ownerId = s.admin()
        s.users.create("sam", "Sam", password = "sam-password-123")
        now = at(today, 15, 50)
        val a = s.appointments.save(ownerId, Appointment(at(today, 16), "Telehealth check-in", 30, "Dr Patel", videoLink = link))
        val owner = adminBrowser()
        assertEquals(HttpStatusCode.OK, owner.postJson("/api/shares", """{"username":"sam","modules":["APPOINTMENTS"]}""").status)
        // The owner's own apps have it.
        assertTrue(owner.get("/api/appointments").bodyAsText().contains(secret))
        assertTrue(owner.get("/api/feed?date=today").bodyAsText().contains(secret))

        val viewer = browser().also { it.post("/api/auth/login") { json("""{"username":"sam","password":"sam-password-123"}""") } }
        suspend fun look(path: String) = viewer.get(path) { header(SharedView.HEADER, ownerId) }
        for (path in listOf("/api/appointments", "/api/appointments?upcoming=true", "/api/appointments/${a.id}", "/api/day/today", "/api/feed?date=today", "/api/appointments/${a.id}/suggestions")) {
            val response = look(path)
            assertEquals(path, HttpStatusCode.OK, response.status)
            val body = response.bodyAsText()
            assertFalse("$path: $body", body.contains(secret) || body.contains("zoom"))
        }
        assertEquals("Telehealth check-in", look("/api/appointments").json().jsonArray.single().jsonObject.str("title"))
        assertNull(look("/api/appointments/${a.id}").obj()["videoLink"])
        val modules = look("/api/day/today").obj()["modules"]!!.jsonObject
        assertNotNull(modules["appointments"])
        val items = look("/api/feed?date=today").obj()["items"]!!.jsonArray
        assertTrue(items.any { it.jsonObject["ref"]?.jsonPrimitive?.content == a.id })
        // A viewer can't change it, and the owner's is as it was.
        assertEquals(HttpStatusCode.Forbidden, viewer.post("/api/appointments") { csrf(); header(SharedView.HEADER, ownerId); json("""{"at":1,"title":"x"}""") }.status)
        assertEquals(JsonPrimitive(link), owner.get("/api/appointments/${a.id}").obj()["videoLink"])
        // Over HTTP, a bad link is a plain 400 saying why.
        val bad = owner.postJson("/api/appointments", """{"at":${at(today, 18)},"title":"x","videoLink":"http://zoom.us/j/1"}""")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertTrue(bad.bodyAsText().contains("https://"))
    }

    @Test
    fun `the service's own rules for Join`() {
        val a = Appointment(at(today, 16), "Visit", 30, videoLink = link)
        assertFalse(AppointmentsService.joinable(a, at(today, 15, 44)))
        assertTrue(AppointmentsService.joinable(a, at(today, 15, 45)))
        assertTrue(AppointmentsService.joinable(a, at(today, 16, 29)))
        assertFalse(AppointmentsService.joinable(a, at(today, 16, 30)))
        assertFalse(AppointmentsService.joinable(a.copy(videoLink = null), at(today, 16)))
        // Without a length, an hour.
        assertTrue(AppointmentsService.joinable(a.copy(durationMinutes = null), at(today, 16, 59)))
    }
}
