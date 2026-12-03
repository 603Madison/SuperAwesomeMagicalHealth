package com.health.api

import java.net.URI
import java.net.URISyntaxException

/**
 * An appointment's video visit link ([Appointment.videoLink]): https only, checked the same way by
 * the server (which keeps nothing else) and the phone (which opens nothing else). The web app's copy
 * is web/src/lib/videoLink.ts. Opening a link happens on the person's device; the server never
 * calls one. Meeting links often carry a passcode, so a link is the person's own: never shared, and
 * never in a report, an export, a digest, an email, a webhook or anything the AI sees.
 */
object VideoLinks {
    /** Longer than any meeting link (Zoom's with a passcode is about 90 characters). */
    const val MAX_LENGTH = 2000

    /** Right now offers Join from this many minutes before an appointment until it ends. */
    const val JOIN_FROM_MINUTES = 15

    /** A reminder this many minutes before an appointment, or nearer, comes with Join. */
    const val REMINDER_JOIN_MINUTES = 60

    /**
     * [text], trimmed, when it's a link that can be kept: https, a real host name, nothing else
     * around it, no spaces and no sign-in part (`https://zoom.us@elsewhere.example`, which would
     * read as one place and go to another). Null otherwise.
     */
    fun clean(text: String?): String? {
        val t = text?.trim() ?: return null
        if (t.length <= PREFIX.length || t.length > MAX_LENGTH) return null
        if (!t.regionMatches(0, PREFIX, 0, PREFIX.length, ignoreCase = true)) return null
        if (t.any { it.isWhitespace() || it.isISOControl() || it in REFUSED }) return null
        val uri = try {
            URI(t)
        } catch (e: URISyntaxException) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
        val host = uri.host ?: return null
        if (!host.contains('.') || host.startsWith('.') || host.endsWith('.') || host.startsWith('[')) return null
        return PREFIX + t.substring(PREFIX.length)
    }

    /**
     * The link in [text]: all of it when it's a link, else the first https link among other words
     * (a pasted invitation: "Join Zoom Meeting https://zoom.us/j/123?pwd=abc Meeting ID: …").
     * Null with none.
     */
    fun find(text: String?): String? {
        if (text == null) return null
        clean(text)?.let { return it }
        return FIRST.findAll(text).firstNotNullOfOrNull { clean(it.value.trimEnd(*TRAILING)) }
    }

    /**
     * What a form keeps when [text] is typed or pasted: the link alone when [text] has one among
     * other words (and so isn't a link itself), else [text] as it is. The second part says whether
     * the link was picked out, so the form can say so.
     */
    fun picked(text: String): Pair<String, Boolean> {
        if (clean(text) != null) return text to false
        val found = find(text) ?: return text to false
        return found to true
    }

    /** Where a link goes, as a person reads it: "zoom.us", "meet.google.com" (without "www."). Null for one that isn't kept. */
    fun host(link: String?): String? = clean(link)?.let { URI(it).host.lowercase().removePrefix("www.") }

    private const val PREFIX = "https://"
    private const val REFUSED = "<>\"\\`{}|^"
    private val FIRST = Regex("https://[^\\s<>\"'()\\[\\]{}|\\\\^`]+", RegexOption.IGNORE_CASE)
    private val TRAILING = charArrayOf('.', ',', ';', ':', '!', '?', '*', '\'', '"')
}
