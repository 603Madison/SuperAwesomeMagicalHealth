package com.health.server

import com.health.api.ApiJson
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Point
import com.health.api.Profile
import com.health.api.Sample
import com.health.api.SleepSession
import com.health.api.SleepStage
import com.health.api.SleepSummary
import com.health.api.StageSpan
import com.health.server.insights.DayService
import com.health.server.insights.Scoring
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * The faster paths (docs/performance.md) answer exactly as the plain ones did: nights from their own
 * readings, charts from times and values only, a blood pressure's pulse found by its moment, devices'
 * counts kept until readings change, the day's readings found by the index made for them.
 */
class PerformanceTest {
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 20)
    private val now = at(today, 21)
    private val minute = 60_000L
    private val hour = 60 * minute
    private fun at(date: LocalDate, hour: Int, minute: Int = 0) = date.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private val ring = DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:01", "Ring")
    private val watch = DeviceInfo(DeviceKind.HEALTH_CONNECT, "watch", "Watch")

    private fun services() = testServices(clock = { now }).also { s ->
        runBlocking {
            s.bootstrap()
            s.profiles.put(s.users.byUsername("admin")!!.id, Profile(timezone = zone.id))
        }
    }

    private fun Services.admin() = runBlocking { users.byUsername("admin")!!.id }

    /** Ten nights from a ring and a watch, with heart rate and HRV all day long and a little noise. */
    private fun Services.tenNights(id: String) = runBlocking {
        (1..10).forEach { d ->
            val night = today.minusDays(d.toLong())
            val bed = at(night.minusDays(1), 23, d)
            val wake = bed + 7 * hour + d * minute
            val stages = listOf(StageSpan(SleepStage.LIGHT, bed, bed + 2 * hour), StageSpan(SleepStage.DEEP, bed + 2 * hour, bed + 4 * hour), StageSpan(SleepStage.REM, bed + 4 * hour, wake))
            listOf(ring, watch).forEachIndexed { i, device ->
                val readings = (0 until 30 * 60 step 3).flatMap { m ->
                    val t = bed - 6 * hour + m * minute
                    listOfNotNull(Sample(Metric.HEART_RATE, t, value = 50.0 + (m * 7 + i * 3) % 23), if (m % 30 == 0) Sample(Metric.HRV, t, value = 30.0 + (m + i) % 17) else null)
                }
                ingest.ingest(id, IngestBatch(device, readings, sleep = if (i == 0 || d % 2 == 0) listOf(SleepSession(bed + i * minute, wake, stages)) else emptyList()))
            }
        }
    }

    @Test
    fun `each night's summary is the same from its own readings as from all of them`() = serverTest(services()) { s ->
        val id = s.admin()
        s.tenNights(id)
        for (days in listOf(1, 3, 7, 30)) {
            val from = now - days * DAY
            val sessions = runBlocking { s.records.sleep(id, from, now + DAY) }.reversed()
            val all = runBlocking { s.records.samples(id, from - DAY, now + DAY, listOf(Metric.HEART_RATE, Metric.HRV)) }
            val plain = sessions.map { DayService.summarize(it, all) }
            val served = ApiJson.decodeFromString(ListSerializer(SleepSummary.serializer()), adminBrowser().get("/api/sleep?days=$days").bodyAsText())
            assertTrue(plain.isNotEmpty() || days == 1)
            assertEquals(plain, served)
        }
    }

    @Test
    fun `a chart's series is the same from times and values as from whole readings`() = serverTest(services()) { s ->
        val id = s.admin()
        s.tenNights(id)
        val admin = adminBrowser()
        for ((metric, span, points) in listOf(Triple(Metric.HEART_RATE, DAY, 400), Triple(Metric.HEART_RATE, 10 * DAY, 50), Triple(Metric.HRV, 10 * DAY, 400))) {
            val from = now - span
            val raw = runBlocking { s.records.samples(id, from, now, listOf(metric)) }.map { Point(it.start, it.value) }
            val width = (span / points).coerceAtLeast(60_000)
            val plain = if (raw.size <= points) raw else DayService.bucket(raw, width)
            val served = ApiJson.decodeFromString(ListSerializer(Point.serializer()), admin.get("/api/series?metric=$metric&from=$from&to=$now&points=$points").bodyAsText())
            assertEquals(plain, served)
        }
    }

    @Test
    fun `a blood pressure reading's pulse comes from the heart rate at that very moment`() = runBlocking {
        val s = services()
        val id = s.admin()
        val monitor = DeviceInfo(DeviceKind.HEALTH_CONNECT, "hc", "Health Connect")
        val t = at(today, 12)
        s.ingest.ingest(
            id,
            IngestBatch(
                monitor,
                listOf(
                    Sample(Metric.BLOOD_PRESSURE_SYSTOLIC, t, value = 122.0), Sample(Metric.BLOOD_PRESSURE_DIASTOLIC, t, value = 78.0), Sample(Metric.HEART_RATE, t, value = 66.0),
                    Sample(Metric.HEART_RATE, t + minute, value = 90.0),
                    Sample(Metric.BLOOD_PRESSURE_SYSTOLIC, t + hour, value = 118.0), Sample(Metric.BLOOD_PRESSURE_DIASTOLIC, t + hour + 30_000, value = 75.0),
                ),
            ),
        )
        // Another device's heart rate at the same moment isn't this reading's pulse.
        s.ingest.ingest(id, IngestBatch(ring, listOf(Sample(Metric.HEART_RATE, t + hour, value = 101.0))))
        val list = s.tracking.vitals.bloodPressure(id, at(today, 0), at(today.plusDays(1), 0))
        assertEquals(listOf(118 to null, 122 to 66), list.map { it.systolic to it.pulse })
    }

    @Test
    fun `devices' counts of readings follow what's added and removed`() = serverTest(services()) { s ->
        val id = s.admin()
        val admin = adminBrowser()
        suspend fun counts() = admin.get("/api/devices").json().jsonArray.associate { it.jsonObject.str("name") to it.jsonObject["samples"]!!.jsonPrimitive.long }
        s.ingest.ingest(id, IngestBatch(ring, (0 until 5).map { Sample(Metric.HEART_RATE, now - it * minute, value = 60.0) }))
        assertEquals(mapOf("Ring" to 5L), counts())
        // Sent again: the same five. Then more.
        s.ingest.ingest(id, IngestBatch(ring, (0 until 5).map { Sample(Metric.HEART_RATE, now - it * minute, value = 61.0) }))
        assertEquals(mapOf("Ring" to 5L), counts())
        s.ingest.ingest(id, IngestBatch(ring, (5 until 8).map { Sample(Metric.HEART_RATE, now - it * minute, value = 61.0) }))
        assertEquals(mapOf("Ring" to 8L), counts())
        // One entered by hand, then deleted.
        val manual = admin.postJson("/api/measurements", """{"metric":"WEIGHT","value":70.5}""").obj()["id"]!!.jsonPrimitive.long
        assertEquals(mapOf("Ring" to 8L, "Entered by hand" to 1L), counts())
        admin.delete("/api/measurements/$manual") { csrf() }
        assertEquals(mapOf("Ring" to 8L, "Entered by hand" to 0L), counts())
        // A device forgotten takes its readings with it; the others keep theirs.
        s.ingest.ingest(id, IngestBatch(watch, listOf(Sample(Metric.STEPS, now - hour, now - hour + 10 * minute, 500.0))))
        val watchId = runBlocking { s.devices.list(id) }.first { it.name == "Watch" }.id
        assertEquals(1L, counts()["Watch"])
        admin.delete("/api/devices/$watchId") { csrf() }
        assertEquals(mapOf("Ring" to 8L, "Entered by hand" to 0L), counts())
    }

    @Test
    fun `a profile saved is the one read back`() = runBlocking {
        val s = services()
        val id = s.admin()
        assertEquals(zone.id, s.profiles.get(id).timezone)
        s.profiles.put(id, Profile(timezone = "Europe/London", heightCm = 170.0))
        assertEquals(Profile(timezone = "Europe/London", heightCm = 170.0), s.profiles.get(id))
        assertEquals(Profile(), s.profiles.get("nobody"))
    }

    @Test
    fun `a median is the same from plain doubles`() {
        assertEquals(null, Scoring.median(emptyList()))
        assertEquals(3.0, Scoring.median(listOf(5.0, 3.0, 1.0))!!, 0.0)
        assertEquals(2.5, Scoring.median(listOf(4.0, 1.0, 3.0, 2.0))!!, 0.0)
    }

    @Test
    fun `a day's readings are found by when they were taken`() = runBlocking {
        val s = services()
        val plan = s.db.tx {
            query("EXPLAIN QUERY PLAN SELECT s.id FROM samples s JOIN devices d ON d.id = s.device_id WHERE s.user_id = ? AND s.start >= ? AND s.start < ? ORDER BY s.start", "u", 0L, 1L) { it.string("detail") }
        }
        assertTrue(plan.toString(), plan.any { "samples_user_start" in it })
        assertTrue(plan.toString(), plan.none { "TEMP B-TREE" in it })
    }

    @Test
    fun `some metrics' readings are found by metric, in the same order as all of them`() = runBlocking {
        val s = services()
        val id = s.admin()
        s.tenNights(id)
        val at = now - 5 * hour
        // Two devices with readings at the very same moments, so the order among equals shows.
        listOf(ring, watch).forEach { d ->
            s.ingest.ingest(id, IngestBatch(d, (0 until 20).flatMap { i ->
                listOf(Sample(Metric.WEIGHT, at + i * minute, value = 70.0 + i), Sample(Metric.BODY_FAT, at + i * minute, value = 20.0 + i), Sample(Metric.SPO2, at + i * minute, value = 97.0))
            }))
        }
        val from = now - 20 * DAY
        val all = s.records.samples(id, from, now + hour)
        for (metrics in listOf(listOf(Metric.WEIGHT), listOf(Metric.WEIGHT, Metric.BODY_FAT), listOf(Metric.HEART_RATE, Metric.HRV), listOf(Metric.SPO2, Metric.WEIGHT, Metric.BODY_FAT))) {
            assertEquals(metrics.toString(), all.filter { it.metric in metrics }, s.records.samples(id, from, now + hour, metrics))
        }
        val spans = listOf(from..now, (now - 6 * hour)..(now - 4 * hour), LongRange.EMPTY)
        val during = s.records.samplesDuring(id, spans, listOf(Metric.HEART_RATE, Metric.HRV))
        spans.forEachIndexed { i, span ->
            assertEquals(s.records.samples(id, span.first, span.last + 1).filter { it.metric == Metric.HEART_RATE || it.metric == Metric.HRV }.takeIf { !span.isEmpty() }.orEmpty(), during[i])
        }
        val plan = s.db.tx {
            query("EXPLAIN QUERY PLAN SELECT s.id FROM samples s INDEXED BY samples_metric JOIN devices d ON d.id = s.device_id WHERE s.user_id = ? AND s.metric IN ('WEIGHT','BODY_FAT') AND s.start >= ? AND s.start < ? ORDER BY s.start, s.id", "u", 0L, 1L) { it.string("detail") }
        }
        assertTrue(plan.toString(), plan.any { "samples_metric" in it && "metric=?" in it })
    }

    @Test
    fun `days kept decoded in memory follow every change, as day_cache does`() = runBlocking {
        val s = services()
        val id = s.admin()
        s.tenNights(id)
        val days = s.profiles.days(id)
        val from = today.minusDays(20)
        suspend fun stats() = s.days.stats(id, from, today, days)
        // What the plain path (nothing kept anywhere) works out.
        suspend fun fresh(): List<com.health.server.insights.DayStats> {
            s.days.changedAll(id)
            return stats().also { s.days.forgetDecoded() }
        }

        val first = stats()
        // The 21 days, and the two weeks before for each device's usual (a ring and a watch).
        val kept = s.days.decodedCount()
        assertEquals(21 + 14, kept)
        val hits = s.days.memoryHits.get()
        assertEquals(first, stats())
        assertEquals(kept.toLong(), s.days.memoryHits.get() - hits)
        // Only in day_cache: read and decoded again, then kept in memory once more.
        s.days.forgetDecoded()
        assertEquals(first, stats())
        assertEquals(kept, s.days.decodedCount())

        // A reading added: its day (and the next) worked out again; the rest stay decoded.
        s.ingest.ingest(id, IngestBatch(watch, listOf(Sample(Metric.STEPS, at(today.minusDays(3), 12), at(today.minusDays(3), 12, 30), 4_321.0))))
        assertEquals(kept - 2, s.days.decodedCount())
        val after = stats()
        assertEquals(4_321, after.first { it.date == today.minusDays(3).toString() }.steps)
        assertEquals(fresh(), stats())

        // One day, every day, everyone's: each clears what it says.
        stats()
        s.days.changedDate(id, today.minusDays(5))
        assertEquals(kept - 1, s.days.decodedCount())
        s.days.changedAll(id)
        assertEquals(0, s.days.decodedCount())
        stats()
        s.days.changedEveryone()
        assertEquals(0, s.days.decodedCount())
    }

    @Test
    fun `days kept decoded are bounded`() = runBlocking {
        val s = services()
        val id = s.admin()
        val days = s.profiles.days(id)
        s.days.stats(id, today.minusDays(DayService.DECODED_DAYS + 50L), today, days)
        assertEquals(DayService.DECODED_DAYS, s.days.decodedCount())
    }

    private companion object {
        const val DAY = 24 * 3_600_000L
    }
}
