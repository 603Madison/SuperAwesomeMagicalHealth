package com.health.app.reminders

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.health.api.AiInsight
import com.health.api.AiInsights
import com.health.app.MainActivity
import com.health.app.R
import com.health.app.ui.ai.Noticed

/**
 * Something new in What your assistant noticed, as the phone's own notification: no push service,
 * so after each sync the app asks `GET /api/ai/insights` and tells each new note once, only where
 * the person turned notifications on there. A locked screen shows only the title ("Your assistant
 * noticed something"); while the app is locked, so does the notification itself.
 */
class InsightNotices(private val context: Context) {
    private val prefs = context.getSharedPreferences("insight-notices", Context.MODE_PRIVATE)

    fun told(): List<String> = prefs.getString(KEY, null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()

    /**
     * Tells of each of [data]'s new notes not told of yet. The first time (nothing told here yet),
     * what's there already is only remembered, not told: a phone just signed in isn't flooded.
     * [discreet]: only the private words. Returns how many were told.
     */
    fun tell(data: AiInsights, canNotify: Boolean, discreet: Boolean = false): Int {
        val first = !prefs.contains(KEY)
        val due = Noticed.toTell(data, told().toSet())
        if (first) {
            prefs.edit { putString(KEY, Noticed.remember(emptyList(), data.insights.map { it.id }).joinToString("\n")) }
            return 0
        }
        if (!canNotify || due.isEmpty()) return 0
        channel()
        due.take(MAX_AT_ONCE).reversed().forEach { show(it, discreet) }
        prefs.edit { putString(KEY, Noticed.remember(told(), due.map { it.id }).joinToString("\n")) }
        return due.size.coerceAtMost(MAX_AT_ONCE)
    }

    /** Takes the notifications away (the page was opened). */
    fun cancelAll(ids: List<String>) = ids.forEach { NotificationManagerCompat.from(context).cancel(id(it)) }

    /** Forgets what was told (signing out). */
    fun clear() = prefs.edit { remove(KEY) }

    private fun show(i: AiInsight, discreet: Boolean) {
        val open = PendingIntent.getActivity(
            context, id(i.id),
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN, Noticed.ROUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = Noticed.noticeTitle(i)
        val text = if (discreet) Noticed.PRIVATE_TEXT else i.title
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title).setContentText(Noticed.PRIVATE_TEXT).build(),
            )
            .setContentIntent(open)
            .build()
        @Suppress("MissingPermission") // the caller checked (canNotify)
        NotificationManagerCompat.from(context).notify(id(i.id), notification)
    }

    private fun channel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "What your assistant noticed", NotificationManager.IMPORTANCE_LOW).apply {
                description = "A note from your assistant, or something to check in your data. Only when you turn it on."
            },
        )
    }

    companion object {
        private const val KEY = "told"
        const val CHANNEL = "insights"
        /** At most this many at once: the rest wait on the page. */
        const val MAX_AT_ONCE = 3

        fun id(insightId: String): Int = ("insight:$insightId").hashCode()
    }
}
