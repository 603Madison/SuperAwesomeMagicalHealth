package com.health.app.devices.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.health.app.attempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/** Something went wrong talking to a Bluetooth device; [message] is meant for people. [status] is the device's GATT status, where it refused. */
class BleException(message: String, val status: Int? = null) : IOException(message) {
    /** The device wants to be paired (bonded) first: it refused for want of authentication or encryption. */
    val needsBond: Boolean get() = status in NEEDS_BOND

    private companion object {
        /** Insufficient authentication, insufficient encryption, and Android's own authentication failure. */
        val NEEDS_BOND = setOf(0x05, 0x0F, 0x89)
    }
}

/** A notification from [characteristic]. */
class Notification(val characteristic: UUID, val value: ByteArray)

/**
 * What talking to a device over GATT needs, apart from Android's Bluetooth stack: so a profile's
 * steps (asking for records, waiting for them) can be tested against a fake device.
 */
interface GattLink {
    val notifications: Channel<Notification>

    fun hasService(service: UUID): Boolean

    fun has(service: UUID, characteristic: UUID): Boolean

    /** Turns on what [characteristic] sends: indications where it only indicates, notifications otherwise. */
    suspend fun listen(service: UUID, characteristic: UUID)

    /** Whether [characteristic] can be written to. */
    fun writable(service: UUID, characteristic: UUID): Boolean

    suspend fun write(service: UUID, characteristic: UUID, value: ByteArray)

    /** Null where the device doesn't offer [characteristic]. */
    suspend fun read(service: UUID, characteristic: UUID): ByteArray?
}

/**
 * A connection to a Bluetooth LE device, with its callbacks turned into suspending calls. One
 * operation runs at a time (Android's Bluetooth stack drops overlapping ones); notifications
 * arrive on [notifications].
 */
@SuppressLint("MissingPermission")
class GattConnection private constructor(
    /** What the device is called in messages: "ring", "strap". */
    private val noun: String,
) : GattLink {
    private lateinit var gatt: BluetoothGatt
    private val lock = Mutex()
    private var pending: CompletableDeferred<Pair<Int, ByteArray?>>? = null
    private val connected = CompletableDeferred<Unit>()
    private val discovered = CompletableDeferred<Unit>()

    @Volatile
    var isClosed = false
        private set

    override val notifications = Channel<Notification>(Channel.UNLIMITED)

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isClosed = true
                val error = BleException(if (status == 8) "The $noun went out of range" else "The $noun disconnected")
                connected.completeExceptionally(error)
                discovered.completeExceptionally(error)
                pending?.completeExceptionally(error)
                notifications.close()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) discovered.complete(Unit)
            else discovered.completeExceptionally(BleException("Couldn't read the $noun's services"))
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            pending?.complete(status to null)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            pending?.complete(status to null)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            pending?.complete(status to value)
        }

        @Deprecated("Before Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) pending?.complete(status to characteristic.value)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            notifications.trySend(Notification(characteristic.uuid, value.copyOf()))
        }

        @Deprecated("Before Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                notifications.trySend(Notification(characteristic.uuid, characteristic.value?.copyOf() ?: ByteArray(0)))
            }
        }
    }

    override fun hasService(service: UUID): Boolean = gatt.getService(service) != null

    override fun has(service: UUID, characteristic: UUID): Boolean = gatt.getService(service)?.getCharacteristic(characteristic) != null

    override suspend fun listen(service: UUID, characteristic: UUID) {
        val props = characteristic(service, characteristic).properties
        val indicate = props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 && props and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
        enableNotifications(service, characteristic, indicate)
    }

    override fun writable(service: UUID, characteristic: UUID): Boolean =
        gatt.getService(service)?.getCharacteristic(characteristic)?.properties?.let {
            it and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        } == true

    private fun characteristic(service: UUID, characteristic: UUID): BluetoothGattCharacteristic =
        gatt.getService(service)?.getCharacteristic(characteristic) ?: throw BleException("The $noun doesn't offer $characteristic")

    /** Turns notifications (or, with [indicate], indications) from [characteristic] on; both arrive on [notifications]. */
    suspend fun enableNotifications(service: UUID, characteristic: UUID, indicate: Boolean = false) {
        val char = characteristic(service, characteristic)
        if (!gatt.setCharacteristicNotification(char, true)) throw BleException("Couldn't listen to the $noun")
        val descriptor = char.getDescriptor(CCCD) ?: return
        val enable = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        operation("listen") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, enable) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = enable
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }
    }

    override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray) {
        val char = characteristic(service, characteristic)
        val type = if (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        operation("write") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(char, value, type) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.writeType = type
                @Suppress("DEPRECATION")
                char.value = value
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
        }
    }

    override suspend fun read(service: UUID, characteristic: UUID): ByteArray? {
        val char = gatt.getService(service)?.getCharacteristic(characteristic) ?: return null
        return operation("read") { gatt.readCharacteristic(char) }
    }

    private suspend fun operation(what: String, start: () -> Boolean): ByteArray? = lock.withLock {
        if (isClosed) throw BleException("The $noun disconnected")
        val done = CompletableDeferred<Pair<Int, ByteArray?>>()
        pending = done
        try {
            if (!start()) throw BleException("The $noun didn't take the $what")
            val (status, value) = withTimeoutOrNull(OPERATION_TIMEOUT_MS) { done.await() } ?: throw BleException("The $noun didn't answer")
            if (status != BluetoothGatt.GATT_SUCCESS) throw BleException("The $noun refused the $what ($status)", status)
            value
        } finally {
            pending = null
        }
    }

    fun close() {
        if (!::gatt.isInitialized) return
        isClosed = true
        attempt { gatt.disconnect() }
        attempt { gatt.close() }
        notifications.close()
    }

    companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val OPERATION_TIMEOUT_MS = 8_000L
        private const val CONNECT_TIMEOUT_MS = 25_000L

        /** Connects to the device at [address] (a [noun] in messages) and finds its services. */
        suspend fun connect(context: Context, address: String, noun: String = "ring"): GattConnection {
            val manager = context.getSystemService(BluetoothManager::class.java) ?: throw BleException("This phone has no Bluetooth")
            val adapter = manager.adapter ?: throw BleException("This phone has no Bluetooth")
            if (!adapter.isEnabled) throw BleException("Bluetooth is off")
            val device = attempt { adapter.getRemoteDevice(address) }.getOrNull() ?: throw BleException("That isn't a Bluetooth address")
            val connection = GattConnection(noun)
            connection.gatt = device.connectGatt(context, false, connection.callback, BluetoothDevice.TRANSPORT_LE)
                ?: throw BleException("Couldn't connect to the $noun")
            try {
                withTimeout(CONNECT_TIMEOUT_MS) { connection.connected.await() }
                // A larger MTU isn't needed: the ring speaks in 16-byte packets, a strap in under 20.
                if (!connection.gatt.discoverServices()) throw BleException("Couldn't read the $noun's services")
                withTimeout(CONNECT_TIMEOUT_MS) { connection.discovered.await() }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                connection.close()
                throw BleException("Couldn't find the $noun. Is it nearby, and charged?")
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                connection.close()
                throw e
            }
            return connection
        }
    }
}
