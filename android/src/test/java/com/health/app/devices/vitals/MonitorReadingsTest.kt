package com.health.app.devices.vitals

import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.GlucoseContext
import com.health.api.Metric
import com.health.api.Units
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId

/** Readings becoming what the server is sent, and a device's memory sent again not kept twice. */
class MonitorReadingsTest {
    private val zone = ZoneId.of("America/New_York")
    private val now = LocalDateTime.of(2026, 11, 12, 9, 0).atZone(zone).toInstant().toEpochMilli()
    private val morning = LocalDateTime.of(2026, 11, 12, 7, 30)
    private val dir: File = Files.createTempDirectory("monitors").toFile()
    private val cuff = DeviceInfo(DeviceKind.BP_MONITOR, "00:5F:BF:11:22:33", "Omron M7", battery = 70)

    private fun bp(sys: Int, time: LocalDateTime? = morning, irregular: Boolean = false) = MonitorMapping.bloodPressure(
        VitalsProtocol.BpReading(sys, 80, null, 64, time, 1, VitalsProtocol.BpStatus(irregularPulse = irregular)), zone, now,
    )

    @Test
    fun `a blood pressure reading becomes the cuff's, with its irregular pulse`() {
        val r = bp(142, irregular = true)
        val batch = MonitorMapping.batch(cuff, listOf(r))
        val sent = batch.bloodPressure.single()
        assertEquals(morning.atZone(zone).toInstant().toEpochMilli(), sent.at)
        assertEquals(142, sent.systolic)
        assertEquals(64, sent.pulse)
        assertEquals(true, sent.irregularPulse)
        assertEquals(cuff, batch.device)
        assertTrue(batch.samples.isEmpty())
        assertEquals("142/80 mmHg, pulse 64", MonitorText.value(r, Units.METRIC))
    }

    @Test
    fun `a glucose reading with its context, and what isn't the person's glucose left out`() {
        val record = VitalsProtocol.GlucoseRecord(7, morning, 98 / VitalsProtocol.MG_PER_MMOL, type = 1, location = 1)
        val context = VitalsProtocol.GlucoseContextInfo(7, GlucoseContext.FASTING, carbsGrams = 30.0)
        val r = MonitorMapping.glucose(record, context, zone, now)!!
        assertEquals(5.44, r.glucose!!.mmolL, 1e-9)
        assertEquals(GlucoseContext.FASTING, r.glucose!!.context)
        assertEquals("30 g carbs", r.glucose!!.note)
        assertEquals("98 mg/dL", MonitorText.value(r, Units.METRIC, glucoseMgDl = true))
        assertNull(MonitorMapping.glucose(record.copy(type = 0x0A), null, zone, now)) // control solution
        assertNull(MonitorMapping.glucose(record.copy(status = 0x04), null, zone, now)) // too little blood
        assertNull(MonitorMapping.glucose(record.copy(mmolL = null), null, zone, now))
        val high = MonitorMapping.glucose(record.copy(mmolL = 33.3, status = 0x20), null, zone, now)!!
        assertEquals("higher than the meter can read", high.glucose!!.note)
    }

    @Test
    fun `a weighing with body composition, a thermometer's reading, and an oximeter's, as samples`() {
        val weighing = MonitorMapping.weighing(
            VitalsProtocol.WeightReading(70.2, morning, 1, null, null),
            VitalsProtocol.BodyComposition(24.5, morning, 1, muscleKg = 50.1, waterKg = 38.6),
            zone, now,
        )!!
        assertEquals(
            mapOf(Metric.WEIGHT to 70.2, Metric.BODY_FAT to 24.5, Metric.MUSCLE_MASS to 50.1, Metric.BODY_WATER to 55.0),
            weighing.samples.associate { it.metric to it.value },
        )
        assertEquals("154.8 lb, body fat 24.5%", MonitorText.value(weighing, Units.IMPERIAL))
        val temperature = MonitorMapping.temperature(VitalsProtocol.TemperatureReading(37.94, morning, VitalsProtocol.Site.MOUTH), zone, now)
        assertEquals(Metric.BODY_TEMPERATURE, temperature.samples.single().metric)
        assertEquals(37.94, temperature.samples.single().value, 1e-9)
        assertEquals("100.3 °F", MonitorText.value(temperature, Units.IMPERIAL))
        val oximeter = MonitorMapping.oximeter(VitalsProtocol.PlxReading(96.0, 71.0, null), zone, now)
        assertEquals(listOf(Metric.SPO2 to 96.0, Metric.HEART_RATE to 71.0), oximeter.samples.map { it.metric to it.value })
        assertEquals(now, oximeter.at) // no time of its own: when it arrived
        assertTrue(oximeter.untimed)
        val batch = MonitorMapping.batch(DeviceInfo(DeviceKind.SCALE, "s", "Scale"), listOf(weighing))
        assertEquals(4, batch.samples.size)
    }

