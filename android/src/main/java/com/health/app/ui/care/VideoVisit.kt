package com.health.app.ui.care

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.health.api.Appointment
import com.health.api.VideoLinks
import com.health.app.attempt

/**
 * A video visit's link ([Appointment.videoLink]): Join opens it on this phone, in whatever app
 * handles it (the browser, Zoom, Teams), and only an https one ([VideoLinks]). The server never
 * calls it. Where it goes is said beside Join ("Opens zoom.us").
 */
object VideoVisit {
    /** Whether Join shows for [a] at [now]: it has a link and it isn't over; with [before], only from that many minutes before. */
    fun joinable(a: Appointment, now: Long, before: Int? = null): Boolean {
        if (VideoLinks.clean(a.videoLink) == null) return false
        val end = a.at + (a.durationMinutes ?: 60) * 60_000L
        return now < end && (before == null || now >= a.at - before * 60_000L)
    }

    /** "Opens zoom.us"; null for a link that isn't kept. */
    fun opens(link: String?): String? = VideoLinks.host(link)?.let { "Opens $it" }

    /** The view intent for [link], or null when it isn't an https link: nothing else is ever opened. */
    fun intent(link: String?): Intent? =
        VideoLinks.clean(link)?.let { Intent(Intent.ACTION_VIEW, it.toUri()).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

    /** Opens [link]; false when it isn't one, or nothing on the phone can open it. */
    fun open(context: Context, link: String?): Boolean {
        val intent = intent(link) ?: return false
        return attempt { context.startActivity(intent) }.isSuccess
    }
}

/** What the appointment form keeps of a typed or pasted link, and what it says about it. */
object VideoLinkInput {
    /** A pasted invitation becomes just its link; the second part says it was picked out. */
    fun after(text: String): Pair<String, Boolean> = VideoLinks.picked(text)

    /** Under the field: where it goes, or what's wrong; null while it's empty. The second part: whether it can be saved. */
    fun note(text: String): Pair<String, Boolean>? {
        val t = text.trim()
        if (t.isEmpty()) return null
        VideoVisit.opens(t)?.let { return it to true }
        return when {
            t.length > VideoLinks.MAX_LENGTH -> "That link is too long." to false
            !t.startsWith("https://", ignoreCase = true) -> "A video visit link starts with https://" to false
            else -> "That doesn't look like a link. Paste just the link, starting with https://" to false
        }
    }

    /** What's saved: the link, or null for none (cleared, or not one). */
    fun saved(text: String): String? = VideoLinks.clean(text)
}
