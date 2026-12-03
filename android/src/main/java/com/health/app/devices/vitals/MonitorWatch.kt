package com.health.app.devices.vitals

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.health.app.R
import com.health.app.attempt
import com.health.app.container
import com.health.app.devices.colmi.ColmiConduit

/**
 * Readings in the background: Android watches for the paired devices' advertising on the app's
 * behalf (a scan that hands its results to [MonitorSeenReceiver], even with the app closed and
 * the screen off), and when one wakes after a reading, [MonitorWorker] visits it and sends what's
 * new. Where Android doesn't allow that (Bluetooth off, permission taken away, the app force
 * stopped), readings come the next time the app syncs: the devices keep them in memory.
 */
object MonitorWatch {
    private const val TAG = "MonitorWatch"
    const val ACTION_SEEN = "com.health.app.vitals.SEEN"

    private fun intent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 7_310,
        Intent(context, MonitorSeenReceiver::class.java).setAction(ACTION_SEEN),
        // Mutable: Android fills in what it found.
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

    private fun scanner(context: Context): BluetoothLeScanner? =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { attempt { it.isEnabled }.getOrDefault(false) }?.bluetoothLeScanner

    /** Watches for [monitors] (or stops, with none): called whenever the paired devices change, and when the app starts. */
    @SuppressLint("MissingPermission") // checked just below
    fun update(context: Context, monitors: List<PairedMonitor>) {
        val scanner = scanner(context) ?: return
        if (!ColmiConduit.hasPermission(context)) return
        attempt { scanner.stopScan(intent(context)) }
        if (monitors.isEmpty()) return
        val filters = monitors.map { ScanFilter.Builder().setDeviceAddress(it.address).build() }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        attempt { scanner.startScan(filters, settings, intent(context)) }.onFailure { Log.w(TAG, "Couldn't watch for health devices", it) }
    }

    /** The addresses in a scan's results that are paired and not visited a moment ago. */
    fun due(seen: Collection<String>, monitors: List<PairedMonitor>, now: Long): Set<String> =
        monitors.filter { m -> m.address in seen && m.lastContactAt?.let { now - it < VitalsConduit.AGAIN_MS } != true }.map { it.address }.toSet()
}

/** Told by Android when a paired device advertises (and after a restart or an update, to watch again). */
class MonitorSeenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val c = attempt { context.applicationContext.container }.getOrNull() ?: return
        when (intent.action) {
            MonitorWatch.ACTION_SEEN -> {
                val results: List<ScanResult> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java).orEmpty()
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT).orEmpty()
                }
                val due = MonitorWatch.due(results.map { it.device.address }, c.monitors.monitors.value, System.currentTimeMillis())
                if (due.isNotEmpty() && c.settings.value.signedIn) MonitorWorker.start(context, due)
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> MonitorWatch.update(context, c.monitors.monitors.value)
        }
    }
}

/** Visits the devices that woke, and sends what they had. */
class MonitorWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext.container
        if (!c.settings.value.signedIn) return Result.success()
        c.vitalsMonitors.ask(inputData.getStringArray(KEY_ADDRESSES).orEmpty().toSet())
        attempt { c.sync.sync(VitalsConduit.ID) }.onFailure { Log.w("MonitorWorker", "Sync after a device woke", it) }
        return Result.success()
    }

    /** Before Android 12, work that starts at once shows a quiet notification while it runs. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Health devices", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown for a moment while a reading comes in from a monitor, scale or thermometer"
            })
        }
        val notification: Notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Getting a reading")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val KEY_ADDRESSES = "addresses"
        private const val CHANNEL = "health-devices"
        private const val NOTIFICATION_ID = 7_311
        private const val NAME = "health-device-woke"

        fun start(context: Context, addresses: Set<String>) {
            val request = OneTimeWorkRequestBuilder<MonitorWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(workDataOf(KEY_ADDRESSES to addresses.toTypedArray()))
                .build()
            // One at a time: a device advertises many times while it's awake.
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