    @Test
    fun `weighings and body compositions sent apart are paired by time, and a composition alone carries its own weight`() {
        val other = morning.plusHours(1)
        val list = MonitorMapping.weighings(
            listOf(VitalsProtocol.WeightReading(70.2, morning, null, null, null), VitalsProtocol.WeightReading(70.0, other, null, null, null)),
            listOf(VitalsProtocol.BodyComposition(25.0, other.plusSeconds(20), null), VitalsProtocol.BodyComposition(24.0, morning.plusDays(1), null, weightKg = 69.9)),
            zone, now,
        )
        assertEquals(3, list.size)
        assertNull(list[0].samples.firstOrNull { it.metric == Metric.BODY_FAT })
        assertEquals(25.0, list[1].samples.single { it.metric == Metric.BODY_FAT }.value, 1e-9)
        assertEquals(69.9, list[2].samples.single { it.metric == Metric.WEIGHT }.value, 1e-9)
    }

    @Test
    fun `a device's memory sent again isn't kept twice, and what's sent is let go`() {
        val store = MonitorReadings(File(dir, "a.json"))
        assertEquals(2, store.add(cuff, listOf(bp(120), bp(130, morning.plusMinutes(1))), now).size)
        // The cuff sends its whole memory again, with one new reading.
        val again = store.add(cuff, listOf(bp(120), bp(130, morning.plusMinutes(1)), bp(125, morning.plusMinutes(30))), now + 60_000)
        assertEquals(listOf(125), again.map { it.bloodPressure!!.systolic })
        val waiting = store.waiting(null)
        assertEquals(listOf(1L, 2L, 3L), waiting.map { it.seq })
        assertTrue(waiting.all { it.address == cuff.identifier })
        // Sent up to 2: those are let go; it all survives the app closing.
        assertEquals(listOf(3L), store.waiting(2).map { it.seq })
        val reopened = MonitorReadings(File(dir, "a.json"))
        assertEquals(listOf(3L), reopened.waiting(2).map { it.seq })
        assertEquals(cuff, reopened.device(cuff.identifier))
        assertTrue(reopened.add(cuff, listOf(bp(120)), now + 120_000).isEmpty())
    }

    @Test
    fun `a reading without a time is the same one again only within half a day`() {
        val store = MonitorReadings(File(dir, "b.json"))
        val untimed = { at: Long -> MonitorMapping.bloodPressure(VitalsProtocol.BpReading(118, 76, null, 60, null, null, null), zone, at) }
        assertEquals(1, store.add(cuff, listOf(untimed(now)), now).size)
        assertTrue(store.add(cuff, listOf(untimed(now + 60_000)), now + 60_000).isEmpty())
        assertEquals(1, store.add(cuff, listOf(untimed(now + 13 * 3_600_000L)), now + 13 * 3_600_000L).size)
    }

    @Test
    fun `devices are kept apart, and forgetting one lets it send its memory again`() {
        val store = MonitorReadings(File(dir, "c.json"))
        val other = cuff.copy(identifier = "AA:BB:CC:DD:EE:FF", name = "A&D UA-651")
        store.add(cuff, listOf(bp(120)), now)
        assertEquals(1, store.add(other, listOf(bp(120)), now).size)
        store.forget(cuff.identifier)
        assertEquals(1, store.add(cuff, listOf(bp(120)), now).size)
        assertEquals(3, store.waiting(null).size)
        store.clear()
        assertTrue(store.waiting(null).isEmpty())
    }
}
