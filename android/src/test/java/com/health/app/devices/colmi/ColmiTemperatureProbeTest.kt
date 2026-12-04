package com.health.app.devices.colmi

import com.health.api.ApiJson
import com.health.api.Metric
import com.health.app.devices.ble.BleException
import com.health.app.devices.ble.Notification
import com.health.app.sync.PairedRing
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.random.Random

/**
 * Finding out whether a ring keeps skin temperature, by asking it (as the QRing app shows, some
 * R02s do), with pretend rings: one that keeps it, one that refuses, one that never answers.
 */
class ColmiTemperatureProbeTest {
    private val zone: ZoneId = ZoneOffset.UTC
    private val today: LocalDate = LocalDate.of(2026, 12, 3)
    private val now: Long = today.atTime(14, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    private val day = 24 * 3_600_000L
    private val r02 = PairedRing("C4:7A:12:9E:33:01", "COLMI R02_C301", firmware = "RT12COL_1.00.00_260520")

    /** How a pretend ring takes being asked about skin temperature. */
    enum class Temperature { KEEPS, KEEPS_BY_DAY, REFUSES, SILENT, DROPS }

    /**
     * A ring that answers the clock, battery, settings, heart rate (a few readings each day),
     * activity, sleep, stress, HRV and blood oxygen (none kept), and skin temperature as [temperature] says.
     */
    private class FakeRing(private val temperature: Temperature, private val saysTemperature: Int = 0) : RingLink {
        private val channel = Channel<Notification>(Channel.UNLIMITED)
        override val notifications: ReceiveChannel<Notification> get() = channel
        val writes = ArrayList<ByteArray>()

        override fun hasService(service: UUID) = true

        override suspend fun enableNotifications(service: UUID, characteristic: UUID) = Unit

        override suspend fun read(service: UUID, characteristic: UUID): ByteArray? = "RT12COL_1.00.00_260520".toByteArray()

        fun asked(command: Int): Boolean = writes.any { (it[0].toInt() and 0xFF) == command && it.size == ColmiProtocol.PACKET_SIZE }

        fun askedBigData(type: Int): Boolean = writes.any { (it[0].toInt() and 0xFF) == ColmiProtocol.CMD_BIG_DATA && it[1].toInt() == type }

        private fun reply(command: Int, vararg data: Int) {
            channel.trySend(Notification(ColmiProtocol.NOTIFY, ColmiProtocol.packet(command, ByteArray(data.size) { data[it].toByte() })))
        }

        private fun bigData(type: Int, body: List<Int>) {
            val bytes = (listOf(0xBC, type, body.size and 0xFF, body.size shr 8, 0, 0) + body).map { it.toByte() }.toByteArray()
            // In pieces, as a ring sends a long reply.
            bytes.toList().chunked(20).forEach { channel.trySend(Notification(ColmiProtocol.BIG_NOTIFY, it.toByteArray())) }
        }

        override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray) {
            writes += value
            val command = value[0].toInt() and 0xFF
            if (characteristic == ColmiProtocol.BIG_WRITE) {
                when (value[1].toInt()) {
                    ColmiProtocol.BIG_DATA_TEMPERATURE -> when (temperature) {
                        // Yesterday's last half hour and three of today's (tenths above 20 °C).
                        Temperature.KEEPS -> bigData(
                            0x25,
                            listOf(1, 0x1E) + List(48) { if (it == 47) 142 else 0 } +
                                listOf(0, 0x1E) + List(48) { mapOf(2 to 150, 3 to 152, 20 to 161)[it] ?: 0 },
                        )
                        // As an R02 does once it holds more than one day: yesterday, then today, each a reply of its own.
                        Temperature.KEEPS_BY_DAY -> {
                            bigData(0x25, listOf(1, 0x1E) + List(48) { if (it == 47) 142 else 0 })
                            bigData(0x25, listOf(0, 0x1E) + List(48) { mapOf(2 to 150, 3 to 152, 20 to 161)[it] ?: 0 })
                        }
                        Temperature.DROPS -> throw BleException("The ring disconnected")
                        else -> Unit
                    }
                    else -> bigData(value[1].toInt(), emptyList())
                }
                return
            }
            when (command) {
                ColmiProtocol.CMD_SET_TIME -> reply(command, saysTemperature)
                ColmiProtocol.CMD_BATTERY -> reply(command, 81, 0)
                ColmiProtocol.CMD_TEMPERATURE_SETTINGS -> when (temperature) {
                    Temperature.REFUSES -> reply(command or ColmiProtocol.ERROR_FLAG)
                    Temperature.SILENT -> Unit
                    else -> reply(command, 3, 2, 1)
                }
                ColmiProtocol.CMD_HEART_RATE_SETTINGS, ColmiProtocol.CMD_SPO2_SETTINGS,
                ColmiProtocol.CMD_STRESS_SETTINGS, ColmiProtocol.CMD_HRV_SETTINGS,
                -> reply(command, 2, 1)
                ColmiProtocol.CMD_HEART_RATE_LOG -> {
                    reply(command, 0, 2, 5)
                    reply(command, 1, 0, 0, 0, 0, 60, 61, 62, 63, 64, 65, 66, 67, 68)
                }
                ColmiProtocol.CMD_STEPS, ColmiProtocol.CMD_STRESS_LOG, ColmiProtocol.CMD_HRV_LOG -> reply(command, 0xFF)
            }
        }
    }

