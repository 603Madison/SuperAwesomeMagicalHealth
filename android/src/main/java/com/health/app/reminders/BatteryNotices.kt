package com.health.app.reminders

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.health.api.Device
import com.health.api.DeviceBattery
import com.health.api.DeviceKind
import com.health.app.MainActivity
import com.health.app.R

/** Which devices' low batteries to tell of, and the words: plain Kotlin, so it's tested without a phone. */
object LowBattery {
    /** Not devices with a battery worth telling of: typed-in readings, imported files, and the phone itself (it says so itself). */
    private val NO_BATTERY = setOf(DeviceKind.MANUAL, DeviceKind.FIT_FILE, DeviceKind.PHONE)

    /** A device that has a battery, reported recently. */
    fun counts(d: Device, now: Long): Boolean {
        val synced = d.lastSyncAt ?: return false
        return d.kind !in NO_BATTERY && d.battery != null && now - synced <= DeviceBattery.FRESH_MS
    }

    /**
     * The devices to tell of now, and the told set after: a device is told of once as it drops to
     * [DeviceBattery.LOW] or under; back above [DeviceBattery.CHARGED] it has been charged and is
     * forgotten, so the next drop tells again. A device that's gone is forgotten too.
     */
    fun step(devices: List<Device>, told: Set<String>, now: Long): Pair<List<Device>, Set<String>> {
        val tell = ArrayList<Device>()
        val after = told.filter { id -> devices.any { it.id == id } }.toMutableSet()
        for (d in devices) {
            if (!counts(d, now)) continue
            val battery = d.battery ?: continue
            when {
                battery <= DeviceBattery.LOW && d.id !in after -> { tell += d; after += d.id }
                battery > DeviceBattery.CHARGED -> after -= d.id
            }
        }
        return tell to after
    }

    fun title(d: Device): String = "${d.name} is at ${d.battery}%"

    fun text(d: Device): String =
        if ((d.battery ?: 100) <= 10) "Charge it now so it keeps measuring." else "Time to charge it soon."
}

/**
 * A device's battery running low, as the phone's own notification: after each sync the app asks
 * `GET /api/devices` and tells of each device at [DeviceBattery.LOW]% or under once, until it's been charged.
 * Turned off with the phone's own setting for the "Device battery" channel.
 */
class BatteryNotices(private val context: Context) {
    private val prefs = context.getSharedPreferences("battery-notices", Context.MODE_PRIVATE)

    fun told(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty()

    /** Tells of each device that has just run low. Returns how many. */
    fun tell(devices: List<Device>, canNotify: Boolean, now: Long): Int {
        val before = told()
        val (due, after) = LowBattery.step(devices, before, now)
        prefs.edit { putStringSet(KEY, after) }
        // A charged device's old notification goes.
        (before - after).forEach { NotificationManagerCompat.from(context).cancel(id(it)) }
        if (!canNotify || due.isEmpty()) return 0
        channel()
        due.forEach { show(it) }
        return due.size
    }

    /** Forgets what was told (signing out). */
    fun clear() = prefs.edit { remove(KEY) }

    private fun show(d: Device) {
        val open = PendingIntent.getActivity(
            context, id(d.id),
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN, "devices"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(LowBattery.title(d))
            .setContentText(LowBattery.text(d))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        @Suppress("MissingPermission") // the caller checked (canNotify)
        NotificationManagerCompat.from(context).notify(id(d.id), notification)
    }

    private fun channel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Device battery", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When a ring, watch or other device is at ${DeviceBattery.LOW}% or under, so it doesn't stop measuring."
            },
        )
    }

    companion object {
        private const val KEY = "told"
        const val CHANNEL = "device-battery"

        fun id(deviceId: String): Int = ("battery:$deviceId").hashCode()
    }
}
