package com.health.server

import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IllnessCheckIn
import com.health.api.IllnessView
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Module
import com.health.api.Profile
import com.health.api.Sample
import com.health.server.health.Ingest
import com.health.server.modules.EntryKind
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * A thermometer reading typed in (+ › Temperature, POST /api/measurements): only a body's
 * temperature in °C, with a hint where it looks like °F; one counts for likely body temperature
 * and the thermometer alerts; a feeling ill check-in's temperature is one too, counted once, and
 * follows the check-in when it's changed or deleted; + offers it where it helps.
 */
class TemperatureEntryTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private val now = 1_794_470_400_000L // 2026-11-12 08:00 UTC

    private val ring = DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:01", "COLMI R02_C301")

    private fun skin(to: Long, value: Double) = (0 until 12).map { Sample(Metric.SKIN_TEMPERATURE, to - it * 30 * minute, value = value) }

    private fun services(clock: () -> Long = { now }, modules: Set<Module> = Module.DEFAULT) = testServices(clock = clock).also { s ->
        runBlocking {
            s.bootstrap()
            s.profiles.put(s.users.byUsername("admin")!!.id, Profile(timezone = "UTC", modules = modules))
        }
    }

    private suspend fun Services.temperatures(me: String) = records.samples(me, now - 30 * day, now + day, listOf(Metric.BODY_TEMPERATURE))

    @Test
    fun `only a body temperature in Celsius is kept, and Fahrenheit typed as Celsius is pointed out`() = serverTest(services()) { s ->
        val me = s.users.byUsername("admin")!!.id
        val admin = adminBrowser()
        val f = admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":100.4,"at":${now - hour}}""")
        assertEquals(HttpStatusCode.BadRequest, f.status)
        assertTrue(f.bodyAsText(), f.bodyAsText().contains("That looks like °F") && f.bodyAsText().contains("38.0 °C"))
        val cold = admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":25.0,"at":${now - hour}}""")
        assertEquals(HttpStatusCode.BadRequest, cold.status)
        assertTrue(cold.bodyAsText(), cold.bodyAsText().contains("between 30 and 45 °C"))
        assertEquals(HttpStatusCode.BadRequest, admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":45.1}""").status)
        assertTrue(s.temperatures(me).isEmpty())

        // 30 and 45 are the edges, kept; on the person's "Entered by hand", at the time chosen.
        assertEquals(HttpStatusCode.OK, admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":37.2,"at":${now - hour}}""").status)
        assertEquals(HttpStatusCode.OK, admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":30.0,"at":${now - 2 * hour}}""").status)
        assertEquals(HttpStatusCode.OK, admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":45.0,"at":${now - 3 * hour}}""").status)
        val kept = s.temperatures(me)
        assertEquals(listOf(45.0, 30.0, 37.2), kept.map { it.value })
        assertEquals(listOf("Entered by hand"), kept.map { it.deviceName }.distinct())
        assertEquals("That looks like °F. Body temperature is saved in °C: 37.0 °C is the same.", Ingest.temperatureProblem(98.6))
    }

    @Test
    fun `a typed reading counts for likely body temperature and is watched by the thermometer alerts`() {
        var clock = now
        serverTest(services(clock = { clock })) { s ->
            val me = s.users.byUsername("admin")!!.id
            val admin = adminBrowser()
            val times = (1..5).map { now - it * day - 4 * hour }
            runBlocking { s.ingest.ingest(me, IngestBatch(ring, samples = times.flatMap { skin(it + hour, 35.3) } + skin(now, 35.3))) }
            assertEquals("5", admin.get("/api/temperature/likely").obj().str("needed"))
            admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":36.9,"at":${times[0]}}""")
            assertEquals("4", admin.get("/api/temperature/likely").obj().str("needed"))

            // With Thermometer readings on, a fever typed in is an alert, as from a thermometer.
            admin.putJson("/api/alerts/settings", """{"extra":{"thermometer":true}}""")
            clock += 2 * minute
            admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":38.6,"at":${clock - minute}}""")
            val alert = admin.get("/api/alerts").obj()["alerts"]!!.jsonArray.single().jsonObject
            assertEquals("POSSIBLE_FEVER", alert.str("kind"))
            assertEquals("Your temperature shows a fever", alert.str("title"))
        }
    }

    @Test
    fun `a check-in's temperature is a reading too, counted once, and follows the check-in`() {
        var clock = now
        serverTest(services(clock = { clock })) { s ->
            val me = s.users.byUsername("admin")!!.id
            val admin = adminBrowser()
            val started = admin.postJson("/api/illness", """{"onset":${now - 2 * day},"checkIn":{"at":${now - day},"symptoms":{"COUGH":2},"temperatureC":38.3}}""")
            assertEquals(started.bodyAsText(), HttpStatusCode.OK, started.status)
            val id = com.health.api.ApiJson.decodeFromString(IllnessView.serializer(), started.bodyAsText()).episode.id!!
            // Kept as a thermometer reading, by hand.
            assertEquals(listOf(38.3 to "Entered by hand"), s.temperatures(me).map { it.value to it.deviceName })
            // Counted once in the picture, not twice (the reading and the check-in).
            val episode = s.illness.episode(me, id)
            assertEquals(listOf(now - day to 38.3), s.illness.input(me, episode).first.temperatures)

            // With a typed reading too: both, each once.
            admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":38.9,"at":${now - 2 * hour}}""")
            assertEquals(listOf(now - day to 38.3, now - 2 * hour to 38.9), s.illness.input(me, episode).first.temperatures)
            assertEquals(38.9, s.illness.view(me, id).days.mapNotNull { it.temperatureC }.max(), 1e-9)

            // Today's check-in, then changed: its reading changes with it; the typed one stays.
            val saved = admin.postJson("/api/illness/$id/checkins", """{"at":${now - hour},"symptoms":{"COUGH":1},"temperatureC":37.8}""")
            val checkIn = com.health.api.ApiJson.decodeFromString(IllnessCheckIn.serializer(), saved.bodyAsText()).id!!
            assertEquals(listOf(38.3, 38.9, 37.8), s.temperatures(me).map { it.value })
            admin.putJson("/api/illness/$id/checkins/$checkIn", """{"at":${now - hour},"symptoms":{"COUGH":1},"temperatureC":38.1}""")
            assertEquals(listOf(38.3, 38.9, 38.1), s.temperatures(me).map { it.value })
            // Moved to another time: the reading moves.
            admin.putJson("/api/illness/$id/checkins/$checkIn", """{"at":${now - 30 * minute},"symptoms":{"COUGH":1},"temperatureC":38.1}""")
            assertEquals(listOf(now - day, now - 2 * hour, now - 30 * minute), s.temperatures(me).map { it.start })
            // Its temperature taken out: the reading goes.
            admin.putJson("/api/illness/$id/checkins/$checkIn", """{"at":${now - 30 * minute},"symptoms":{"COUGH":1}}""")
            assertEquals(listOf(38.3, 38.9), s.temperatures(me).map { it.value })
            admin.putJson("/api/illness/$id/checkins/$checkIn", """{"at":${now - 30 * minute},"symptoms":{"COUGH":1},"temperatureC":37.6}""")
            // Deleted: its reading goes too.
            assertEquals(HttpStatusCode.OK, admin.delete("/api/illness/$id/checkins/$checkIn") { csrf() }.status)
            assertEquals(listOf(38.3, 38.9), s.temperatures(me).map { it.value })

            // A check-in saved before temperatures were kept as readings: still counted, from the check-in.
            val old = IllnessCheckIn(now - 3 * hour, mapOf("COUGH" to 1), temperatureC = 38.4, episodeId = id)
            s.entries.put(me, EntryKind.ILLNESS_CHECKIN, null, LocalDate.of(2026, 11, 12), old.at, old, IllnessCheckIn.serializer())
            assertEquals(listOf(38.3, 38.9), s.temperatures(me).map { it.value })
            assertTrue((now - 3 * hour to 38.4) in s.illness.input(me, episode).first.temperatures)
            assertEquals(3, s.illness.input(me, episode).first.temperatures.size)

            // The illness deleted: the readings its check-ins made go; the one typed in stays.
            assertEquals(HttpStatusCode.OK, admin.delete("/api/illness/$id") { csrf() }.status)
            assertEquals(listOf(38.9), s.temperatures(me).map { it.value })
        }
    }

    @Test
    fun `a reading changed by hand since isn't taken away with the check-in`() = serverTest(services()) { s ->
        val me = s.users.byUsername("admin")!!.id
        val admin = adminBrowser()
        val view = admin.postJson("/api/illness", """{"onset":${now - day},"checkIn":{"at":${now - hour},"symptoms":{"COUGH":2},"temperatureC":38.3}}""").bodyAsText()
        val episode = com.health.api.ApiJson.decodeFromString(IllnessView.serializer(), view)
        val checkIn = episode.checkIns.single().id!!
        // Typed again from + at the same moment, a different number: that one is the person's now.
        admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":38.5,"at":${now - hour}}""")
        admin.delete("/api/illness/${episode.episode.id}/checkins/$checkIn") { csrf() }
        assertEquals(listOf(38.5), s.temperatures(me).map { it.value })
    }

    @Test
    fun `plus offers a temperature where it helps`() = serverTest(services()) { s ->
        val me = s.users.byUsername("admin")!!.id
        val admin = adminBrowser()
        suspend fun offered() = admin.get("/api/feed").obj().str("logTemperature")
        // Nothing that reads one: not offered.
        assertEquals("false", offered())
        // Thermometer readings watched.
        admin.putJson("/api/alerts/settings", """{"extra":{"thermometer":true}}""")
        assertEquals("true", offered())
        admin.putJson("/api/alerts/settings", """{"extra":{"thermometer":false,"fever":true}}""")
        assertEquals("true", offered())
        admin.putJson("/api/alerts/settings", """{"extra":{"thermometer":false,"fever":false}}""")
        assertEquals("false", offered())
        // Feeling ill.
        val started = admin.postJson("/api/illness", """{"onset":${now - day}}""")
        assertEquals("true", offered())
        val id = com.health.api.ApiJson.decodeFromString(IllnessView.serializer(), started.bodyAsText()).episode.id!!
        admin.postJson("/api/illness/$id/end", "{}")
        assertEquals("false", offered())
        // A ring measuring skin temperature: likely body temperature needs thermometer readings.
        runBlocking { s.ingest.ingest(me, IngestBatch(ring, samples = skin(now, 35.3))) }
        assertEquals("true", offered())
        // With Vitals on, always.
        val vitalsOnly = services(modules = setOf(Module.VITALS))
        assertTrue(vitalsOnly.feed.logsTemperature(vitalsOnly.users.byUsername("admin")!!.id, setOf(Module.VITALS), now))
        // Never in someone else's view of the day.
        assertFalse(SharedViewFeed.offered(s, me))
    }

    /** What a share's viewer gets of the day: never the offer, which is the person's own. */
    private object SharedViewFeed {
        suspend fun offered(s: Services, me: String): Boolean =
            s.feed.feed(me, "today", com.health.server.care.ViewScope(me, setOf(Module.VITALS, Module.SYMPTOMS)), viewerId = me).logTemperature
    }
}