    private suspend fun sync(ring: FakeRing, known: RingReadingsState = RingReadingsState(), since: Long? = null, at: Long = now, paired: PairedRing = r02) =
        ColmiSync(paired, known, since, zone, at).run(ColmiRing(ring))

    private fun RingSyncResult.of(metric: Metric) = samples.filter { it.metric == metric }

    @Test
    fun `a ring that keeps skin temperature is asked, and remembered as keeping it`() = runTest {
        val ring = FakeRing(Temperature.KEEPS)
        val result = sync(ring)
        assertTrue("turned on", ring.writes.any { it.toList() == ColmiProtocol.writeTemperatureSettings(true).toList() })
        assertTrue(ring.askedBigData(ColmiProtocol.BIG_DATA_TEMPERATURE))
        assertEquals(listOf(34.2, 35.0, 35.2, 36.1), result.of(Metric.SKIN_TEMPERATURE).map { it.value })
        assertEquals(true, result.readings.temperature)
        assertTrue(result.readings.readings[RingReading.SKIN_TEMPERATURE]!!.offered)
        assertEquals(RingReadingsState.AUTO_MEASURE, result.readings.autoMeasure)
        assertTrue(result.problems.isEmpty())
        assertFalse(result.readFailed)

        // A later day with none to give doesn't undo it.
        val later = sync(FakeRing(Temperature.SILENT), result.readings, since = now, at = now + 3 * day)
        assertEquals(true, later.readings.temperature)
    }

    @Test
    fun `a ring that sends each day as its own reply gives today too, not only yesterday`() = runTest {
        val result = sync(FakeRing(Temperature.KEEPS_BY_DAY))
        assertEquals(listOf(34.2, 35.0, 35.2, 36.1), result.of(Metric.SKIN_TEMPERATURE).map { it.value })
        assertEquals(true, result.readings.temperature)
        assertTrue(result.problems.isEmpty())
    }

    @Test
    fun `a ring that refuses is remembered, and not asked again`() = runTest {
        val ring = FakeRing(Temperature.REFUSES)
        val result = sync(ring)
        assertTrue(ring.asked(ColmiProtocol.CMD_TEMPERATURE_SETTINGS))
        assertFalse(ring.askedBigData(ColmiProtocol.BIG_DATA_TEMPERATURE))
        assertEquals(false, result.readings.temperature)
        assertFalse(result.readings.readings[RingReading.SKIN_TEMPERATURE]!!.offered)
        assertTrue(result.of(Metric.SKIN_TEMPERATURE).isEmpty())

        val next = FakeRing(Temperature.KEEPS)
        val again = sync(next, result.readings, since = now, at = now + 3_600_000)
        assertFalse(next.askedBigData(ColmiProtocol.BIG_DATA_TEMPERATURE))
        assertFalse(next.asked(ColmiProtocol.CMD_TEMPERATURE_SETTINGS))
        assertEquals(false, again.readings.temperature)
        assertFalse(again.readings.readings[RingReading.SKIN_TEMPERATURE]!!.offered)
        // Even after the app turns on more measurements.
        val more = FakeRing(Temperature.KEEPS)
        sync(more, again.readings.copy(autoMeasure = 0), since = now, at = now + 7_200_000)
        assertFalse(more.asked(ColmiProtocol.CMD_TEMPERATURE_SETTINGS))
    }

    @Test
    fun `a ring that never answers is taken not to keep it after several syncs over two days`() = runTest {
        var state = RingReadingsState()
        val times = listOf(now, now + 3_600_000, now + day, now + 2 * day + 60_000)
        val found = times.mapIndexed { i, at ->
            val ring = FakeRing(Temperature.SILENT)
            state = sync(ring, state, since = if (i == 0) null else times[i - 1], at = at).readings
            assertTrue(ring.askedBigData(ColmiProtocol.BIG_DATA_TEMPERATURE))
            state.temperature
        }
        // Three syncs in an hour and a day aren't enough; the fourth, two days on, is.
        assertEquals(listOf(null, null, null, false), found)
        assertFalse(state.readings[RingReading.SKIN_TEMPERATURE]!!.offered)
        val after = FakeRing(Temperature.SILENT)
        sync(after, state, since = times.last(), at = times.last() + 3_600_000)
        assertFalse(after.askedBigData(ColmiProtocol.BIG_DATA_TEMPERATURE))
    }

