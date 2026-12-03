package com.health.app.devices.vitals

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.edit
import com.health.api.ApiJson
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.app.attempt
import com.health.app.devices.ble.BleException
import com.health.app.devices.ble.Bonding
import com.health.app.devices.ble.GattConnection
import com.health.app.devices.colmi.ColmiConduit
import com.health.app.sync.Collected
import com.health.app.sync.Conduit
import com.health.app.sync.Outbox
import com.health.app.sync.chunked
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.time.ZoneId
import java.util.UUID

/** The kinds of standard Bluetooth health device the app reads itself, by the profile each offers. */
@Serializable
enum class MonitorKind(val label: String, val device: DeviceKind, val services: List<String>, val noun: String) {
    BLOOD_PRESSURE("Blood pressure monitor", DeviceKind.BP_MONITOR, listOf("1810"), "monitor"),
    GLUCOSE("Glucose meter", DeviceKind.GLUCOSE_METER, listOf("1808"), "meter"),
    PULSE_OXIMETER("Pulse oximeter", DeviceKind.PULSE_OXIMETER, listOf("1822"), "oximeter"),
    THERMOMETER("Thermometer", DeviceKind.THERMOMETER, listOf("1809"), "thermometer"),
    SCALE("Scale", DeviceKind.SCALE, listOf("181d", "181b"), "scale"),
    ;

    val serviceUuids: List<UUID> get() = services.map { VitalsProtocol.uuid16(it.toInt(16)) }

    /** Many of these only wake (and can be found) for a minute after a reading. */
    val wakeHint: String get() = when (this) {
        BLOOD_PRESSURE -> "Take a reading now (or hold its Bluetooth or memory button until it shows a P or a blinking symbol)"
        GLUCOSE -> "Turn it on, or test now (many pair from their settings menu: look for Bluetooth or Pair)"
        PULSE_OXIMETER -> "Put it on a finger now"
        THERMOMETER -> "Turn it on, or take a temperature now"
        SCALE -> "Step on it now"
    }

    companion object {
        /** The kind a device's advertised services say it is; null for none of these. */
        fun of(services: Collection<UUID>): MonitorKind? = entries.firstOrNull { k -> k.serviceUuids.any { it in services } }
    }
}

/** What the device page shows of the last reading: when it arrived, and the reading itself. */
@Serializable
data class LastReading(val receivedAt: Long, val reading: MonitorReading)

/**
 * A standard health device paired with this phone. A meter remembers the last record it sent; a
 * shared scale, which person on it this is ([userIndex]) and their consent code.
 */
@Serializable
data class PairedMonitor(
    val kind: MonitorKind,
    val address: String,
    val name: String,
    val lastSequence: Int? = null,
    val model: String? = null,
    val battery: Int? = null,
    val userIndex: Int? = null,
    val consentCode: Int? = null,
    val last: LastReading? = null,
    /** When the phone last reached it and heard what it had. */
    val lastContactAt: Long? = null,
)

/** The standard health devices paired with this phone, any number of each kind. */
class MonitorStore(context: Context) {
    private val prefs = context.getSharedPreferences("vitals-monitors", Context.MODE_PRIVATE)
    private val _monitors = MutableStateFlow(read())
    val monitors: StateFlow<List<PairedMonitor>> = _monitors.asStateFlow()

    fun of(address: String): PairedMonitor? = _monitors.value.firstOrNull { it.address == address }

    @Synchronized
    fun pair(monitor: PairedMonitor) = write(_monitors.value.filterNot { it.address == monitor.address } + monitor.copy(name = monitor.name.ifBlank { monitor.kind.label }))

    @Synchronized
    fun forget(address: String) = write(_monitors.value.filterNot { it.address == address })

    @Synchronized
    fun rename(address: String, name: String) = update(address) { it.copy(name = name.trim().ifBlank { it.kind.label }) }

    @Synchronized
    fun update(address: String, change: (PairedMonitor) -> PairedMonitor) {
        if (_monitors.value.none { it.address == address }) return
        write(_monitors.value.map { if (it.address == address) change(it) else it })
    }

