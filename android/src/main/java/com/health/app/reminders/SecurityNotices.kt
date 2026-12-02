package com.health.app.reminders

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.health.api.PasswordResetPending
import com.health.app.MainActivity
import com.health.app.R
import com.health.app.ui.security.SecurityText

/** Whether to tell of a reset an admin started, and the words: plain Kotlin, so it's tested without a phone. */
object ResetNotices {
    const val TITLE = "An admin started a password reset for you"
    const val TEXT = "Your password stays as it is unless the link is used. If you didn't ask for one, tell them."

    /** The reset to tell of: one still to use that this phone hasn't told of yet ([told]: the starts told of). */
    fun toTell(pending: PasswordResetPending?, told: Long?): PasswordResetPending? = pending?.takeIf { it.startedAt != told }
}

/**
 * A password reset an admin started for this person, as the phone's own notification: no push
 * service, so after each sync the app asks `GET /api/security` and tells of a reset still to use
 * once (keeping which here). Nothing about health is in it, so a locked screen shows it too.
 */
class SecurityNotices(private val context: Context) {
    private val prefs = context.getSharedPreferences("security-notices", Context.MODE_PRIVATE)

    fun told(): Long? = prefs.getLong(KEY, 0L).takeIf { it != 0L }

    /** Tells of [pending] if it's new here. Returns whether it did. */
    fun tell(pending: PasswordResetPending?, canNotify: Boolean): Boolean {
        if (!canNotify) return false
        val due = ResetNotices.toTell(pending, told()) ?: return false
        channel()
        val open = PendingIntent.getActivity(
            context, ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN, SecurityText.ROUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ResetNotices.TITLE)
            .setContentText(ResetNotices.TEXT)
            .setStyle(NotificationCompat.BigTextStyle().bigText(ResetNotices.TEXT))
            .setWhen(due.startedAt)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        @Suppress("MissingPermission") // the caller checked (canNotify)
        NotificationManagerCompat.from(context).notify(ID, notification)
        prefs.edit { putLong(KEY, due.startedAt) }
        return true
    }

    /** Forgets what was told (signing out). */
    fun clear() = prefs.edit { remove(KEY) }

    private fun channel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Account security", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When an admin starts a password reset for you, so you'd know if you didn't ask for one."
            },
        )
    }

    companion object {
        private const val KEY = "reset-told"
        const val CHANNEL = "security"
        const val ID = 0x5EC0
    }
}
