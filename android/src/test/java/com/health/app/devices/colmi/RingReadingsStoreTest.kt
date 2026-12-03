package com.health.app.devices.colmi

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the app found out about the paired ring is kept on the phone, so it isn't asked again. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RingReadingsStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `whether the ring keeps skin temperature is remembered across restarts, and forgotten with the ring`() {
        val refused = RingReadingsState(address = "C4:7A:12:9E:33:01", autoMeasure = RingReadingsState.AUTO_MEASURE)
            .probedTemperature("COLMI R02_C301", TemperatureProbe(refused = true), 1_000L)
        RingReadingsStore(context).set(refused)

        val reopened = RingReadingsStore(context).state.value
        assertEquals(false, reopened.temperature)
        assertFalse(reopened.asksTemperature("C4:7A:12:9E:33:01", "COLMI R02_C301"))
        assertFalse(reopened.readings.getValue(RingReading.SKIN_TEMPERATURE).offered)

        val probing = RingReadingsState(address = "A").probedTemperature("R02_9E33", TemperatureProbe(reply = Answer.SILENT), 5_000L)
        RingReadingsStore(context).set(probing)
        RingReadingsStore(context).state.value.let {
            assertNull(it.temperature)
            assertEquals(1, it.temperatureMisses)
            assertEquals(5_000L, it.temperatureMissedSince)
        }

        RingReadingsStore(context).clear()
        assertNull(RingReadingsStore(context).state.value.temperature)
        assertNull(RingReadingsStore(context).state.value.address)
    }
}