    fun clear() {
        prefs.edit { clear() }
        _monitors.value = emptyList()
    }

    private fun write(list: List<PairedMonitor>) {
        prefs.edit { putString(KEY, ApiJson.encodeToString(ListSerializer(PairedMonitor.serializer()), list)) }
        _monitors.value = list
    }

    private fun read(): List<PairedMonitor> {
        prefs.getString(KEY, null)?.let { json -> attempt { ApiJson.decodeFromString(ListSerializer(PairedMonitor.serializer()), json) }.getOrNull()?.let { return it } }
        // Before any number of devices: one blood pressure monitor and one glucose meter, a key each.
        return listOf("BLOOD_PRESSURE" to MonitorKind.BLOOD_PRESSURE, "GLUCOSE" to MonitorKind.GLUCOSE).mapNotNull { (key, kind) ->
            val address = prefs.getString("$key.address", null) ?: return@mapNotNull null
            PairedMonitor(kind, address, prefs.getString("$key.name", null) ?: kind.label, prefs.getInt("$key.sequence", -1).takeIf { it >= 0 })
        }
    }

    private companion object {
        const val KEY = "monitors"
    }
}

/** A device found nearby, by the profile it advertises. */
data class FoundMonitor(val address: String, val name: String, val kind: MonitorKind, val rssi: Int, val bonded: Boolean = false)

object MonitorScanner {
    private fun scanner(context: Context) =
        context.getSystemService(BluetoothManager::class.java)?.adapter.let { adapter ->
            adapter to adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        }

    /** Anything nearby advertising one of the standard health profiles. */
    @SuppressLint("MissingPermission") // asked for first (ColmiConduit.hasPermission)
    fun scan(context: Context): Flow<FoundMonitor> = callbackFlow {
        val (adapter, scanner) = scanner(context)
        if (scanner == null) {
            close(BleException(if (adapter == null) "This phone has no Bluetooth" else "Bluetooth is off"))
            return@callbackFlow
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val kind = MonitorKind.of(result.scanRecord?.serviceUuids.orEmpty().map { it.uuid }) ?: return
                val name = result.scanRecord?.deviceName ?: attempt { result.device.name }.getOrNull()
                val bonded = attempt { result.device.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED }.getOrDefault(false)
                trySend(FoundMonitor(result.device.address, name?.ifBlank { null } ?: kind.label, kind, result.rssi, bonded))
            }

            override fun onScanFailed(errorCode: Int) {
                close(BleException("Couldn't look for devices ($errorCode)"))
            }
        }
        // Filtered by the profiles' services, so it can find them with the screen off too.
        val filters = MonitorKind.entries.flatMap { it.serviceUuids }.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
        scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        awaitClose { attempt { scanner.stopScan(callback) } }
    }

    /** Which of [addresses] are advertising now (awake after a reading), looking for at most [windowMs]. */
    @SuppressLint("MissingPermission")
    suspend fun awake(context: Context, addresses: Collection<String>, windowMs: Long): Set<String> {
        if (addresses.isEmpty()) return emptySet()
        val (_, scanner) = scanner(context)
        scanner ?: return emptySet()
        val seen = HashSet<String>()
        withTimeoutOrNull(windowMs) {
            callbackFlow {
                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        trySend(result.device.address)
                    }

                    override fun onScanFailed(errorCode: Int) {
                        close()
                    }
                }
                scanner.startScan(addresses.map { ScanFilter.Builder().setDeviceAddress(it).build() }, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
                awaitClose { attempt { scanner.stopScan(callback) } }
            }.firstOrNull { address ->
                seen += address
                seen.containsAll(addresses)
            }
        }
        return seen
    }
}

/**
 * Blood pressure monitors, glucose meters, scales, thermometers and pulse oximeters that use the
 * Bluetooth SIG's standard health profiles, read by the app itself: no other app or account, and
 * nothing goes anywhere but this phone and your server. A device is awake for a little while
 * after a reading: the phone visits the ones it finds awake (MonitorWatch notices them in the
 * background), keeps what's new in [readings], and a sync sends what's waiting.
 */
