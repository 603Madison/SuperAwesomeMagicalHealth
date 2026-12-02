package com.health.app.ui.security

import com.health.api.KeyDeviceRequest
import com.health.api.OwnKeyProgress
import com.health.api.OwnKeyState
import com.health.api.OwnKeyStatus
import com.health.api.OwnKeyText
import com.health.api.SessionKind
import com.health.app.net.LockedException
import com.health.app.net.ServerException
import com.health.app.ui.Format
import com.health.app.ui.components.ArrangeItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * You › Security › Your own key (docs/API.md, "Your own key"), worked out without drawing anything
 * so it can be tested; OwnKeyScreen.kt draws it. Single sign-on accounts can lock their sealed data
 * with a key only their signed-in devices hold: turning it on (the trade-offs, the recovery key
 * shown once and two of its groups typed back), how far re-sealing has got, a new recovery key,
 * turning it off, devices waiting for approval, and background work waiting for a device.
 */

/** Whether something couldn't open because it's locked with someone's own key (423), and the words for it. */
object KeyLock {
    enum class Kind {
        /** This sign-in doesn't have the person's own key yet. */
        SELF,
        /** A share's owner locked theirs with their own key, and the viewer has none. */
        SHARE,
    }

    /** The kind of lock [e] is, or null when it's something else. */
    fun of(e: Throwable?): Kind? = when {
        e is LockedException -> if (e.share) Kind.SHARE else Kind.SELF
        e is ServerException && e.code == 423 && e.errorCode == LockedException.LOCKED -> Kind.SELF
        e is ServerException && e.code == 423 && e.errorCode == LockedException.LOCKED_SHARE -> Kind.SHARE
        else -> null
    }

    /**
     * The kind of lock a screen's error line is: the server's words for it are [OwnKeyText.LOCKED]
     * and [OwnKeyText.LOCKED_SHARE], so an error kept as text (most screens keep `e.message`) still
     * shows as the locked card, never as a problem.
     */
    fun of(message: String?): Kind? = when (message?.trim()) {
        OwnKeyText.LOCKED -> Kind.SELF
        OwnKeyText.LOCKED_SHARE -> Kind.SHARE
        else -> null
    }

    /** What shows in place of what's locked. */
    fun text(kind: Kind): String = when (kind) {
        Kind.SELF -> OwnKeyText.LOCKED
        Kind.SHARE -> OwnKeyText.LOCKED_SHARE
    }

    /** The locked sign-in's card and banner: what's going on, and the two ways out. */
    const val WAITING_TITLE = "This device is waiting for your key"
    const val WAITING = "Approve it from a signed-in device, or enter your recovery key. Until then, what's locked stays hidden here."
}

object OwnKeyWords {
    const val TITLE = "Your own key"
    const val ROUTE = "security/key"

    /** The one-time offer, after the first-run notice. */
    const val OFFER_TITLE = "Lock your data with your own key?"
    const val OFFER_BODY = "Your diary, medications and records can be locked with a key only your signed-in devices hold, so even an admin can't open them. " +
        "You can turn it on or off any time in Security."

    const val RECOVERY_TITLE = "Your recovery key"
    const val RECOVERY_WHY = "It's the only way back in if you lose every signed-in device. Save it somewhere safe now: it won't be shown again."
    const val NEW_RECOVERY_WHY = "Once you confirm it, it replaces your old one, which stops working. Save it somewhere safe now: it won't be shown again."
    const val CONFIRM_TITLE = "Type back two groups"
    const val WRONG_GROUPS = "Those don't match. Check your saved key and try again."
    const val EXPIRED = "That took a while, so it's started again with a new recovery key. Save this one instead."

    /** "Turn off" asked: what happens. */
    const val OFF_TITLE = "Turn off your own key?"
    const val OFF_BODY = "Your data goes back under the server's key, as for everyone else. New devices won't need approving, and your recovery key stops being needed."

    const val WAITING_WORK_NOTE_PREFIX = "Things that run while you're away wait for one of your devices."

    // ---- Sections (android.ownKey): saved with the person's arrangement, so never rename one.

    const val SECTION_STATUS = "status"
    const val SECTION_DEVICES = "devices"
    const val SECTION_WAITING = "waiting"
    const val SECTION_COVERS = "covers"

