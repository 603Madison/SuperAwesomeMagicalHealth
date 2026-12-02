package com.health.app.ui.security

import com.health.api.AccessEvent
import com.health.api.IdleSettings
import com.health.api.IdleSignOut
import com.health.api.SecurityOverview
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.SignInSession
import com.health.api.TwoFactorStatus
import com.health.app.ui.Format
import com.health.app.ui.components.ArrangeItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * You › Security (docs/API.md, "Security"), worked out without drawing anything so it can be
 * tested; SecurityScreen.kt draws it. The same four parts as the web's Settings › Security:
 * Two-factor sign-in, Signed in now, Access history and Sign out automatically (on the phone, the
 * app's own lock).
 */
object SecurityText {
    const val TITLE = "Security"
    const val ROUTE = "security"
    /** Setting up two-factor: the QR code, the first code, then the recovery codes. */
    const val SETUP_ROUTE = "security/two-factor"

    const val TWO_FACTOR = "Two-factor sign-in"
    const val SESSIONS = "Signed in now"
    const val HISTORY = "Access history"
    const val IDLE = "Sign out automatically"

    // ---- Sections (android.security): saved with the person's arrangement, so never rename one.

    const val SECTION_TWO_FACTOR = "two-factor"
    const val SECTION_SESSIONS = "sessions"
    const val SECTION_HISTORY = "history"
    const val SECTION_IDLE = "sign-out"
    /** Your own key (single sign-on accounts; a line saying why not for others). */
    const val SECTION_OWN_KEY = "own-key"

    /** Passkeys (only where this phone's Credential Manager can make and use them). */
    const val SECTION_PASSKEYS = "passkeys"

    /** The page's parts; Your own key's once its status has loaded ([ownKey]); Passkeys where the phone can ([passkeys]). */
    fun sections(ownKey: com.health.api.OwnKeyStatus? = null, passkeys: Boolean = false): List<ArrangeItem> = listOfNotNull(
        ArrangeItem(SECTION_TWO_FACTOR, TWO_FACTOR),
        ArrangeItem(SECTION_PASSKEYS, PasskeyWords.TITLE).takeIf { passkeys },
        ArrangeItem(SECTION_OWN_KEY, OwnKeyWords.TITLE).takeIf { ownKey != null },
        ArrangeItem(SECTION_SESSIONS, SESSIONS),
        ArrangeItem(SECTION_HISTORY, HISTORY),
        ArrangeItem(SECTION_IDLE, IDLE),
    )

    /** How long a note about an admin's change shows (as Settings does for a password an admin set). */
    const val NOTE_MS = 90L * 24 * 60 * 60 * 1000

    private fun date(ms: Long, zone: ZoneId): String = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH).format(Instant.ofEpochMilli(ms).atZone(zone))

    // ---- Two-factor sign-in

    /** Where it stands, in a line: "On since 3 November 2026 · 8 recovery codes left", "Off". */
    fun twoFactorLine(s: TwoFactorStatus, zone: ZoneId = ZoneId.systemDefault()): String = when {
        !s.available -> "You sign in through single sign-on, which keeps its own second step"
        s.enabled -> listOfNotNull(
            s.enabledAt?.let { "On since ${date(it, zone)}" } ?: "On",
            codesLeft(s.recoveryCodesLeft),
        ).joinToString(" · ")
        s.required -> "Off. Your server asks everyone with a password to turn it on"
        else -> "Off. A code from an app on your phone, as well as your password, keeps others out"
    }

    /** "8 recovery codes left", "1 recovery code left", "No recovery codes left". */
    fun codesLeft(n: Int): String = when (n) {
        0 -> "No recovery codes left"
        1 -> "1 recovery code left"
        else -> "$n recovery codes left"
    }

    /** Running low on recovery codes: worth making new ones. */
    fun fewCodes(s: TwoFactorStatus): Boolean = s.enabled && s.recoveryCodesLeft <= 3

    /** "An admin turned two-factor off on 3 November 2026.", for 90 days, so it's noticed. */
    fun clearedByAdmin(s: TwoFactorStatus, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? =
        s.clearedByAdminAt?.takeIf { now - it <= NOTE_MS }?.let { "An admin turned two-factor off on ${date(it, zone)}, when they set your password." }

    /** "An admin set your password on 3 November 2026.", for 90 days (a new account's). */
    fun passwordSetByAdmin(at: Long?, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? =
        at?.takeIf { now - it <= NOTE_MS }?.let { "An admin set your password on ${date(it, zone)}." }

    /** "Your password was reset on 2 December 2026, …", for 90 days after a reset an admin started. */
    fun passwordReset(at: Long?, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? =
        at?.takeIf { now - it in 0..NOTE_MS }?.let { "Your password was reset on ${date(it, zone)}, with a link an admin started. If that wasn't you, tell them." }

    /** A reset an admin started that can still be used: what happened, and that nothing's changed yet. */
    fun resetPending(p: com.health.api.PasswordResetPending?, zone: ZoneId = ZoneId.systemDefault()): String? = p?.let {
        "An admin started a password reset for you on ${date(it.startedAt, zone)}${if (it.emailed) ", and the link was emailed to you" else ""}. " +
            "Your password stays as it is unless the link is used. If you didn't ask for one, tell them."
    }

    /** You's line, true now: "Two-factor on · locks after 1 hour away". */
    fun youLine(overview: SecurityOverview?, lockMinutes: Int?, ownKey: com.health.api.OwnKeyStatus? = null): String {
        // This sign-in waits for the key: that's the news.
        if (ownKey?.unlocked == false) return KeyLock.WAITING_TITLE
        val o = overview ?: return "Two-factor sign-in, who's signed in, and the app's lock"
        val twoFactor = when {
            o.twoFactor.enabled -> "Two-factor on"
            o.twoFactor.available -> "Two-factor off"
            else -> null
        }
        val key = when {
            ownKey == null -> null
            ownKey.devices.isNotEmpty() -> OwnKeyWords.devicesWaiting(ownKey.devices.size)
            ownKey.state == com.health.api.OwnKeyState.ON -> "own key on"
            ownKey.state == com.health.api.OwnKeyState.TURNING_ON -> "own key turning on"
            else -> null
        }
        return listOfNotNull(twoFactor, key, lockWords(lockMinutes)).joinToString(" · ").replaceFirstChar { it.uppercase() }
    }

    // ---- Signed in now

    /** This phone first, then the most recently used. */
    fun sorted(sessions: List<SignInSession>): List<SignInSession> =
        sessions.sortedWith(compareByDescending<SignInSession> { it.current }.thenByDescending { it.lastSeenAt })

    /** "Pixel 8 · this phone", "Firefox on Windows". */
    fun sessionTitle(s: SignInSession): String = if (s.current) "${s.device} · this phone" else s.device

    /** "The app · active 5 min ago · signed in 3 Nov from 192.168.1.4 with a code". */
    fun sessionLine(s: SignInSession, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val kind = if (s.kind == SessionKind.APP) "The app" else "A browser"
        val active = if (s.current) "using it now" else "active ${Format.ago(s.lastSeenAt, now)}"
        val signedIn = buildString {
            append("signed in ").append(shortDate(s.createdAt, now, zone))
            s.signedInFrom?.let { append(" from ").append(it) }
            methodWords(s.method)?.let { append(" ").append(it) }
        }
        return listOf(kind, active, signedIn).joinToString(" · ")
    }

    /** How a sign-in was made, as the end of a sentence: "with a password and a code". */
    fun methodWords(method: SignInMethod?): String? = when (method) {
        SignInMethod.PASSWORD -> "with a password"
        SignInMethod.TWO_FACTOR -> "with a password and a code"
        SignInMethod.RECOVERY_CODE -> "with a recovery code"
        SignInMethod.SSO -> "through single sign-on"
        SignInMethod.ORCHESTRATOR -> "through SuperAwesomeMagicalOrchestrator"
        SignInMethod.APP_APPROVAL -> "approved from a browser"
        SignInMethod.PASSKEY -> "with a passkey"
        null -> null
    }

    private fun shortDate(ms: Long, now: Long, zone: ZoneId): String {
        val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when (day) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            else -> DateTimeFormatter.ofPattern(if (day.year == today.year) "d MMM" else "d MMM yyyy", Locale.ENGLISH).format(day)
        }
    }

    /** "Sign out everywhere else" said back: "Signed out 3 others", "Nothing else was signed in". */
    fun signedOutOthers(count: Int): String = when (count) {
        0 -> "Nothing else was signed in"
        1 -> "Signed out 1 other"
        else -> "Signed out $count others"
    }

    // ---- Access history

    /** One day of the history: its heading ("Today", "Yesterday", "Wed, 12 Nov") and what happened, newest first. */
    data class HistoryDay(val date: LocalDate, val label: String, val events: List<AccessEvent>) {
        val attention: Int get() = events.count { it.attention }
    }

    /** The history a day at a time, newest day first, each newest first. */
    fun byDay(events: List<AccessEvent>, zone: ZoneId, today: LocalDate): List<HistoryDay> =
        events.groupBy { Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() }
            .toSortedMap(compareByDescending { it })
            .map { (date, list) -> HistoryDay(date, Format.day(date, today), list.sortedByDescending { it.at }) }

    /** "9:14 AM–11:02 AM · 5 times · Pixel 8 · 192.168.1.4 · a new device". */
    fun eventLine(e: AccessEvent, zone: ZoneId): String {
        val time = Format.timeOfDay(e.at, zone) + (e.until?.takeIf { it > e.at + 60_000 }?.let { "–" + Format.timeOfDay(it, zone) } ?: "")
        return listOfNotNull(
            time,
            e.count?.takeIf { it > 1 }?.let { "$it times" },
            e.device,
            e.ip,
            "a new device".takeIf { e.newDevice },
        ).joinToString(" · ")
    }

    /** What an entry worth a look says beneath it. */
    const val WAS_IT_YOU = "Was this you?"
    const val IF_NOT = "If it wasn't, change your password and sign out everywhere else."

    /** The history's line on its card: "2 worth a look in the last 30 days", "Nothing unusual in the last 30 days". */
    fun historyNote(events: List<AccessEvent>, days: Int): String {
        val look = events.count { it.attention }
        return when (look) {
            0 -> "Nothing unusual in the last $days days"
            1 -> "1 worth a look in the last $days days"
            else -> "$look worth a look in the last $days days"
        }
    }

    /** How far back "Show more" goes next: 30, then 90, then the whole kept history. */
    fun moreDays(days: Int, kept: Int): Int? = when {
        days < 90 && kept > days -> minOf(90, kept)
        days < kept -> kept
        else -> null
    }

    // ---- Sign out automatically (on the phone, the app's lock)

    /** "1 hour", or null for off. */
    fun lockWords(minutes: Int?): String? = minutes?.let { m ->
        IdleSignOut.entries.firstOrNull { it.minutes == m }?.label?.lowercase()?.let { "locks after $it away" } ?: "locks after ${Format.minutes(m)} away"
    }

    /** The admin's limit, in a line: "Your server allows up to 1 day." */
    fun adminNote(idle: IdleSettings): String? = idle.adminMaximum?.let { max ->
        if (max == IdleSignOut.OFF) null else "Your server allows up to ${max.label.lowercase()}."
    }

    /** What the choice does, on the web and here. */
    fun idleExplained(idle: IdleSettings): String = when (val m = idle.effectiveMinutes) {
        null -> "Browsers stay signed in until you sign out (or 30 days unused). This app doesn't lock itself."
        else -> {
            val words = IdleSignOut.entries.firstOrNull { it.minutes == m }?.label?.lowercase() ?: Format.minutes(m)
            "Browsers sign out after $words unused. This app stays signed in so it can keep syncing, and locks after $words away instead: it opens with your fingerprint, face or screen lock."
        }
    }

    /** The phone has no screen lock, so the app can't lock itself. */
    const val NO_SCREEN_LOCK = "Your phone has no screen lock, so this app can't lock itself. Set up a PIN, pattern or password to turn it on."

    // ---- Recovery codes

    const val CODES_TITLE = "Your recovery codes"
    const val CODES_WHY = "Each one signs you in once if you can't use your authenticator app. Save them somewhere safe now: they won't be shown again."

    /** The codes as a note to save: what they are, where for, and the codes. */
    fun codesNote(codes: List<String>, server: String, serverName: String): String = buildString {
        append("Recovery codes for ").append(serverName.ifBlank { "SuperAwesomeMagicalHealth" })
        server.removePrefix("https://").removePrefix("http://").takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
        append("\nEach one works once, in place of a code from your authenticator app.\n\n")
        codes.forEach { append(it).append('\n') }
    }
}
