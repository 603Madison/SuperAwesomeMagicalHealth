package com.health.app.ui.security

import com.health.api.AccessEvent
import com.health.api.AccessKind
import com.health.api.IdleSettings
import com.health.api.IdleSignOut
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.SignInSession
import com.health.api.TwoFactorStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** You › Security in words: two-factor, who's signed in, the history a day at a time, and the app's lock. */
class SecurityLogicTest {
    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 11, 30)
    private fun at(day: LocalDate, hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    private val now = at(today, 15)

    private fun event(id: String, at: Long, attention: Boolean = false, kind: AccessKind = AccessKind.SIGN_IN) =
        AccessEvent(id, at, kind, "Signed in with a password and a code", device = "Pixel 8", ip = "192.168.1.4", attention = attention)

    @Test
    fun `the history is grouped by day, newest first, each newest first`() {
        val events = listOf(
            event("a", at(today, 9)),
            event("b", at(today, 14), attention = true),
            event("c", at(today.minusDays(1), 22)),
            event("d", at(today.minusDays(4), 8)),
        )
        val days = SecurityText.byDay(events.shuffled(), zone, today)
        assertEquals(listOf("Today", "Yesterday", "Thu, 26 Nov"), days.map { it.label })
        assertEquals(listOf("b", "a"), days[0].events.map { it.id })
        assertEquals(1, days[0].attention)
        assertEquals(0, days[1].attention)
        // Late at night in New York is still that day there, whatever the phone's zone.
        assertEquals(today.minusDays(1), days[1].date)
        assertEquals("1 worth a look in the last 30 days", SecurityText.historyNote(events, 30))
        assertEquals("Nothing unusual in the last 30 days", SecurityText.historyNote(events.filterNot { it.attention }, 30))
    }

    @Test
    fun `an entry's line says when, how often, from what and where`() {
        val e = event("a", at(today, 9, 14)).copy(until = at(today, 11, 2), count = 5, newDevice = true)
        assertEquals("9:14 AM–11:02 AM · 5 times · Pixel 8 · 192.168.1.4 · a new device", SecurityText.eventLine(e, zone).plain())
        assertEquals("9:14 AM · Pixel 8 · 192.168.1.4", SecurityText.eventLine(event("b", at(today, 9, 14)), zone).plain())
    }

    @Test
    fun `show more goes to 90 days, then all that's kept`() {
        assertEquals(90, SecurityText.moreDays(30, 400))
        assertEquals(400, SecurityText.moreDays(90, 400))
        assertNull(SecurityText.moreDays(400, 400))
        assertEquals(60, SecurityText.moreDays(30, 60))
    }

    @Test
    fun `two-factor in a line`() {
        val on = TwoFactorStatus(available = true, enabled = true, enabledAt = at(LocalDate.of(2026, 11, 3), 10), recoveryCodesLeft = 8)
        assertEquals("On since 3 November 2026 · 8 recovery codes left", SecurityText.twoFactorLine(on, zone))
        assertEquals("1 recovery code left", SecurityText.codesLeft(1))
        assertTrue(SecurityText.fewCodes(on.copy(recoveryCodesLeft = 2)))
        assertFalse(SecurityText.fewCodes(on))
        assertTrue(SecurityText.twoFactorLine(TwoFactorStatus(available = true, enabled = false, required = true), zone).contains("asks everyone"))
        assertTrue(SecurityText.twoFactorLine(TwoFactorStatus(available = false, enabled = false), zone).contains("single sign-on"))
        // An admin's change is told for 90 days.
        val cleared = TwoFactorStatus(available = true, enabled = false, clearedByAdminAt = now - 86_400_000L)
        assertEquals("An admin turned two-factor off on 29 November 2026, when they set your password.", SecurityText.clearedByAdmin(cleared, now, zone))
        assertNull(SecurityText.clearedByAdmin(cleared.copy(clearedByAdminAt = now - 100L * 86_400_000L), now, zone))
        assertEquals("An admin set your password on 29 November 2026.", SecurityText.passwordSetByAdmin(now - 86_400_000L, now, zone))
    }

    @Test
    fun `this phone first, then the most recently used`() {
        val phone = SignInSession("1", SessionKind.APP, "Pixel 8", createdAt = at(today, 8), lastSeenAt = at(today, 9), expiresAt = 0, current = true, method = SignInMethod.TWO_FACTOR)
        val browser = SignInSession("2", SessionKind.WEB, "Firefox on Windows", createdAt = at(LocalDate.of(2026, 11, 3), 8), lastSeenAt = now - 5 * 60_000, expiresAt = 0, signedInFrom = "192.168.1.20", method = SignInMethod.PASSWORD)
        val old = browser.copy(id = "3", device = "Safari on iPad", lastSeenAt = now - 3 * 86_400_000L)
        assertEquals(listOf("1", "2", "3"), SecurityText.sorted(listOf(old, browser, phone)).map { it.id })
        assertEquals("Pixel 8 · this phone", SecurityText.sessionTitle(phone))
        assertEquals("A browser · active 5 min ago · signed in 3 Nov from 192.168.1.20 with a password", SecurityText.sessionLine(browser, now, zone))
        assertEquals("The app · using it now · signed in today with a password and a code", SecurityText.sessionLine(phone, now, zone))
        assertEquals("Signed out 3 others", SecurityText.signedOutOthers(3))
        assertEquals("Nothing else was signed in", SecurityText.signedOutOthers(0))
    }

    @Test
    fun `signing out automatically, and the app's lock`() {
        assertEquals("locks after 1 hour away", SecurityText.lockWords(60))
        assertNull(SecurityText.lockWords(null))
        val hour = IdleSettings(IdleSignOut.HOUR_1, 60, adminMaximum = IdleSignOut.DAY_1)
        assertEquals("Your server allows up to 1 day.", SecurityText.adminNote(hour))
        assertNull(SecurityText.adminNote(hour.copy(adminMaximum = null)))
        assertTrue(SecurityText.idleExplained(hour).contains("locks after 1 hour away"))
        assertTrue(SecurityText.idleExplained(IdleSettings(IdleSignOut.OFF, null)).contains("doesn't lock"))
        assertEquals("Two-factor on · locks after 1 week away", SecurityText.youLine(com.health.api.SecurityOverview(TwoFactorStatus(true, true), IdleSettings(), com.health.api.DisclaimerStatus()), 10080))
    }

    @Test
    fun `the recovery codes as a note to save`() {
        val note = SecurityText.codesNote(listOf("abcde-fghjk", "mnpqr-stuvw"), "https://health.home.arpa", "Health at home")
        assertTrue(note.startsWith("Recovery codes for Health at home (health.home.arpa)"))
        assertTrue(note.contains("abcde-fghjk\nmnpqr-stuvw\n"))
    }

    @Test
    fun `the QR code is drawn here, a square with its three corner marks`() {
        val rows = Qr.modules("otpauth://totp/Health:maddie?secret=JBSWY3DPEHPK3PXP&issuer=Health")
        val n = rows.size
        assertTrue(n >= 21)
        assertTrue(rows.all { it.size == n })
        // Each corner mark's outer ring is dark.
        listOf(0 to 0, n - 7 to 0, 0 to n - 7).forEach { (x, y) ->
            (0 until 7).forEach { i ->
                assertTrue(rows[y][x + i])
                assertTrue(rows[y + i][x])
            }
        }
        assertEquals("JBSW Y3DP EHPK 3PXP", SetupText.grouped("JBSWY3DPEHPK3PXP"))
    }
}

/** Times as the phone writes them, with its narrow spaces made plain. */
private fun String.plain() = replace("\u202F", " ").replace("\u00A0", " ")