    fun sections(status: OwnKeyStatus?): List<ArrangeItem> = listOfNotNull(
        ArrangeItem(SECTION_STATUS, TITLE),
        ArrangeItem(SECTION_DEVICES, DEVICES).takeIf { status?.devices.orEmpty().isNotEmpty() },
        ArrangeItem(SECTION_WAITING, WAITING_WORK).takeIf { status?.waiting.orEmpty().isNotEmpty() },
        ArrangeItem(SECTION_COVERS, COVERS),
    )

    const val DEVICES = "Waiting for your key"
    const val WAITING_WORK = "Waiting for one of your devices"
    const val COVERS = "What it covers"

    private fun date(ms: Long, zone: ZoneId): String = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH).format(Instant.ofEpochMilli(ms).atZone(zone))

    /** The status pill: "On", "Off", "Turning on", "Turning off"; null where it isn't offered. */
    fun pill(s: OwnKeyStatus?): String? = when {
        s == null -> null
        !s.available && s.state == OwnKeyState.OFF -> null
        s.state == OwnKeyState.ON -> "On"
        s.state == OwnKeyState.TURNING_ON -> "Turning on"
        s.state == OwnKeyState.TURNING_OFF -> "Turning off"
        else -> "Off"
    }

    /** Where it stands, in a line. */
    fun stateLine(s: OwnKeyStatus, zone: ZoneId = ZoneId.systemDefault()): String = when (s.state) {
        OwnKeyState.OFF -> if (s.available) "Off. Your data is locked with the server's key, as for everyone." else s.unavailableReason ?: "Not available for this account."
        OwnKeyState.TURNING_ON -> "Turning on: your data is being locked with your key."
        OwnKeyState.TURNING_OFF -> "Turning off: your data is going back under the server's key."
        OwnKeyState.ON -> s.since?.let { "On since ${date(it, zone)}. Only your signed-in devices can open your data." } ?: "On. Only your signed-in devices can open your data."
    }

    /** How far re-sealing has got, 0–1; null when nothing's moving or there's nothing to count. */
    fun fraction(p: OwnKeyProgress?): Float? = p?.takeIf { it.total > 0 }?.let { (it.done.toFloat() / it.total).coerceIn(0f, 1f) }

    /** "120 of 300 done", or "Getting started" before there's a count. */
    fun progressLine(p: OwnKeyProgress?): String = when {
        p == null || p.total <= 0 -> "Getting started"
        else -> "${Format.number(p.done.coerceAtMost(p.total))} of ${Format.number(p.total)} done"
    }

    /** "Recovery key made 3 November 2026". */
    fun recoveryKeyLine(s: OwnKeyStatus, zone: ZoneId = ZoneId.systemDefault()): String? =
        s.recoveryKeyAt?.takeIf { s.state == OwnKeyState.ON }?.let { "Recovery key made ${date(it, zone)}" }

    /** Security's line for the key, and You's: "On · 1 device waiting"; null where it isn't offered. */
    fun summary(s: OwnKeyStatus?): String? {
        val pill = pill(s) ?: return null
        if (s?.unlocked == false) return KeyLock.WAITING_TITLE
        val waiting = s?.devices?.size ?: 0
        return listOfNotNull(pill, devicesWaiting(waiting)).joinToString(" · ")
    }

    /** "1 device waiting", "2 devices waiting", or null for none. */
    fun devicesWaiting(n: Int): String? = when (n) {
        0 -> null
        1 -> "1 device waiting"
        else -> "$n devices waiting"
    }

    // ---- The recovery key: eight groups of four, Crockford base32

    /** The key's groups, as shown: "7K2M-…" split at its dashes (or every four letters). */
    fun groups(recoveryKey: String): List<String> {
        val parts = recoveryKey.trim().split('-', ' ').filter { it.isNotBlank() }
        return if (parts.size > 1) parts else normalize(recoveryKey).chunked(4)
    }

    /** As the server reads one: case, spaces and dashes don't matter, and O, I and L are read as 0, 1 and 1. */
    fun normalize(input: String): String = input.uppercase(Locale.ROOT).filter { it.isLetterOrDigit() }
        .map { when (it) { 'O' -> '0'; 'I', 'L' -> '1'; else -> it } }.joinToString("")

    /** A recovery key typed in is whole: 32 letters and digits (160 bits). */
    fun unlockReady(input: String): Boolean = normalize(input).length == 32

    /** "Group 3". */
    fun groupLabel(n: Int): String = "Group $n"

    /** "Type groups 3 and 7 of your recovery key, as you saved it." */
    fun confirmAsk(groups: List<Int>): String = when (groups.size) {
        0 -> "Type back your recovery key."
        1 -> "Type group ${groups[0]} of your recovery key, as you saved it."
        else -> "Type groups ${groups.dropLast(1).joinToString(", ")} and ${groups.last()} of your recovery key, as you saved it."
    }

    /** A group typed back, as sent: four letters and digits, read the server's way. */
    fun typedGroup(input: String): String = normalize(input).take(4)

    /** Every group asked for has four letters or digits typed. */
    fun confirmReady(typed: List<String>, asked: Int): Boolean = typed.size == asked && typed.all { typedGroup(it).length == 4 }

    /** Whether [typed] matches the shown key's groups (checked here first, so a slip is caught before it's sent). */
    fun matches(recoveryKey: String, asked: List<Int>, typed: List<String>): Boolean {
        val all = groups(recoveryKey).map(::normalize)
        return asked.size == typed.size && asked.zip(typed).all { (n, t) -> all.getOrNull(n - 1) == typedGroup(t) }
    }

    /** The recovery key as a note to save: what it is, where for, and the key. */
    fun recoveryNote(recoveryKey: String, server: String, serverName: String): String = buildString {
        append("Recovery key for ").append(serverName.ifBlank { "SuperAwesomeMagicalHealth" })
        server.removePrefix("https://").removePrefix("http://").takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
        append("\nIt unlocks your data on a new device if you can't approve it from one already signed in. Keep it private.\n\n")
        append(recoveryKey.trim()).append('\n')
    }

    // ---- Devices waiting for the key

    /** "Firefox on Windows", or what kind of sign-in it is. */
    fun deviceTitle(d: KeyDeviceRequest): String = d.device.ifBlank { kindWords(d.kind) }

    /** "A browser · from 203.0.113.5 · through single sign-on · asked 5 min ago". */
    fun deviceLine(d: KeyDeviceRequest, now: Long): String = listOfNotNull(
        kindWords(d.kind),
        d.agent?.takeIf { it.isNotBlank() && it != d.device },
        d.ip?.let { "from $it" },
        SecurityText.methodWords(d.method),
        "asked ${Format.ago(d.at, now)}",
    ).joinToString(" · ")

    fun kindWords(kind: SessionKind): String = when (kind) {
        SessionKind.WEB -> "A browser"
        SessionKind.APP -> "The app"
        SessionKind.UPLOAD -> "An upload key"
        SessionKind.MCP, SessionKind.MCP_WRITE, SessionKind.MCP_ALL -> "A connector link"
        SessionKind.INTEGRATION -> "Home Assistant"
        SessionKind.WATCH -> "A watch key"
    }

    const val APPROVE_HINT = "Approve it only if it's you. Not me signs it out."

    // ---- Background work waiting for a device

    /** "Medical records and Weekly digest, since 9:14 AM". */
    fun waitingLine(s: OwnKeyStatus, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? {
        if (s.waiting.isEmpty()) return null
        val what = when (s.waiting.size) {
            1 -> s.waiting[0]
            else -> s.waiting.dropLast(1).joinToString(", ") + " and " + s.waiting.last()
        }
        val since = s.waitingSince?.let { at ->
            val day = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val d = Format.day(day, today)
            when {
                day == today -> "since ${Format.timeOfDay(at, zone)}"
                d == "Yesterday" -> "since yesterday"
                else -> "since $d"
            }
        }
        return listOfNotNull(what, since).joinToString(", ")
    }

    /** "Things that run while you're away wait for one of your devices. Each time you use one, they can run for 24 hours after." */
    fun waitingNote(cacheHours: Int): String =
        "$WAITING_WORK_NOTE_PREFIX Each time you use one, they can run for ${hours(cacheHours)} after."

    private fun hours(h: Int): String = if (h == 1) "an hour" else "$h hours"

    /** The trade-offs to read before turning it on (the setup's own, or the shared list). */
    fun tradeOffs(fromSetup: List<String>?): List<String> = fromSetup?.takeIf { it.isNotEmpty() } ?: OwnKeyText.TRADE_OFFS
}
