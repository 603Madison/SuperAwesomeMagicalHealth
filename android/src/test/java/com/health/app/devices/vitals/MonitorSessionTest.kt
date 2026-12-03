package com.health.app.devices.vitals

import com.health.api.GlucoseContext
import com.health.api.Metric
import com.health.app.devices.ble.BleException
import com.health.app.devices.ble.GattLink
import com.health.app.devices.ble.Notification
import com.health.app.devices.vitals.VitalsProtocol as P
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * A visit to each kind of device, against a fake one that answers as the profiles say: records
 * asked for through the Record Access Control Point, a meter whose numbering started again, a
 * shared scale's consent, and a monitor sending its memory as soon as someone listens.
 */
class MonitorSessionTest {
    private val zone = ZoneId.of("Europe/London")
    private val now = LocalDateTime.of(2026, 11, 12, 9, 0).atZone(zone).toInstant().toEpochMilli()

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** A device with [services] (each with its characteristics), answering what's written to it with [answer]. */
    private class FakeGatt(
        val services: Map<UUID, Set<UUID>>,
        val writable: Set<UUID> = emptySet(),
        val reads: Map<UUID, ByteArray> = emptyMap(),
        val onListen: FakeGatt.(UUID) -> Unit = {},
        val answer: FakeGatt.(UUID, ByteArray) -> Unit = { _, _ -> },
    ) : GattLink {
        override val notifications = Channel<Notification>(Channel.UNLIMITED)
        val writes = mutableListOf<Pair<UUID, ByteArray>>()
        val listening = mutableListOf<UUID>()

        fun send(characteristic: UUID, value: ByteArray) {
            notifications.trySend(Notification(characteristic, value))
        }

        override fun hasService(service: UUID) = service in services
        override fun has(service: UUID, characteristic: UUID) = services[service]?.contains(characteristic) == true
        override fun writable(service: UUID, characteristic: UUID) = has(service, characteristic) && characteristic in writable

        override suspend fun listen(service: UUID, characteristic: UUID) {
            if (!has(service, characteristic)) throw BleException("no such characteristic")
            listening += characteristic
            onListen(characteristic)
        }

        override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray) {
            writes += characteristic to value
            answer(characteristic, value)
        }

