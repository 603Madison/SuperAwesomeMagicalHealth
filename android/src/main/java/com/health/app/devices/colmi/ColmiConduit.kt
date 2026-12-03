package com.health.app.devices.colmi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.app.devices.ble.GattConnection
import com.health.app.sync.Collected
import com.health.app.sync.Conduit
import com.health.app.sync.PairedRing
import com.health.app.sync.SyncStore
import java.time.ZoneId

/**
 * A Colmi (or other QRing) ring, synced straight over Bluetooth: the app is the ring's companion.
 * Each sync is a [ColmiSync]: the ring's clock and battery, the days since the last sync (heart
 * rate, activity, sleep), then what rings differ in (stress, HRV, blood oxygen, and skin
 * temperature on the rings that keep it). A reading the ring doesn't answer is left for next time;
 * the rest still sync.
 */
class ColmiConduit(
    private val context: Context,
    private val store: SyncStore,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Which readings the ring gives, and when each last came in (for the Devices page). */
    val readings: RingReadingsStore = RingReadingsStore(context),
) : Conduit {
    override val id = ID
    override val title = "Smart ring"

    override suspend fun ready(): Boolean = store.ring.value != null && hasPermission(context)

    override suspend fun collect(since: Long?): Collected {
        val ring = store.ring.value ?: return Collected(emptyList(), clock())
        val now = clock()
        val gatt = GattConnection.connect(context, ring.address)
        val result = try {
            ColmiSync(ring, readings.state.value, since, zone(), now).run(ColmiRing(gatt.asRingLink()))
        } finally {
            gatt.close()
        }
        store.setRing(ring.copy(battery = result.battery, firmware = result.firmware))
        readings.set(result.readings)
        val batch = IngestBatch(
            device = DeviceInfo(
                kind = DeviceKind.COLMI_RING,
                identifier = ring.address,
                name = ring.name,
                model = ring.name,
                firmware = result.firmware,
                battery = result.battery,
            ),
            samples = result.samples,
            sleep = result.sleep,
        )
        val note = if (result.problems.isEmpty()) null else "Couldn't read the ring's ${result.problems.distinct().joinToString(", ")} this time"
        return Collected(listOf(batch), cursorAfter(since, now, result.readFailed), note)
    }

    fun pair(address: String, name: String) {
        store.setRing(PairedRing(address, name.ifBlank { "Smart ring" }))
        store.setCursor(ID, null)
        store.clearStatus(ID)
        readings.clear()
    }

    fun forget() {
        store.setRing(null)
        store.setCursor(ID, null)
        store.clearStatus(ID)
        readings.clear()
    }

    companion object {
        const val ID = "colmi"

        /**
         * The ring's own measurements the app turns on, besides heart rate (every 5 minutes):
         * blood oxygen, stress and HRV, and skin temperature on the rings that may keep it. These
         * are only on or off (Gadgetbridge and Puxtril document no interval): the ring then keeps
         * stress, HRV and temperature each half hour, and blood oxygen's range each hour.
         */
        fun autoMeasurements(temperature: Boolean): List<ByteArray> = listOfNotNull(
            ColmiProtocol.writeSpo2Settings(true),
            ColmiProtocol.writeStressSettings(true),
            ColmiProtocol.writeHrvSettings(true),
            ColmiProtocol.writeTemperatureSettings(true).takeIf { temperature },
        )

        /**
         * Where the next sync starts: [now]; but if any of the ring's readings couldn't be read, where
         * this one did ([since]), so what it missed is asked for again (the ring keeps about a week).
         */
        fun cursorAfter(since: Long?, now: Long, readFailed: Boolean): Long? = if (readFailed) since else now

        /** The permissions Bluetooth needs on this phone. */
        fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        fun hasPermission(context: Context): Boolean = permissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
