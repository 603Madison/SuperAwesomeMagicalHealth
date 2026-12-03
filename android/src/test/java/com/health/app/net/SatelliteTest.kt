package com.health.app.net

import android.app.Application
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Satellite links (T-Mobile's T-Satellite and the like): the app says it's made for them in its
 * manifest, as Android's guide asks; it tells a satellite, a bandwidth-constrained or a very slow
 * link apart from an ordinary one (low-data mode) and from none (offline); and in low-data mode
 * only the big things wait.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SatelliteTest {
    /** A network's capabilities as a test says them. */
    private class Caps(
        val transports: Set<Int> = setOf(NetworkCapabilities.TRANSPORT_CELLULAR),
        val capabilities: Set<Int> = setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_VALIDATED, NetworkClass.NOT_BANDWIDTH_CONSTRAINED),
        override val downKbps: Int = 20_000,
    ) : Capabilities {
        override fun hasTransport(transport: Int) = transport in transports
        override fun hasCapability(capability: Int) = capability in capabilities
    }

    private val ordinary = Caps()

    @Test
    fun `the manifest says the app is made for satellite data, with its own package name`() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA)
        assertEquals(app.packageName, info.metaData?.getString("android.telephony.PROPERTY_SATELLITE_DATA_OPTIMIZED"))
    }

    @Test
    fun `an ordinary link, none, and a captive portal`() {
        assertEquals(NetState.NORMAL, NetworkClass.classify(ordinary, 36))
        assertEquals(NetState.OFFLINE, NetworkClass.classify(null, 36))
        assertEquals(NetState.OFFLINE, NetworkClass.classify(Caps(capabilities = setOf(NetworkClass.NOT_BANDWIDTH_CONSTRAINED)), 36))
        assertEquals(NetState.OFFLINE, NetworkClass.classify(Caps(capabilities = ordinary.capabilities + NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL), 36))
        assertNull(NetState.NORMAL.note)
        assertFalse(NetState.OFFLINE.isLowData)
    }

    @Test
    fun `a satellite link is low-data, whether or not Android calls it constrained`() {
        val satellite = Caps(transports = setOf(NetworkClass.TRANSPORT_SATELLITE))
        assertEquals(NetState(true, LowDataReason.SATELLITE), NetworkClass.classify(satellite, 36))
        val constrainedSatellite = Caps(transports = setOf(NetworkClass.TRANSPORT_SATELLITE), capabilities = setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertEquals(LowDataReason.SATELLITE, NetworkClass.classify(constrainedSatellite, 36).lowData)
        assertEquals("Low-data mode (satellite)", NetworkClass.classify(satellite, 36).note)
    }

    @Test
    fun `a network without NOT_BANDWIDTH_CONSTRAINED is low-data from Android 16, and not before`() {
        val constrained = Caps(capabilities = setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        assertEquals(LowDataReason.CONSTRAINED, NetworkClass.classify(constrained, 36).lowData)
        assertEquals(LowDataReason.CONSTRAINED, NetworkClass.classify(constrained, 37).lowData)
        // Before Android 16 no network has the capability: its absence says nothing.
        assertNull(NetworkClass.classify(constrained, 35).lowData)
        assertNull(NetworkClass.classify(constrained, 28).lowData)
    }

    @Test
    fun `a very slow link is low-data, and an unknown speed isn't`() {
        assertEquals(LowDataReason.SLOW, NetworkClass.classify(Caps(downKbps = 90), 34).lowData)
        assertEquals(LowDataReason.SLOW, NetworkClass.classify(Caps(downKbps = NetworkClass.SLOW_KBPS), 36).lowData)
        assertNull(NetworkClass.classify(Caps(downKbps = 0), 36).lowData)
        assertNull(NetworkClass.classify(Caps(downKbps = 400), 36).lowData)
    }

    @Test
    @Config(sdk = [36])
    fun `on Android 16 the app's requests take constrained networks too`() {
        val request = NetworkClass.request()
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertFalse(request.hasCapability(NetworkClass.NOT_BANDWIDTH_CONSTRAINED))
        assertFalse(NetworkClass.unmeteredRequest().hasCapability(NetworkClass.NOT_BANDWIDTH_CONSTRAINED))
        assertTrue(NetworkClass.unmeteredRequest().hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    @Test
    fun `in low-data mode only the big things wait, and Do it anyway lets them`() {
        val satellite = NetState(true, LowDataReason.SATELLITE)
        val small = listOf(Traffic.LOGS, Traffic.DEVICE_BATCHES, Traffic.DOSES, Traffic.ALERT_CHECKS, Traffic.KEY_APPROVALS, Traffic.PAGES)
        small.forEach { assertFalse("$it goes", LowData.defers(it, satellite)) }
        val big = listOf(Traffic.MEDITATION_AUDIO, Traffic.PHOTOS, Traffic.RECORDS_SYNC, Traffic.CLAIMS_SYNC, Traffic.BIG_CHARTS, Traffic.FOOD_SEARCH)
        assertEquals(big, Traffic.DEFERRED)
        big.forEach { what ->
            assertTrue("$what waits", LowData.defers(what, satellite))
            assertFalse("$what goes when asked", LowData.defers(what, satellite, anyway = true))
            assertFalse("$what goes on an ordinary link", LowData.defers(what, NetState.NORMAL))
            assertTrue(LowData.deferredNote(what, satellite).startsWith("Low-data mode (satellite): "))
        }
        assertTrue(LowData.youLine(satellite)!!.contains("what you log"))
        assertNull(LowData.youLine(NetState.NORMAL))
    }

    @Test
    fun `food search in low-data mode looks through the person's own foods on the phone`() {
        val mine = listOf("Greek yoghurt", "Lentil soup", "Oat milk latte")
        assertEquals(listOf("Greek yoghurt"), LowData.searchMine(mine, "yog") { it })
        assertEquals(listOf("Oat milk latte"), LowData.searchMine(mine, "latte oat") { it })
        assertTrue(LowData.searchMine(mine, "  ") { it }.isEmpty())
    }

    @Test
    fun `device batches go gzipped only to a server that takes them`() {
        assertTrue(LowData.gzipBatches(true))
        assertFalse(LowData.gzipBatches(false))
        val json = """{"samples":[""" + (1..200).joinToString(",") { """{"metric":"HEART_RATE","start":$it,"value":61.0}""" } + "]}"
        val packed = ServerApi.gzipped(json)
        assertTrue(packed.size * 4 < json.length)
        assertEquals(json, java.util.zip.GZIPInputStream(packed.inputStream()).readBytes().decodeToString())
    }
}