        override suspend fun read(service: UUID, characteristic: UUID): ByteArray? = reads[characteristic]
    }

    private fun session(gatt: GattLink, monitor: PairedMonitor) = MonitorSession(gatt, monitor, { zone }, { now })

    /** A glucose record [seq] at 07:05 on the 12th, in kg/L ([mgdl]), from a finger; with [context], one follows. */
    private fun glucose(seq: Int, mgdl: Int, context: Boolean = false, type: Int = 0x11) = bytes(
        if (context) 0x12 else 0x02, seq and 0xFF, seq shr 8, 0xEA, 0x07, 0x0B, 0x0C, 0x07, seq % 60, 0x00,
        mgdl and 0xFF, 0xB0 or ((mgdl shr 8) and 0x0F), type,
    )

    private fun racp(code: Int) = bytes(0x06, 0x00, 0x01, code)

    private val meterServices = mapOf(
        P.GLUCOSE_SERVICE to setOf(P.GLUCOSE_MEASUREMENT, P.GLUCOSE_CONTEXT, P.RACP),
        P.BATTERY_SERVICE to setOf(P.BATTERY_LEVEL),
    )

    @Test
    fun `a meter is asked for the records after the last one sent, with their context, and a control test is left out`() = runTest {
        val gatt = FakeGatt(meterServices, reads = mapOf(P.BATTERY_LEVEL to bytes(80))) { characteristic, value ->
            if (characteristic != P.RACP) return@FakeGatt
            assertArrayEquals(bytes(0x01, 0x03, 0x01, 0x2A, 0x00), value)
            send(P.GLUCOSE_MEASUREMENT, glucose(42, 98))
            send(P.GLUCOSE_MEASUREMENT, glucose(43, 154, context = true))
            send(P.GLUCOSE_CONTEXT, bytes(0x03, 43, 0x00, 0x02, 0x2D, 0xD0, 0x02)) // 45 g carbs, after a meal
            send(P.GLUCOSE_MEASUREMENT, glucose(44, 110, type = 0x1A)) // control solution
            send(P.RACP, racp(0x01))
        }
        val fetched = session(gatt, PairedMonitor(MonitorKind.GLUCOSE, "AA", "Contour", lastSequence = 41)).fetch()
        assertEquals(80, fetched.battery)
        assertEquals(44, fetched.lastSequence)
        // 98 and 154 mg/dL, in mmol/L to two decimal places (so either unit reads back as sent).
        assertEquals(listOf(5.44, 8.55), fetched.readings.map { it.glucose!!.mmolL })
        val after = fetched.readings[1].glucose!!
        assertEquals(GlucoseContext.AFTER_MEAL, after.context)
        assertEquals("45 g carbs", after.note)
        assertEquals(GlucoseContext.OTHER, fetched.readings[0].glucose!!.context)
        assertEquals(listOf(P.GLUCOSE_MEASUREMENT, P.GLUCOSE_CONTEXT, P.RACP), gatt.listening)
    }

    @Test
    fun `a meter whose numbering started again (new batteries, a reset) sends everything once more`() = runTest {
        val gatt = FakeGatt(meterServices) { characteristic, value ->
            if (characteristic != P.RACP) return@FakeGatt
            when {
                // After 120: nothing.
                value.contentEquals(P.reportRecords(120)) -> send(P.RACP, racp(0x06))
                // Its newest is number 3.
                value.contentEquals(P.REPORT_LAST) -> {
                    send(P.GLUCOSE_MEASUREMENT, glucose(3, 120))
                    send(P.RACP, racp(0x01))
                }
                value.contentEquals(P.reportRecords(null)) -> {
                    (1..3).forEach { send(P.GLUCOSE_MEASUREMENT, glucose(it, 100 + it)) }
                    send(P.RACP, racp(0x01))
                }
            }
        }
        val fetched = session(gatt, PairedMonitor(MonitorKind.GLUCOSE, "AA", "Meter", lastSequence = 120)).fetch()
        assertEquals(3, fetched.readings.size)
        assertEquals(3, fetched.lastSequence)
        assertEquals(listOf(P.reportRecords(120), P.REPORT_LAST, P.reportRecords(null)).map { it.toList() }, gatt.writes.map { it.second.toList() })
    }

    @Test
    fun `nothing new from a meter is nothing new`() = runTest {
        val gatt = FakeGatt(meterServices) { characteristic, value ->
            if (characteristic != P.RACP) return@FakeGatt
            if (value.contentEquals(P.REPORT_LAST)) send(P.GLUCOSE_MEASUREMENT, glucose(41, 99))
            send(P.RACP, racp(if (value.contentEquals(P.REPORT_LAST)) 0x01 else 0x06))
        }
        val fetched = session(gatt, PairedMonitor(MonitorKind.GLUCOSE, "AA", "Meter", lastSequence = 41)).fetch()
        assertTrue(fetched.readings.isEmpty())
        assertEquals(41, fetched.lastSequence)
    }

    @Test
    fun `a meter that only knows "all records" sends them all, and only the new ones are kept`() = runTest {
        val gatt = FakeGatt(meterServices) { characteristic, value ->
            if (characteristic != P.RACP) return@FakeGatt
            if (value.contentEquals(P.reportRecords(null))) {
                (40..43).forEach { send(P.GLUCOSE_MEASUREMENT, glucose(it, 100)) }
                send(P.RACP, racp(0x01))
            } else {
                send(P.RACP, racp(0x04)) // operator not supported
            }
        }
        val fetched = session(gatt, PairedMonitor(MonitorKind.GLUCOSE, "AA", "Meter", lastSequence = 41)).fetch()
        assertEquals(2, fetched.readings.size)
        assertEquals(43, fetched.lastSequence)
    }

    @Test
    fun `a blood pressure monitor sends its memory as soon as someone listens, and is told the time`() = runTest {
        val bp = { sys: Int, status: Int -> bytes(0x1E, sys, 0x00, 0x50, 0x00, 0x5D, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x08, sys % 60, 0x00, 0x40, 0x00, 0x01, status, 0x00) }
        val gatt = FakeGatt(
            mapOf(P.BP_SERVICE to setOf(P.BP_MEASUREMENT, P.INTERMEDIATE_CUFF), P.CURRENT_TIME_SERVICE to setOf(P.CURRENT_TIME)),
            writable = setOf(P.CURRENT_TIME),
            onListen = { c ->
                if (c == P.BP_MEASUREMENT) {
                    send(P.BP_MEASUREMENT, bp(0x78, 0x00))
                    send(P.BP_MEASUREMENT, bp(0x8C, 0x04)) // irregular pulse
                    send(P.BP_MEASUREMENT, bp(0x78, 0x00)) // the same again
                }
            },
        )
        val fetched = session(gatt, PairedMonitor(MonitorKind.BLOOD_PRESSURE, "BB", "Omron")).fetch()
        assertEquals(listOf(120, 140), fetched.readings.map { it.bloodPressure!!.systolic })
        assertEquals(listOf(false, true), fetched.readings.map { it.bloodPressure!!.irregularPulse })
        assertEquals(listOf("irregular pulse"), fetched.readings[1].notes)
        assertEquals(P.CURRENT_TIME, gatt.writes.single().first)
        assertArrayEquals(bytes(0xEA, 0x07, 0x0B, 0x0C, 0x09, 0x00, 0x00), gatt.writes.single().second.copyOfRange(0, 7))
    }

    @Test
    fun `a newer monitor with a control point is asked for everything it keeps`() = runTest {
        val gatt = FakeGatt(mapOf(P.BP_SERVICE to setOf(P.BP_MEASUREMENT, P.RACP))) { characteristic, value ->
            if (characteristic == P.RACP && value.contentEquals(P.reportRecords(null))) {
                send(P.BP_MEASUREMENT, bytes(0x02, 0x7D, 0x00, 0x52, 0x00, 0x5F, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x00, 0x00))
                send(P.RACP, racp(0x01))
            }
        }
        val fetched = session(gatt, PairedMonitor(MonitorKind.BLOOD_PRESSURE, "BB", "Cuff")).fetch()
        assertEquals(125, fetched.readings.single().bloodPressure!!.systolic)
        assertNull(fetched.readings.single().bloodPressure!!.irregularPulse)
    }

    private val scaleServices = mapOf(
        P.WEIGHT_SERVICE to setOf(P.WEIGHT_MEASUREMENT),
        P.BODY_COMPOSITION_SERVICE to setOf(P.BODY_COMPOSITION_MEASUREMENT),
        P.USER_DATA_SERVICE to setOf(P.USER_CONTROL_POINT),
    )

    @Test
    fun `a shared scale gives this person's weighings once they consent, with the body composition in two packets`() = runTest {
        val time = intArrayOf(0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x1E, 0x00)
        val gatt = FakeGatt(scaleServices) { characteristic, value ->
            if (characteristic != P.USER_CONTROL_POINT) return@FakeGatt
            assertArrayEquals(P.consent(2, 1234), value)
            send(P.USER_CONTROL_POINT, bytes(0x20, 0x02, 0x01))
            send(P.WEIGHT_MEASUREMENT, bytes(0x06, 0xD8, 0x36, *time, 0x02)) // person 2: 70.2 kg
            send(P.WEIGHT_MEASUREMENT, bytes(0x06, 0x30, 0x75, *time, 0x03)) // person 3
            send(P.BODY_COMPOSITION_MEASUREMENT, bytes(0x26, 0x11, 0xF5, 0x00, *time, 0x02, 0x24, 0x27, 0x28, 0x1E)) // fat, muscle, water; more to follow
            send(P.BODY_COMPOSITION_MEASUREMENT, bytes(0x00, 0x04, 0xFF, 0xFF, 0xD8, 0x36)) // its weight
        }
        val fetched = session(gatt, PairedMonitor(MonitorKind.SCALE, "CC", "Scale", userIndex = 2, consentCode = 1234)).fetch()
        val weighing = fetched.readings.single()
        val values = weighing.samples.associate { it.metric to it.value }
        assertEquals(70.2, values.getValue(Metric.WEIGHT), 1e-9)
        assertEquals(24.5, values.getValue(Metric.BODY_FAT), 1e-9)
        assertEquals(50.1, values.getValue(Metric.MUSCLE_MASS), 1e-9)
        assertEquals(55.0, values.getValue(Metric.BODY_WATER), 1e-9)
        assertEquals(LocalDateTime.of(2026, 11, 12, 7, 30).atZone(zone).toInstant().toEpochMilli(), weighing.at)
    }

    @Test
    fun `a scale that doesn't take the code says so`() = runTest {
        val gatt = FakeGatt(scaleServices) { characteristic, _ ->
            if (characteristic == P.USER_CONTROL_POINT) send(P.USER_CONTROL_POINT, bytes(0x20, 0x02, 0x05))
        }
        val error = failureOf { session(gatt, PairedMonitor(MonitorKind.SCALE, "CC", "Scale", userIndex = 2, consentCode = 1)).fetch() }
        assertTrue(error is BleException && error.message!!.contains("didn't take your code"))
    }

    @Test
    fun `registering on a shared scale gives this person's number`() = runTest {
        val gatt = FakeGatt(scaleServices) { characteristic, value ->
            if (characteristic == P.USER_CONTROL_POINT && value.contentEquals(P.registerUser(4321))) send(P.USER_CONTROL_POINT, bytes(0x20, 0x01, 0x01, 0x03))
        }
        assertEquals(3, session(gatt, PairedMonitor(MonitorKind.SCALE, "CC", "Scale")).registerUser(4321))
    }

    @Test
    fun `a thermometer's reading, and a pulse oximeter's memory and continuous readings`() = runTest {
        val thermometer = FakeGatt(
            mapOf(P.THERMOMETER_SERVICE to setOf(P.TEMPERATURE_MEASUREMENT, P.INTERMEDIATE_TEMPERATURE)),
            onListen = { c ->
                if (c == P.TEMPERATURE_MEASUREMENT) {
                    send(P.INTERMEDIATE_TEMPERATURE, bytes(0x00, 0x68, 0x01, 0x00, 0xFF)) // warming up: 36.0
                    send(P.TEMPERATURE_MEASUREMENT, bytes(0x04, 0x7B, 0x01, 0x00, 0xFF, 0x03)) // 37.9, ear
                }
            },
        )
        val temperature = session(thermometer, PairedMonitor(MonitorKind.THERMOMETER, "DD", "Thermometer")).fetch().readings.single()
        assertEquals(37.9, temperature.samples.single { it.metric == Metric.BODY_TEMPERATURE }.value, 1e-9)
        assertEquals(listOf("taken: ear"), temperature.notes)

        val oximeter = FakeGatt(
            mapOf(P.PLX_SERVICE to setOf(P.PLX_SPOT_CHECK, P.PLX_CONTINUOUS, P.RACP)),
            answer = { characteristic, value ->
                if (characteristic == P.RACP && value.contentEquals(P.reportRecords(null))) {
                    send(P.PLX_SPOT_CHECK, bytes(0x03, 0x61, 0x00, 0x40, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x06, 0x00, 0x00, 0x00, 0x02))
                    send(P.PLX_SPOT_CHECK, bytes(0x03, 0x60, 0x00, 0x42, 0x00, 0xEA, 0x07, 0x0B, 0x0C, 0x07, 0x00, 0x00, 0x00, 0x02))
                    send(P.RACP, racp(0x01))
                    repeat(10) { i -> send(P.PLX_CONTINUOUS, bytes(0x00, 0x60 + i % 2, 0x00, 0x48, 0x00)) }
                }
            },
        )
        val readings = session(oximeter, PairedMonitor(MonitorKind.PULSE_OXIMETER, "EE", "Oximeter")).fetch().readings
        assertEquals(3, readings.size)
        assertEquals(listOf(97.0, 96.0, 96.5), readings.map { r -> r.samples.single { it.metric == Metric.SPO2 }.value })
        assertEquals(listOf(64.0, 66.0, 72.0), readings.map { r -> r.samples.single { it.metric == Metric.HEART_RATE }.value })
    }

    @Test
    fun `a device without the profile isn't taken for one`() = runTest {
        val error = failureOf { session(FakeGatt(mapOf(P.BATTERY_SERVICE to setOf(P.BATTERY_LEVEL))), PairedMonitor(MonitorKind.THERMOMETER, "FF", "Not one")).fetch() }
        assertTrue(error is BleException)
    }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (e: BleException) {
            e
        }
}