class VitalsConduit(
    private val context: Context,
    private val store: MonitorStore,
    private val readings: MonitorReadings,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val clock: () -> Long = System::currentTimeMillis,
) : Conduit {
    override val id = ID
    override val title = "Health devices"

    /** Devices to visit at the next sync whether or not they're seen advertising: all of them (null) after "Get readings", or the ones the background scan saw. */
    @Volatile
    private var asked: Set<String>? = emptySet()

    /** Visits every paired device at the next sync ("Get readings"). */
    fun askAll() {
        asked = null
    }

    /** Visits [addresses] at the next sync: the background scan saw them advertising. */
    fun ask(addresses: Set<String>) {
        asked = asked?.plus(addresses)
    }

    override suspend fun ready(): Boolean =
        readings.waiting(null).isNotEmpty() || (store.monitors.value.isNotEmpty() && ColmiConduit.hasPermission(context))

    override suspend fun collect(since: Long?): Collected {
        readings.waiting(since)
        val notes = ArrayList<String>()
        val monitors = store.monitors.value
        if (monitors.isNotEmpty() && ColmiConduit.hasPermission(context)) {
            val wanted = asked
            asked = emptySet()
            val now = clock()
            val toVisit = when {
                wanted == null -> monitors
                else -> {
                    // A quick look for the ones that are awake; one visited a minute ago isn't again unless asked.
                    val recent = monitors.filter { m -> m.address !in wanted && m.lastContactAt?.let { now - it < AGAIN_MS } == true }.map { it.address }.toSet()
                    val awake = attempt { MonitorScanner.awake(context, monitors.map { it.address }.filterNot { it in wanted || it in recent }, LOOK_MS) }.getOrDefault(emptySet())
                    monitors.filter { it.address in wanted || it.address in awake }
                }
            }
            for (monitor in toVisit) {
                visit(monitor, explicit = wanted == null || monitor.address in wanted.orEmpty())?.let { notes += it }
            }
        }
        val waiting = readings.waiting(since)
        if (waiting.isEmpty()) return Collected(emptyList(), since, notes.takeIf { it.isNotEmpty() }?.joinToString("; "))
        return Collected(batches(waiting), waiting.maxOf { it.seq }, notes.takeIf { it.isNotEmpty() }?.joinToString("; "))
    }

    private fun batches(waiting: List<MonitorReading>): List<IngestBatch> =
        waiting.groupBy { it.address }.map { (address, list) -> MonitorMapping.batch(device(address), list) }

    private fun device(address: String): DeviceInfo =
        store.of(address)?.let(::deviceInfo) ?: readings.device(address) ?: DeviceInfo(DeviceKind.OTHER, address, "Health device")

    private fun deviceInfo(m: PairedMonitor) = DeviceInfo(m.kind.device, m.address, m.name, model = m.model ?: m.name, battery = m.battery)

    /** Visits one device: its readings into [readings]. Returns a line for people where it went wrong ([explicit]: asked for, so said even when it's only asleep). */
    private suspend fun visit(monitor: PairedMonitor, explicit: Boolean): String? {
        try {
            val fetched = connectAndFetch(monitor)
            val now = clock()
            val kept = readings.add(deviceInfo(monitor), fetched.readings, now)
            store.update(monitor.address) { m ->
                m.copy(
                    battery = fetched.battery ?: m.battery,
                    lastSequence = fetched.lastSequence ?: m.lastSequence,
                    lastContactAt = now,
                    last = kept.maxByOrNull { it.at }?.let { LastReading(now, it) } ?: m.last,
                )
            }
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Reading a ${monitor.kind.noun} failed", e)
            return when {
                e is BleException && e.message?.startsWith("The scale didn't take") == true -> e.message
                explicit -> "${monitor.name} wasn't awake. ${monitor.kind.wakeHint}, then try again."
                else -> null
            }
        }
    }

    private suspend fun connectAndFetch(monitor: PairedMonitor, bondFirst: Boolean = false): MonitorSession.Fetched {
        if (bondFirst) Bonding.bond(context, monitor.address)
        val gatt = withTimeoutOrNull(CONNECT_MS) { GattConnection.connect(context, monitor.address, monitor.kind.noun) }
            ?: throw BleException("${monitor.name} wasn't in reach")
        try {
            return MonitorSession(gatt, monitor, zone, clock).fetch()
        } catch (e: BleException) {
            // It wants to be paired in Bluetooth's sense first: asked once, then tried again.
            if (e.needsBond && !bondFirst) {
                gatt.close()
                return connectAndFetch(monitor, bondFirst = true)
            }
            throw e
        } finally {
            gatt.close()
        }
    }

    /**
     * Pairs [found]: bonds where the device wants it (monitors and meters mostly do), reads what it
     * is and its battery, and for a shared scale registers this person on it (or uses the place
     * they have). Then it's kept, and its readings come at the next sync.
     */
    suspend fun pair(found: FoundMonitor, name: String, scale: ScaleUser? = null): PairedMonitor {
        if (found.kind == MonitorKind.BLOOD_PRESSURE || found.kind == MonitorKind.GLUCOSE) Bonding.bond(context, found.address)
        var paired = PairedMonitor(found.kind, found.address, name.trim().ifBlank { found.kind.label })
        val gatt = withTimeoutOrNull(CONNECT_MS) { GattConnection.connect(context, found.address, found.kind.noun) }
        if (gatt != null) {
            try {
                val model = attempt { gatt.read(VitalsProtocol.DEVICE_INFO_SERVICE, VitalsProtocol.MODEL_NUMBER)?.decodeToString()?.trim()?.ifBlank { null } }.getOrNull()
                val battery = attempt { VitalsProtocol.battery(gatt.read(VitalsProtocol.BATTERY_SERVICE, VitalsProtocol.BATTERY_LEVEL)) }.getOrNull()
                paired = paired.copy(model = model, battery = battery)
                if (scale != null && gatt.has(VitalsProtocol.USER_DATA_SERVICE, VitalsProtocol.USER_CONTROL_POINT)) {
                    val index = scale.index ?: MonitorSession(gatt, paired, zone, clock).registerUser(scale.code)
                    paired = paired.copy(userIndex = index, consentCode = scale.code)
                }
            } finally {
                gatt.close()
            }
        } else if (scale?.index != null) {
            // Asleep already: the place it has on the scale is used from the next visit.
            paired = paired.copy(userIndex = scale.index, consentCode = scale.code)
        } else if (scale != null) {
            throw BleException("The scale went to sleep. Step on it, then try again.")
        }
        readings.forget(found.address)
        store.pair(paired)
        asked = asked?.plus(found.address)
        return paired
    }

    /** Forgets a device on this phone (Android's own pairing stays, in its Bluetooth settings); what it sent still goes. */
    fun forget(address: String) {
        store.forget(address)
        readings.forget(address)
    }

    /** Signing out: what's waiting stays with [account] (in its outbox) when [keep], else it goes; and the devices are forgotten. */
    fun signedOut(account: String?, keep: Boolean, outbox: Outbox, sent: Long?) {
        val waiting = readings.waiting(sent)
        if (keep && account != null) batches(waiting).flatMap { it.chunked() }.forEach { outbox.add(account, it) }
        readings.clear()
        store.clear()
    }

    companion object {
        /** Kept from when this was blood pressure monitors and glucose meters only: its sync status and cursor carry on. */
        const val ID = "vitals_monitors"
        private const val TAG = "VitalsConduit"
        private const val CONNECT_MS = 25_000L
        /** How long a sync looks for devices that are awake. */
        private const val LOOK_MS = 6_000L
        /** A device visited this recently isn't looked for again unless asked. */
        const val AGAIN_MS = 2 * 60_000L
    }
}

/** Who this person is on a shared scale: a new place ([index] null) registered with [code], or the place they have. */
data class ScaleUser(val index: Int?, val code: Int)