    @Test
    fun `other readings come in the same whatever the ring does about temperature`() = runTest {
        val results = Temperature.entries.associateWith { sync(FakeRing(it)) }
        val heart = results.getValue(Temperature.KEEPS).of(Metric.HEART_RATE)
        // Nine readings a day, seven days.
        assertEquals(63, heart.size)
        results.forEach { (how, result) ->
            assertEquals("heart rate with $how", heart, result.of(Metric.HEART_RATE))
            assertEquals("firmware with $how", "RT12COL_1.00.00_260520", result.firmware)
            assertEquals(81, result.battery)
            assertEquals(Answer.COMPLETE, result.readings.readings[RingReading.STRESS]!!.answer)
            assertEquals(Answer.COMPLETE, result.readings.readings[RingReading.HRV]!!.answer)
            assertEquals(Answer.COMPLETE, result.readings.readings[RingReading.SPO2]!!.answer)
            // A connection lost is a reading missed: the next sync starts from the same day.
            assertEquals("cursor with $how", how == Temperature.DROPS, result.readFailed)
        }
        assertTrue(results.getValue(Temperature.SILENT).problems.isEmpty())
        assertTrue(results.getValue(Temperature.REFUSES).problems.isEmpty())
    }

    @Test
    fun `a connection lost while asking tells nothing about the ring`() = runTest {
        val result = sync(FakeRing(Temperature.DROPS))
        assertEquals(listOf("skin temperature"), result.problems)
        assertEquals(63, result.of(Metric.HEART_RATE).size)
        assertNull(result.readings.temperature)
        assertEquals(0, result.readings.temperatureMisses)
        assertTrue(result.readings.readings[RingReading.SKIN_TEMPERATURE]!!.offered)
    }

    @Test
    fun `a ring that says it keeps temperature is believed before its first reading`() = runTest {
        val result = sync(FakeRing(Temperature.SILENT, saysTemperature = 1))
        assertEquals(true, result.readings.temperature)
        assertTrue(result.readings.readings[RingReading.SKIN_TEMPERATURE]!!.offered)
    }

    @Test
    fun `rings known to keep it stay so, whatever they answer`() = runTest {
        val r09 = r02.copy(name = "R09_1A2B")
        val result = sync(FakeRing(Temperature.REFUSES), paired = r09)
        assertEquals(true, result.readings.temperature)
        val silent = FakeRing(Temperature.SILENT)
        sync(silent, result.readings, since = now, at = now + 3 * day, paired = r09)
        assertTrue(silent.askedBigData(ColmiProtocol.BIG_DATA_TEMPERATURE))
    }

    @Test
    fun `what's found out belongs to one ring`() {
        val known = RingReadingsState(address = r02.address, temperature = false)
        assertFalse(known.asksTemperature(r02.address, r02.name))
        assertTrue(known.asksTemperature("AA:BB:CC:DD:EE:FF", "R02_9E33"))
        val other = known.after("AA:BB:CC:DD:EE:FF", emptyList(), emptyList(), emptyMap(), RingReading.entries.toSet(), now)
        assertNull(other.temperature)
    }

    @Test
    fun `the probe's state is kept, and a state saved before it still reads`() {
        val state = RingReadingsState(address = "A", autoMeasure = 3, temperature = null, temperatureMisses = 2, temperatureMissedSince = now)
        val json = ApiJson.encodeToString(RingReadingsState.serializer(), state)
        assertEquals(state, ApiJson.decodeFromString(RingReadingsState.serializer(), json))
        val old = ApiJson.decodeFromString(RingReadingsState.serializer(), """{"address":"A","autoMeasure":2,"readings":{"SKIN_TEMPERATURE":{"offered":false}}}""")
        assertNull(old.temperature)
        assertTrue(old.needsAutoMeasure("A"))
        assertTrue(old.asksTemperature("A", "COLMI R02_C301"))
    }

    @Test
    fun `the clock's reply says whether the ring keeps temperature`() {
        assertEquals(true, ColmiProtocol.saysItKeepsTemperature(ColmiProtocol.packet(1, byteArrayOf(1, 0, 0, 0x06))))
        assertEquals(false, ColmiProtocol.saysItKeepsTemperature(ColmiProtocol.packet(1, byteArrayOf(0, 0, 0, 0x06))))
        assertNull(ColmiProtocol.saysItKeepsTemperature(ColmiProtocol.packet(3, byteArrayOf(1))))
        assertNull(ColmiProtocol.saysItKeepsTemperature(byteArrayOf(1)))
    }

    @Test
    fun `a temperature reply of any length or content never breaks the sync`() {
        val random = Random(7)
        repeat(2_000) {
            val size = random.nextInt(0, 160)
            val bytes = random.nextBytes(size)
            if (size > 1) {
                bytes[0] = 0xBC.toByte()
                bytes[1] = ColmiProtocol.BIG_DATA_TEMPERATURE.toByte()
            }
            val readings = ColmiTemperature.parse(bytes, today)
            // Whatever it holds, only a finger's temperatures become samples.
            ColmiMapping.skinTemperature(readings, zone, now).forEach { assertTrue(it.value in 25.0..42.0) }
        }
    }
}
