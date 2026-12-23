package com.health.app.devices.fitness

import com.health.api.Metric
import com.health.api.WorkoutType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FitnessProtocolTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun cscCountersAreRead() {
        // Wheel and crank: 0x03; wheel revs 1000, time 2048; crank revs 300, time 1024.
        val r = FitnessProtocol.csc(bytes(0x03, 0xE8, 0x03, 0, 0, 0x00, 0x08, 0x2C, 0x01, 0x00, 0x04))
        assertEquals(1000L, r.wheelRevs)
        assertEquals(2048, r.wheelTime)
        assertEquals(300, r.crankRevs)
        assertEquals(1024, r.crankTime)
    }

    @Test
    fun cscMathRollsOver() {
        assertEquals(5L, CscMath.wheelDelta(0xFFFFFFFEL, 3L))
        assertEquals(10, CscMath.delta16(0xFFFA, 4))
        // 2 revolutions of a 2105 mm wheel in half a second: 8.42 m/s.
        assertEquals(8.42, CscMath.speed(2, 512, 2105)!!, 1e-9)
        assertEquals(90.0, CscMath.cadence(3, 2048)!!, 1e-9)
        assertNull(CscMath.speed(0, 0, 2105))
    }

    @Test
    fun rscReadsSpeedCadenceAndDistance() {
        // Flags: total distance + running (0x06). Speed 3.0 m/s (768/256), cadence 170, distance 1234.5 m.
        val r = FitnessProtocol.rsc(bytes(0x06, 0x00, 0x03, 170, 0x39, 0x30, 0, 0))
        assertEquals(3.0, r.speedMs!!, 1e-9)
        assertEquals(170.0, r.cadence!!, 1e-9)
        assertEquals(1234.5, r.distanceM!!, 1e-9)
        assertEquals(true, r.running)
    }

    @Test
    fun anIndoorBikeGivesSpeedCadencePowerAndDistance() {
        // Flags 0x0054: cadence, total distance, power (speed present as bit 0 is clear).
        val r = FitnessProtocol.indoorBike(bytes(0x54, 0x00, 0xD0, 0x07, 0xB4, 0x00, 0x10, 0x27, 0x00, 0x96, 0x00))
        assertEquals(20.0 / 3.6, r.speedMs!!, 1e-9) // 2000 = 20.00 km/h
        assertEquals(90.0, r.cadence!!, 1e-9) // 180 half-rpm
        assertEquals(10000.0, r.distanceM!!, 1e-9)
        assertEquals(150.0, r.powerW!!, 1e-9)
        assertEquals(WorkoutType.CYCLE, r.machine)
    }

    @Test
    fun aSlowTreadmillIsAWalkAndATruncatedOneIsNothing() {
        val walk = FitnessProtocol.treadmill(bytes(0x04, 0x00, 0x2C, 0x01, 0xF4, 0x01, 0x00)) // 3.00 km/h, 500 m
        assertEquals(WorkoutType.WALK, walk.machine)
        assertEquals(500.0, walk.distanceM!!, 1e-9)
        assertNull(FitnessProtocol.decode(FitnessProtocol.TREADMILL_DATA, bytes(0x04, 0x00, 0x2C)))
    }

    @Test
    fun aRowerGivesStrokesPaceAndPower() {
        // Flags 0x0024: total distance, power; stroke rate 48 half-strokes (24/min), count 100.
        val r = FitnessProtocol.rower(bytes(0x24, 0x00, 48, 100, 0, 0xE8, 0x03, 0, 0xC8, 0x00))
        assertEquals(24.0, r.cadence!!, 1e-9)
        assertEquals(1000.0, r.distanceM!!, 1e-9)
        assertEquals(200.0, r.powerW!!, 1e-9)
    }

    @Test
    fun aRideIsAddedUpFromTheWheel() {
        var s = FitnessSession.start(0, WorkoutType.CYCLE)
        val samples = mutableListOf<com.health.api.Sample>()
        // 4 revolutions a second for 2 minutes and a bit.
        for (second in 0..125) {
            val (next, out) = FitnessSession.add(s, FitnessReading(wheelRevs = second * 4L, wheelTime = (second * 1024) and 0xFFFF), second * 1000L)
            s = next
            samples += out
        }
        assertEquals(125 * 4 * 2.105, s.distanceM, 1e-6)
        assertEquals(4 * 2.105, s.speedMs!!, 1e-9)
        assertTrue(samples.isNotEmpty() && samples.all { it.metric == Metric.DISTANCE })
        val w = FitnessSession.workout(s, 126_000)
        assertNotNull(w)
        assertEquals(WorkoutType.CYCLE, w!!.type)
        assertEquals(1052.5, w.distanceM!!, 1e-6)
        assertEquals("30.3 km/h", FitnessText.speed(s.speedMs!!, imperial = false))
    }

    @Test
    fun aDevicesOwnTotalsCountOnlyWhatTheyAdd() {
        var s = FitnessSession.start(0, WorkoutType.RUN)
        listOf(100.0, 110.0, 120.0, 5.0, 15.0).forEachIndexed { i, d ->
            s = FitnessSession.add(s, FitnessReading(speedMs = 3.0, cadence = 170.0, distanceM = d), i * 1000L).first
        }
        // 10 + 10, a reset (nothing), then 10.
        assertEquals(30.0, s.distanceM, 1e-9)
        assertEquals(170.0 * 4 / 60, s.steps, 1e-9)
        assertEquals("5:33 /km", FitnessText.pace(3.0, imperial = false))
        assertNull(FitnessSession.workout(FitnessSession.start(0, WorkoutType.RUN), 30_000))
    }
}
