package com.health.server

import com.health.api.AlertKind
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Module
import com.health.api.Profile
import com.health.api.Sample
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Likely body temperature through the API: ready, shown, shared only with both features, a new ring, and never an alert's. */
class LikelyTemperatureRouteTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private val now = 1_794_470_400_000L // 2026-11-12 08:00 UTC

    private val ring = DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:01", "COLMI R02_C301")
    private val newRing = DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:02", "COLMI R02_C302")

    /** The ring's skin every half hour over the six hours before [to]. */
    private fun skin(to: Long, value: Double) = (0 until 12).map { Sample(Metric.SKIN_TEMPERATURE, to - it * 30 * minute, value = value) }

    @Test
    fun `ready after five thermometer readings on three days, shown when chosen, shared only with Sleep and Vitals`() {
        serverTest(testServices(clock = { now })) { s ->
            val me = runBlocking { s.users.byUsername("admin")!!.id }
            runBlocking { s.profiles.put(me, Profile(timezone = "UTC", modules = Module.DEFAULT + Module.VITALS)) }
            val admin = adminBrowser()
            // The ring around each reading (early mornings, before the last 24 hours) and now, 35.3 °C at the finger: "95.5 °F".
            val times = (1..5).map { now - it * day - 4 * hour }
            runBlocking { s.ingest.ingest(me, IngestBatch(ring, samples = times.flatMap { skin(it + hour, 35.3) } + skin(now, 35.3))) }
            // Nothing typed in yet: how many to take.
            val none = admin.get("/api/temperature/likely").obj()
            assertEquals("false", none.str("ready"))
            assertEquals("5", none.str("needed"))
            assertTrue(none.str("device").isNotBlank())
            assertNull(none["latest"])
            times.take(2).forEach { admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":36.9,"at":$it}""") }
            assertEquals("3", admin.get("/api/temperature/likely").obj().str("needed"))
            times.drop(2).forEach { admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":36.9,"at":$it}""") }

            val ready = admin.get("/api/temperature/likely").obj()
            assertEquals("true", ready.str("ready"))
            assertEquals("false", ready.str("show"))
            assertEquals("5", ready.str("used"))
            assertEquals("0.2", ready.str("spread"))
            assertEquals(36.9, ready["latest"]!!.jsonObject.str("value").toDouble(), 1e-9)
            assertEquals(35.3, ready["skin"]!!.jsonObject.str("value").toDouble(), 1e-9)
            assertEquals(12, ready["points"]!!.jsonArray.size)
            // Turned on: kept as the person's choice.
            assertEquals("true", admin.putJson("/api/temperature/likely", """{"show":true}""").obj().str("show"))
            assertEquals("true", admin.get("/api/temperature/likely").obj().str("show"))

            // Someone viewing a share: only with both the ring's (Sleep) and the thermometer's (Vitals).
            runBlocking {
                s.users.create("sam", "Sam", password = "sam-password-123")
                s.users.create("kim", "Kim", password = "kim-password-123")
            }
            admin.postJson("/api/shares", """{"username":"sam","modules":["SLEEP","VITALS"]}""")
            admin.postJson("/api/shares", """{"username":"kim","modules":["SLEEP"]}""")
            val sam = browser().also { it.post("/api/auth/login") { json("""{"username":"sam","password":"sam-password-123"}""") } }
            val kim = browser().also { it.post("/api/auth/login") { json("""{"username":"kim","password":"kim-password-123"}""") } }
            val seen = sam.get("/api/temperature/likely") { header("X-SAMH-View", me) }.obj()
            assertEquals("true", seen.str("ready"))
            assertNull(seen["previous"])
            val partly = kim.get("/api/temperature/likely") { header("X-SAMH-View", me) }.obj()
            assertEquals("false", partly.str("ready"))
            assertNull(partly["latest"])
            assertNull(partly["deviceId"])
            assertEquals(HttpStatusCode.Forbidden, sam.put("/api/temperature/likely") { header("X-SAMH-View", me); csrf(); json("""{"show":false}""") }.status)
        }
    }

    @Test
    fun `a new ring starts over, unless the person keeps the old one's`() {
        serverTest(testServices(clock = { now })) { s ->
            val me = runBlocking { s.users.byUsername("admin")!!.id }
            runBlocking { s.profiles.put(me, Profile(timezone = "UTC")) }
            val admin = adminBrowser()
            val times = (3..7).map { now - it * day + 2 * hour }
            runBlocking { s.ingest.ingest(me, IngestBatch(ring, samples = times.flatMap { skin(it + hour, 34.4) })) }
            times.forEach { admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":36.9,"at":$it}""") }
            assertEquals("true", admin.get("/api/temperature/likely").obj().str("ready"))
            // A new ring, worn since yesterday.
            runBlocking { s.ingest.ingest(me, IngestBatch(newRing, samples = skin(now, 34.0))) }
            val fresh = admin.get("/api/temperature/likely").obj()
            assertEquals("COLMI R02_C302", fresh.str("device"))
            assertEquals("false", fresh.str("ready"))
            assertEquals("COLMI R02_C301", fresh.str("previous"))
            val kept = admin.putJson("/api/temperature/likely", """{"keep":true}""").obj()
            assertEquals("true", kept.str("ready"))
            assertEquals("COLMI R02_C301", kept.str("keptFrom"))
            assertEquals(36.5, kept["latest"]!!.jsonObject.str("value").toDouble(), 1e-9)
            // The old ring's own, asked for by name.
            val old = kept["previousId"]?.jsonPrimitive?.content ?: fresh.str("previousId")
            assertEquals("true", admin.get("/api/temperature/likely?device=$old").obj().str("ready"))
            // Started over.
            val over = admin.putJson("/api/temperature/likely", """{"keep":false}""").obj()
            assertEquals("false", over.str("ready"))
            assertNull(over["keptFrom"])
        }
    }

    @Test
    fun `the estimate never feeds an alert, the thermometer rules or the illness check, and is never kept as a reading`() {
        var clock = now
        serverTest(testServices(clock = { clock })) { s ->
            val me = runBlocking { s.users.byUsername("admin")!!.id }
            runBlocking { s.profiles.put(me, Profile(timezone = "UTC", modules = Module.DEFAULT + Module.VITALS)) }
            val admin = adminBrowser()
            admin.putJson("/api/alerts/settings", """{"extra":{"thermometer":true}}""")
            // A ring that reads 4 °C under the thermometer, so the ring's 34.4 °C now is a "likely" 38.4 °C: a fever, if it were a reading.
            val times = (1..5).map { now - it * day + 2 * hour }
            runBlocking { s.ingest.ingest(me, IngestBatch(ring, samples = times.flatMap { skin(it + hour, 33.0) } + skin(now, 34.4))) }
            times.forEach { admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":37.0,"at":$it}""") }
            val readings = admin.get("/api/measurements?metric=BODY_TEMPERATURE&days=30").bodyAsText()
            runBlocking { s.alerts.check(me, force = true) }
            val alertsBefore = admin.get("/api/alerts").obj()["alerts"]!!.jsonArray
            val todayBefore = admin.get("/api/day/today").obj()["insights"].toString()

            admin.putJson("/api/temperature/likely", """{"show":true}""")
            val likely = admin.get("/api/temperature/likely").obj()
            assertEquals(38.4, likely["latest"]!!.jsonObject.str("value").toDouble(), 1e-9)
            clock += 10 * minute
            val raised = runBlocking { s.alerts.check(me, force = true) }
            assertTrue(raised.isEmpty())
            assertEquals(alertsBefore, admin.get("/api/alerts").obj()["alerts"]!!.jsonArray)
            assertTrue(alertsBefore.none { it.jsonObject.str("kind") == AlertKind.POSSIBLE_FEVER.name })
            assertEquals(todayBefore, admin.get("/api/day/today").obj()["insights"].toString())
            // Not a reading: the thermometer's list is as it was.
            assertEquals(readings, admin.get("/api/measurements?metric=BODY_TEMPERATURE&days=30").bodyAsText())
            val stored = runBlocking { s.records.samples(me, now - 30 * day, clock + hour, listOf(Metric.BODY_TEMPERATURE)) }
            assertEquals(5, stored.size)
            assertFalse(stored.any { it.value > 37.0 })

            // A real thermometer reading of 38.4 °C, by contrast, is a fever alert.
            admin.postJson("/api/measurements", """{"metric":"BODY_TEMPERATURE","value":38.4,"at":${clock - minute}}""")
            clock += 10 * minute
            val fever = runBlocking { s.alerts.check(me, force = true) }
            assertEquals(listOf(AlertKind.POSSIBLE_FEVER), fever.map { it.kind })
        }
    }
}
