package com.health.app.reminders

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.health.api.KeyDeviceRequest
import com.health.app.MainActivity
import com.health.app.R
import com.health.app.ui.security.OwnKeyWords

/** Which new devices asking for the key to tell of, and the words: plain Kotlin, so it's tested without a phone. */
object KeyRequestWords {
    /** Also all a locked screen shows: never which device, or from where. */
    const val TITLE = "A new device is asking for your key"
    const val PRIVATE_TEXT = "Open the app to see it"

    /** How many told ids are kept (the newest). */
    const val KEEP = 100

    /** The waiting devices not told of yet. */
    fun toTell(devices: List<KeyDeviceRequest>, told: Set<String>): List<KeyDeviceRequest> = devices.filter { it.id !in told }

    /** [told] with [ids] added, oldest first, at most [KEEP]. */
    fun remember(told: List<String>, ids: List<String>): List<String> = (told + ids).distinct().takeLast(KEEP)

    /** "Firefox on Windows, from 203.0.113.5. Approve it only if it's you." */
    fun text(d: KeyDeviceRequest): String =
        listOfNotNull(OwnKeyWords.deviceTitle(d), d.ip?.let { "from $it" }).joinToString(", ") + ". Approve it only if it's you."
}

/**
 * A new device asking for the person's own key, as the phone's own notification: no push service,
 * so after each sync the app asks `GET /api/keys` and tells of each waiting request id once,
 * keeping which it told here. A locked screen shows only "A new device is asking for your key";
 * while the app is locked, so does the notification itself. A tap opens Your own key.
 */
class KeyRequestNotices(private val context: Context) {
    private val prefs = context.getSharedPreferences("key-request-notices", Context.MODE_PRIVATE)

    fun told(): List<String> = prefs.getString(KEY, null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()

    /** Tells of each of [devices] not told of yet. [discreet]: only the private words. Returns how many. */
    fun tell(devices: List<KeyDeviceRequest>, canNotify: Boolean, discreet: Boolean = false): Int {
        if (!canNotify) return 0
        val due = KeyRequestWords.toTell(devices, told().toSet())
        if (due.isEmpty()) return 0
        channel()
        due.forEach { show(it, discreet) }
        prefs.edit { putString(KEY, KeyRequestWords.remember(told(), due.map { it.id }).joinToString("\n")) }
        return due.size
    }

    /** Takes [id]'s notification away (approved, or turned away). */
    fun cancel(id: String) = NotificationManagerCompat.from(context).cancel(id(id))

    /** Forgets what was told (signing out). */
    fun clear() = prefs.edit { remove(KEY) }

    private fun show(d: KeyDeviceRequest, discreet: Boolean) {
        val open = PendingIntent.getActivity(
            context, id(d.id),
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN, OwnKeyWords.ROUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = if (discreet) KeyRequestWords.PRIVATE_TEXT else KeyRequestWords.text(d)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(KeyRequestWords.TITLE)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(KeyRequestWords.TITLE).setContentText(KeyRequestWords.PRIVATE_TEXT).build(),
            )
            .setContentIntent(open)
            .build()
        @Suppress("MissingPermission") // the caller checked (canNotify)
        NotificationManagerCompat.from(context).notify(id(d.id), notification)
    }

    private fun channel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Your own key", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "When a new device asks for your key, so you can approve it, or turn it away if it isn't you."
            },
        )
    }

    companion object {
        private const val KEY = "told"
        const val CHANNEL = "own-key"

        fun id(requestId: String): Int = ("key-request:$requestId").hashCode()
    }
}
