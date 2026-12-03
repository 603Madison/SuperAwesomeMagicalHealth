package com.health.app.devices.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.health.app.attempt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pairing in Bluetooth's own sense (bonding): many blood pressure monitors and glucose meters only
 * share their readings with a phone they're bonded to. Android shows its own pairing request (with
 * a PIN, where the device shows one); this waits for the answer.
 */
object Bonding {
    @SuppressLint("MissingPermission") // asked for before pairing (ColmiConduit.hasPermission)
    fun bonded(context: Context, address: String): Boolean =
        attempt { device(context, address)?.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)

    private fun device(context: Context, address: String): BluetoothDevice? =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.let { adapter -> attempt { adapter.getRemoteDevice(address) }.getOrNull() }

    /** Bonds with [address] (if it isn't already): true once bonded, false if the person or device said no, or it took too long. */
    @SuppressLint("MissingPermission")
    suspend fun bond(context: Context, address: String, timeoutMs: Long = 60_000): Boolean {
        val device = device(context, address) ?: return false
        if (device.bondState == BluetoothDevice.BOND_BONDED) return true
        val done = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val changed = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (changed?.address != address) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                    BluetoothDevice.BOND_BONDED -> done.complete(true)
                    BluetoothDevice.BOND_NONE -> done.complete(false)
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        return try {
            if (!device.createBond()) return device.bondState == BluetoothDevice.BOND_BONDED
            withTimeoutOrNull(timeoutMs) { done.await() } ?: false
        } finally {
            attempt { context.unregisterReceiver(receiver) }
        }
    }
}
