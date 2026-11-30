package com.health.app.reminders

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.health.api.Claim
import com.health.api.ClaimsSummary
import com.health.app.MainActivity
import com.health.app.R
import com.health.app.ui.claims.ClaimsText
import java.time.LocalDate

/** Which new denials to tell of, and the words: plain Kotlin, so it's tested without a phone. */
object DenialNotices {
    const val TITLE = "A claim was denied"
    /** What a locked screen shows: never who gave the care, or what it was for. */
    const val PRIVATE_TEXT = "Open the app to see it"

    /** How many told ids are kept (the newest). */
    const val KEEP = 200

    /** The new denials not told of yet (and still new: not opened or put away). */
    fun toTell(newDenials: List<Claim>, told: Set<String>): List<Claim> =
        newDenials.filter { it.id !in told && it.seenAt == null && it.dismissedAt == null }

    /** [told] with [ids] added, oldest first, at most [KEEP]. */
    fun remember(told: List<String>, ids: List<String>): List<String> = (told + ids).distinct().takeLast(KEEP)

    /** "Concord Hospital, 3 Nov · Office visit · You owe $120.00". */
    fun text(c: Claim, today: LocalDate): String = listOfNotNull(
        listOfNotNull(ClaimsText.rowTitle(c), ClaimsText.day(c.serviceDate, today)).joinToString(", "),
        c.what ?: c.drug,
        ClaimsText.owe(c),
    ).joinToString(" · ")
}

/**
 * A claim the insurer newly denied, as the phone's own notification: no push service, so after
 * each sync the app asks `GET /api/claims/summary` and tells each of `newDenials` once, keeping
 * which it told here. A locked screen shows only "A claim was denied"; while the app is locked,
 * so does the notification itself.
 */
class ClaimNotices(private val context: Context) {
    private val prefs = context.getSharedPreferences("claim-notices", Context.MODE_PRIVATE)

    fun told(): List<String> = prefs.getString(KEY, null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()

    /** Tells of each of [summary]'s new denials not told of yet. [discreet]: only the private words. Returns how many. */
    fun tell(summary: ClaimsSummary, canNotify: Boolean, today: LocalDate, discreet: Boolean = false): Int {
        if (!canNotify) return 0
        val due = DenialNotices.toTell(summary.newDenials, told().toSet())
        if (due.isEmpty()) return 0
        channel()
        due.reversed().forEach { show(it, today, discreet) }
        prefs.edit { putString(KEY, DenialNotices.remember(told(), due.map { it.id }).joinToString("\n")) }
        return due.size
    }

    /** Takes [id]'s notification away (it was opened or put away). */
    fun cancel(id: String) = NotificationManagerCompat.from(context).cancel(id(id))

    /** Forgets what was told (signing out). */
    fun clear() = prefs.edit { remove(KEY) }

    private fun show(c: Claim, today: LocalDate, discreet: Boolean) {
        val open = PendingIntent.getActivity(
            context, id(c.id),
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN, ClaimsText.route(c.id)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = if (discreet) DenialNotices.PRIVATE_TEXT else DenialNotices.text(c, today)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(DenialNotices.TITLE)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(DenialNotices.TITLE).setContentText(DenialNotices.PRIVATE_TEXT).build(),
            )
            .setContentIntent(open)
            .build()
        @Suppress("MissingPermission") // the caller checked (canNotify)
        NotificationManagerCompat.from(context).notify(id(c.id), notification)
    }

    private fun channel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Insurance claims", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When your insurer denies a claim, so you can look into it in time."
            },
        )
    }

    companion object {
        private const val KEY = "told"
        const val CHANNEL = "claims"

        fun id(claimId: String): Int = ("claim:$claimId").hashCode()
    }
}
