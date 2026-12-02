package com.health.app.ui.security

import com.health.api.KeyDeviceRequest
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.OwnKeyProgress
import com.health.api.OwnKeyState
import com.health.api.OwnKeyStatus
import com.health.api.OwnKeyText
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.app.net.LockedException
import com.health.app.net.ServerException
import com.health.app.reminders.KeyRequestWords
import com.health.app.ui.care.CareArea
import com.health.app.ui.care.CareCards
import com.health.app.ui.care.CareData
import com.health.app.ui.care.CareParts
import com.health.app.ui.today.TodayRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class OwnKeyLogicTest {
    init {
        java.util.Locale.setDefault(java.util.Locale.US)
    }

    /** Newer Java puts a narrow space before AM/PM. */
    private fun String?.plain() = this?.replace('\u202F', ' ')
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 11, 30)
    private fun at(day: LocalDate, h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
    private val now = at(today, 15)

    private val key = "7K2M-QX4P-9TRB-HD3W-ZE8N-5VYC-JA6G-1FKS"

    // ---- The lock

    @Test
    fun `a 423 from the server is a lock, of this sign-in or of a share`() {
        assertEquals(KeyLock.Kind.SELF, KeyLock.of(LockedException(false, OwnKeyText.LOCKED)))
        assertEquals(KeyLock.Kind.SHARE, KeyLock.of(LockedException(true, OwnKeyText.LOCKED_SHARE)))
        assertEquals(KeyLock.Kind.SELF, KeyLock.of(ServerException(423, "x", fromServer = true, errorCode = "locked")))
        assertNull(KeyLock.of(ServerException(423, "The server answered HTTP 423")))
        assertNull(KeyLock.of(ServerException(500, "Oops", fromServer = true)))
        assertNull(KeyLock.of(IllegalStateException()))
        assertNull(KeyLock.of(null as Throwable?))
    }

    @Test
    fun `an error kept as its words still shows as the locked card`() {
        assertEquals(KeyLock.Kind.SELF, KeyLock.of(OwnKeyText.LOCKED))
        assertEquals(KeyLock.Kind.SHARE, KeyLock.of(OwnKeyText.LOCKED_SHARE))
        assertNull(KeyLock.of("Couldn't reach your server"))
        assertNull(KeyLock.of(null as String?))
        assertEquals(OwnKeyText.LOCKED, KeyLock.text(KeyLock.Kind.SELF))
    }

    // ---- The recovery key

    @Test
    fun `the recovery key shows in its eight groups`() {
        assertEquals(listOf("7K2M", "QX4P", "9TRB", "HD3W", "ZE8N", "5VYC", "JA6G", "1FKS"), OwnKeyWords.groups(key))
        assertEquals(8, OwnKeyWords.groups(key.replace("-", "")).size)
    }

    @Test
    fun `typed the way the server reads it`() {
        assertEquals("7K2MQX4P", OwnKeyWords.normalize(" 7k2m-qx4p "))
        assertEquals("0111", OwnKeyWords.normalize("OIlL"))
        assertEquals("01", OwnKeyWords.normalize("o i"))
        assertTrue(OwnKeyWords.unlockReady(key.lowercase()))
        assertTrue(OwnKeyWords.unlockReady(key.replace("-", " ")))
        assertFalse(OwnKeyWords.unlockReady(key.dropLast(1)))
    }

    @Test
    fun `two groups typed back`() {
        assertEquals("Type groups 3 and 7 of your recovery key, as you saved it.", OwnKeyWords.confirmAsk(listOf(3, 7)))
        assertEquals("Type group 2 of your recovery key, as you saved it.", OwnKeyWords.confirmAsk(listOf(2)))
        assertEquals("Group 3", OwnKeyWords.groupLabel(3))
        assertFalse(OwnKeyWords.confirmReady(listOf("9TRB", "JA6"), 2))
        assertTrue(OwnKeyWords.confirmReady(listOf("9trb", "ja6g"), 2))
        assertTrue(OwnKeyWords.matches(key, listOf(3, 7), listOf("9trb", "ja6g")))
        assertFalse(OwnKeyWords.matches(key, listOf(3, 7), listOf("JA6G", "9TRB")))
        assertFalse(OwnKeyWords.matches(key, listOf(3, 7), listOf("9TRB")))
        assertEquals("1FKS", OwnKeyWords.typedGroup("ifks"))
    }

    @Test
    fun `the note to save says what it is and where for`() {
        val note = OwnKeyWords.recoveryNote(key, "https://health.home.arpa", "Health at home")
        assertTrue(note.startsWith("Recovery key for Health at home (health.home.arpa)"))
        assertTrue(note.contains(key))
    }

    // ---- Where it stands

    private val on = OwnKeyStatus(available = true, state = OwnKeyState.ON, since = at(today.minusDays(27), 10), recoveryKeyAt = at(today.minusDays(27), 10))

    @Test
    fun `where it stands, in a line and a pill`() {
        val off = OwnKeyStatus(available = true)
        assertEquals("Off", OwnKeyWords.pill(off))
        assertTrue(OwnKeyWords.stateLine(off, zone).startsWith("Off."))
        assertEquals("On", OwnKeyWords.pill(on))
        assertEquals("On since 3 November 2026. Only your signed-in devices can open your data.", OwnKeyWords.stateLine(on, zone))
        assertEquals("Recovery key made 3 November 2026", OwnKeyWords.recoveryKeyLine(on, zone))
        assertEquals("Turning on", OwnKeyWords.pill(on.copy(state = OwnKeyState.TURNING_ON)))
        // Not for this account: no pill, only why.
        val password = OwnKeyStatus(available = false, unavailableReason = "Only for accounts that sign in through single sign-on.")
        assertNull(OwnKeyWords.pill(password))
        assertEquals("Only for accounts that sign in through single sign-on.", OwnKeyWords.stateLine(password, zone))
        assertNull(OwnKeyWords.summary(password))
    }

    @Test
    fun `how far re-sealing has got`() {
        assertEquals(0.4f, OwnKeyWords.fraction(OwnKeyProgress(120, 300))!!, 0.001f)
        assertNull(OwnKeyWords.fraction(OwnKeyProgress(0, 0)))
        assertNull(OwnKeyWords.fraction(null))
        assertEquals("120 of 300 done", OwnKeyWords.progressLine(OwnKeyProgress(120, 300)))
        assertEquals("1,200 of 1,200 done", OwnKeyWords.progressLine(OwnKeyProgress(1300, 1200)))
        assertEquals("Getting started", OwnKeyWords.progressLine(null))
    }

    private val firefox = KeyDeviceRequest("s2", SessionKind.WEB, "Firefox on Windows", ip = "203.0.113.5", agent = "Firefox on Windows", method = SignInMethod.SSO, at = now - 5 * 60_000)

    @Test
    fun `a device asking, said plainly`() {
        assertEquals("Firefox on Windows", OwnKeyWords.deviceTitle(firefox))
        assertEquals("A browser · from 203.0.113.5 · through single sign-on · asked 5 min ago", OwnKeyWords.deviceLine(firefox, now))
        assertEquals("A connector link", OwnKeyWords.deviceTitle(firefox.copy(device = "", kind = SessionKind.MCP)))
        assertEquals("On · 1 device waiting", OwnKeyWords.summary(on.copy(devices = listOf(firefox))))
        assertEquals(KeyLock.WAITING_TITLE, OwnKeyWords.summary(on.copy(unlocked = false)))
    }

    @Test
    fun `work waiting for a device`() {
        val s = on.copy(waiting = listOf("Medical records", "Weekly digest"), waitingSince = at(today, 9, 14))
        assertEquals("Medical records and Weekly digest, since 9:14 AM", OwnKeyWords.waitingLine(s, now, zone).plain())
        assertEquals("Reminders, since yesterday", OwnKeyWords.waitingLine(on.copy(waiting = listOf("Reminders"), waitingSince = at(today.minusDays(1), 22)), now, zone))
        assertNull(OwnKeyWords.waitingLine(on, now, zone))
        assertEquals(
            "Things that run while you're away wait for one of your devices. Each time you use one, they can run for 24 hours after.",
            OwnKeyWords.waitingNote(24),
        )
    }

    @Test
    fun `the page's sections are only those with something to say, with ids that never change`() {
        assertEquals(listOf("status", "covers"), OwnKeyWords.sections(on).map { it.id })
        assertEquals(
            listOf("status", "devices", "waiting", "covers"),
            OwnKeyWords.sections(on.copy(devices = listOf(firefox), waiting = listOf("Reminders"))).map { it.id },
        )
        assertEquals(listOf("two-factor", "sessions", "history", "sign-out"), SecurityText.sections().map { it.id })
        assertEquals(listOf("two-factor", "own-key", "sessions", "history", "sign-out"), SecurityText.sections(on).map { it.id })
    }

    @Test
    fun `the trade-offs come before turning it on`() {
        assertEquals(OwnKeyText.TRADE_OFFS, OwnKeyWords.tradeOffs(null))
        assertEquals(listOf("One"), OwnKeyWords.tradeOffs(listOf("One")))
    }

    @Test
    fun `You's line says when this device waits, or devices ask`() {
        assertEquals(KeyLock.WAITING_TITLE, SecurityText.youLine(null, null, on.copy(unlocked = false)))
        val overview = com.health.api.SecurityOverview(
            twoFactor = com.health.api.TwoFactorStatus(available = false, enabled = false),
            idle = com.health.api.IdleSettings(effectiveMinutes = null),
            disclaimer = com.health.api.DisclaimerStatus(),
        )
        assertEquals("Own key on", SecurityText.youLine(overview, null, on))
        assertEquals("1 device waiting", SecurityText.youLine(overview, null, on.copy(devices = listOf(firefox))))
    }

    // ---- Notifications, Today and Care

    @Test
    fun `each new device is told of once`() {
        val other = firefox.copy(id = "s3")
        assertEquals(listOf(firefox, other), KeyRequestWords.toTell(listOf(firefox, other), emptySet()))
        assertEquals(listOf(other), KeyRequestWords.toTell(listOf(firefox, other), setOf("s2")))
        assertEquals(listOf("a", "s2"), KeyRequestWords.remember(listOf("a"), listOf("s2", "a")).sorted())
        assertEquals(KeyRequestWords.KEEP, KeyRequestWords.remember((1..150).map { "$it" }, listOf("x")).size)
        assertEquals("Firefox on Windows, from 203.0.113.5. Approve it only if it's you.", KeyRequestWords.text(firefox))
        // What a locked screen shows names nothing.
        assertEquals("A new device is asking for your key", KeyRequestWords.TITLE)
        assertFalse(KeyRequestWords.PRIVATE_TEXT.contains("Firefox"))
    }

    @Test
    fun `Today's Right now opens Your own key, and the banner stands for the locked item`() {
        val approve = NowItem("key-request:s2", NowKind.ACCOUNT, "A new sign-in is waiting for your key", action = NowAction("Look", NowAction.KEY_APPROVE, mapOf("requestId" to "s2")))
        assertEquals(OwnKeyWords.ROUTE, TodayRows.route(approve, emptySet(), "2026-11-30"))
        val waiting = NowItem(TodayRows.KEY_LOCKED, NowKind.ACCOUNT, "This device is waiting for your key", action = NowAction("Unlock", NowAction.SECURITY_OPEN))
        assertEquals(OwnKeyWords.ROUTE, TodayRows.route(waiting, emptySet(), "2026-11-30"))
        assertEquals(listOf(approve), TodayRows.now(listOf(waiting, approve)))
        assertTrue(TodayRows.lockedDay(viewing = true).contains("their own key"))
    }

    @Test
    fun `a Care card whose part is locked says so, never nothing`() {
        val ctx = com.health.app.ui.care.CareContext(
            now = now, zone = zone, today = today, modules = setOf(com.health.api.Module.MEDICATIONS), fields = com.health.api.Fields.DEFAULTS,
            foodNumbers = true, viewing = false, photosLocked = false, meditation = false, claims = false, clock = { _ -> "" },
        )
        val parts = CareParts.of(CareArea.MEDICATIONS, ctx)
        val card = CareCards.card(CareArea.MEDICATIONS, CareData(), ctx, locked = parts)
        assertEquals(listOf("Locked"), card.lines)
    }
}
