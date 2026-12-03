package com.health.server

import com.health.api.BloodPressure
import com.health.api.DeviceChoices
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.MetricChoice
import com.health.api.Module
import com.health.api.Profile
import com.health.api.Sample
import com.health.server.care.SharedView
import com.health.server.health.StoredSample
import com.health.server.insights.Combine
import com.health.server.insights.DeviceRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Bluetooth's standard health devices, read by the phone itself: a thermometer's body temperature,
 * a scale's body composition, a cuff's irregular pulse, and a fingertip oximeter's spot readings,
 * which don't stand in for what a ring measured.
 */
class StandardDevicesTest {
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 20)
    private val now = at(today, 21)
    private fun at(date: LocalDate, hour: Int, minute: Int = 0) = LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun services() = testServices(clock = { now }).also { s ->
        runBlocking {
            s.bootstrap()
            s.profiles.put(s.users.byUsername("admin")!!.id, Profile(timezone = zone.id, modules = Module.entries.toSet()))
        }
    }

    private fun Services.admin() = runBlocking { users.byUsername("admin")!!.id }

    private val thermometer = DeviceInfo(DeviceKind.THERMOMETER, "C0:26:DA:00:11:22", "Braun ThermoScan 7")

    @Test
    fun `a thermometer's body temperature is kept apart from skin temperature, and a misread is left out`() = runBlocking {
        val s = services()
        val id = s.admin()
        val result = s.ingest.ingest(
            id,
            IngestBatch(
                thermometer,
                listOf(
                    Sample(Metric.BODY_TEMPERATURE, at(today, 8), value = 37.9),
                    Sample(Metric.BODY_TEMPERATURE, at(today, 12), value = 36.8),
                    // Outside 30–45 °C: a room's temperature, or Fahrenheit read as Celsius.
                    Sample(Metric.BODY_TEMPERATURE, at(today, 13), value = 22.0),
                    Sample(Metric.BODY_TEMPERATURE, at(today, 14), value = 99.5),
                ),
            ),
        )
        assertEquals(2, result.samples)
        // Sent again (a thermometer's memory, re-sent): kept once.
        s.ingest.ingest(id, IngestBatch(thermometer, listOf(Sample(Metric.BODY_TEMPERATURE, at(today, 8), value = 37.9))))
        val kept = s.records.samples(id, at(today, 0), at(today, 23), listOf(Metric.BODY_TEMPERATURE))
        assertEquals(listOf(37.9, 36.8), kept.map { it.value })
        assertEquals(listOf("Braun ThermoScan 7"), kept.map { it.deviceName }.distinct())
        assertTrue(s.records.samples(id, at(today, 0), at(today, 23), listOf(Metric.SKIN_TEMPERATURE)).isEmpty())
        assertEquals(DeviceKind.THERMOMETER, s.devices.list(id).single().kind)
    }

    @Test
    fun `body temperature can be entered by hand, and only within the sane range`() = runBlocking {
        val s = services()
        val id = s.admin()
        assertEquals(38.2, s.ingest.manualSample(id, Sample(Metric.BODY_TEMPERATURE, at(today, 9), value = 38.2)).value, 1e-9)
        val refused = runCatching { s.ingest.manualSample(id, Sample(Metric.BODY_TEMPERATURE, at(today, 10), value = 46.0)) }.exceptionOrNull()
        assertTrue(refused is ApiError)
    }

    @Test
    fun `a body composition scale's readings land in weight, body fat, muscle and water`() = runBlocking {
        val s = services()
        val id = s.admin()
        val t = at(today, 7)
        val scale = DeviceInfo(DeviceKind.SCALE, "D4:43:8A:12:34:56", "Body composition scale")
        s.ingest.ingest(
            id,
            IngestBatch(
                scale,
                listOf(
                    Sample(Metric.WEIGHT, t, value = 70.2), Sample(Metric.BODY_FAT, t, value = 24.5),
                    Sample(Metric.MUSCLE_MASS, t, value = 50.1), Sample(Metric.BODY_WATER, t, value = 55.0),
                    // Water of 2%: not a reading.
                    Sample(Metric.BODY_WATER, t + 60_000, value = 2.0),
                ),
            ),
        )
        val kept = s.records.samples(id, at(today, 0), at(today, 23), listOf(Metric.WEIGHT, Metric.BODY_FAT, Metric.MUSCLE_MASS, Metric.BODY_WATER))
        assertEquals(setOf(Metric.WEIGHT, Metric.BODY_FAT, Metric.MUSCLE_MASS, Metric.BODY_WATER), kept.map { it.metric }.toSet())
        assertEquals(4, kept.size)
        assertEquals(70.2, s.days.summary(id, today.toString()).weightKg!!, 1e-9)
    }

    @Test
    fun `body temperature is shared with vitals, and body composition with the body`() {
        assertEquals(Module.VITALS, SharedView.moduleOf(Metric.BODY_TEMPERATURE))
        assertEquals(Module.BODY, SharedView.moduleOf(Metric.MUSCLE_MASS))
        assertEquals(Module.BODY, SharedView.moduleOf(Metric.BODY_WATER))
    }

    @Test
    fun `a cuff's irregular pulse is kept with its reading, and a resend replaces it`() = runBlocking {
        val s = services()
        val id = s.admin()
        val cuff = DeviceInfo(DeviceKind.BP_MONITOR, "00:5F:BF:11:22:33", "Omron M7")
        val reading = BloodPressure(at(today, 8), 142, 91, pulse = 88, irregularPulse = true)
        s.ingest.ingest(id, IngestBatch(cuff, bloodPressure = listOf(reading, BloodPressure(at(today, 9), 128, 80, pulse = 66, irregularPulse = false))))
        s.ingest.ingest(id, IngestBatch(cuff, bloodPressure = listOf(reading)))
        s.tracking.vitals.saveBloodPressure(id, BloodPressure(at(today, 10), 125, 79))
        val list = s.tracking.vitals.bloodPressure(id, 7)
        assertEquals(listOf(125, 128, 142), list.map { it.systolic })
        assertEquals(listOf(null, false, true), list.map { it.irregularPulse })
    }

    // ---- Spot readings and worn devices ----

    private val ring = DeviceRef("ring", "Colmi R02", DeviceKind.COLMI_RING)
    private val oximeter = DeviceRef("ox", "Pulse oximeter", DeviceKind.PULSE_OXIMETER)
    private val devices = listOf(ring, oximeter).associateBy { it.id }
    private fun sample(device: DeviceRef, metric: Metric, at: Long, value: Double) = StoredSample(0, device.id, device.name, false, metric, at, null, value)

    @Test
    fun `a fingertip oximeter's spot reading doesn't stand in for what the ring measured`() {
        val t = at(today, 3)
        val samples = listOf(
            sample(ring, Metric.SPO2, t, 96.0), sample(ring, Metric.SPO2, t + 3_600_000, 95.0),
            sample(ring, Metric.HEART_RATE, t, 54.0),
            sample(oximeter, Metric.SPO2, t + 600_000, 91.0), sample(oximeter, Metric.HEART_RATE, t + 600_000, 70.0),
        )
        val kept = Combine.wornFirst(samples, devices, DeviceChoices())
        assertEquals(setOf("ring"), kept.map { it.deviceId }.toSet())
        // Chosen for blood oxygen: it counts there, and still not for heart rate.
        val chosen = Combine.wornFirst(samples, devices, DeviceChoices(listOf(MetricChoice(Metric.SPO2, "ox"))))
        assertEquals(listOf(91.0), chosen.filter { it.deviceId == "ox" }.map { it.value })
    }

    @Test
    fun `with nothing worn, the oximeter's readings are the day's`() {
        val t = at(today, 10)
        val samples = listOf(sample(oximeter, Metric.SPO2, t, 97.0), sample(oximeter, Metric.HEART_RATE, t, 66.0))
        assertEquals(samples, Combine.wornFirst(samples, devices, DeviceChoices()))
        // A ring's heart rate leaves the oximeter's blood oxygen alone.
        val withHeart = samples + sample(ring, Metric.HEART_RATE, t, 60.0)
        assertEquals(listOf(97.0), Combine.wornFirst(withHeart, devices, DeviceChoices()).filter { it.deviceId == "ox" }.map { it.value })
    }

    @Test
    fun `through ingest, the day's heart rate and blood oxygen come from the ring`() = runBlocking {
        val s = services()
        val id = s.admin()
        val ringInfo = DeviceInfo(DeviceKind.COLMI_RING, "AA:00", "Colmi R02")
        val ox = DeviceInfo(DeviceKind.PULSE_OXIMETER, "BB:00", "Pulse oximeter")
        val ringSamples = (0 until 24).flatMap { q ->
            val t = at(today, 9) + q * 15 * 60_000L
            listOf(Sample(Metric.HEART_RATE, t, value = 60.0), Sample(Metric.SPO2, t, value = 97.0))
        }
        s.ingest.ingest(id, IngestBatch(ringInfo, ringSamples))
        s.ingest.ingest(id, IngestBatch(ox, listOf(Sample(Metric.HEART_RATE, at(today, 11), value = 110.0), Sample(Metric.SPO2, at(today, 11), value = 90.0))))
        val day = s.days.summary(id, today.toString())
        assertEquals(60.0, day.avgHeartRate!!, 1e-9)
        assertEquals(60.0, day.maxHeartRate!!, 1e-9)
        assertEquals(97.0, day.spo2!!, 1e-9)
        assertNull(day.combined.firstOrNull { it.metric == Metric.HEART_RATE })
        // The oximeter's own readings are still there to see.
        assertEquals(listOf(90.0), s.records.samples(id, at(today, 0), at(today, 23), listOf(Metric.SPO2)).filter { it.deviceName == "Pulse oximeter" }.map { it.value })
    }
}
