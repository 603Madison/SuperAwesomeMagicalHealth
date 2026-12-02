package com.health.app.ui.security

import com.health.api.AuthConfig
import com.health.api.Passkey
import com.health.api.PasskeyList
import com.health.app.net.ServerException
import com.health.app.net.answerObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Passkeys on the phone (PasskeyLogic.kt): when they're offered, each one's line, refusals in words. */
class PasskeyLogicTest {
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 11, 30)
    private fun at(day: LocalDate, h: Int = 12) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
    private val now = at(today, 15)

    @Test
    fun `offered only where the server and the phone both can`() {
        val config = AuthConfig("Health", "0.18.0", localLogin = true, passkeyRpId = "health.example.com")
        assertTrue(PasskeyWords.offered(config, phoneCan = true))
        assertFalse(PasskeyWords.offered(config, phoneCan = false))
        assertFalse(PasskeyWords.offered(config.copy(passkeyRpId = null), phoneCan = true))
        assertFalse(PasskeyWords.offered(config.copy(localLogin = false), phoneCan = true))
        assertFalse(PasskeyWords.offered(null, phoneCan = true))
        // You › Security's card: only where the phone can.
        assertEquals(listOf("two-factor", "passkeys", "sessions", "history", "sign-out"), SecurityText.sections(passkeys = PasskeyWords.shown(true)).map { it.id })
        assertEquals(listOf("two-factor", "sessions", "history", "sign-out"), SecurityText.sections(passkeys = PasskeyWords.shown(false)).map { it.id })
    }

    @Test
    fun `each passkey's line`() {
        val synced = Passkey("1", "Pixel", createdAt = at(today.minusDays(8)), lastUsedAt = at(today, 9), transports = listOf("hybrid", "internal"), synced = true)
        assertEquals("Synced passkey · added 22 Nov · used today", PasskeyWords.line(synced, now, zone))
        val key = Passkey("2", "YubiKey", createdAt = at(LocalDate.of(2025, 6, 1)), transports = listOf("usb", "nfc"))
        assertEquals("Security key · added 1 Jun 2025 · not used yet", PasskeyWords.line(key, now, zone))
        assertEquals("On one device", PasskeyWords.kind(Passkey("3", "Phone", createdAt = 0, transports = listOf("internal"))))
        assertEquals("used yesterday", PasskeyWords.line(synced.copy(lastUsedAt = at(today.minusDays(1))), now, zone).substringAfterLast(" · "))
    }

    @Test
    fun `confirming lasts a while, and a name comes from the phone`() {
        assertTrue(PasskeyWords.stillConfirmed(PasskeyList(true, confirmedUntil = now + 5 * 60_000), now))
        assertFalse(PasskeyWords.stillConfirmed(PasskeyList(true, confirmedUntil = now + 30_000), now))
        assertFalse(PasskeyWords.stillConfirmed(PasskeyList(true), now))
        assertFalse(PasskeyWords.stillConfirmed(null, now))
        assertEquals("Google Pixel 8", PasskeyWords.suggestedName("google", "Pixel 8"))
        assertEquals("Android phone", PasskeyWords.suggestedName(null, " "))
    }

    @Test
    fun `refusals in plain words`() {
        assertTrue(PasskeyWords.passkeyNeeded(ServerException(401, "Use your passkey", fromServer = true, errorCode = "passkey_needed")))
        assertFalse(PasskeyWords.passkeyNeeded(ServerException(401, "Wrong username or password", fromServer = true)))
        assertTrue(PasskeyWords.confirmFirst(ServerException(403, "Confirm", fromServer = true, errorCode = "confirm_first")))
        assertFalse(PasskeyWords.confirmFirst(IllegalStateException()))
        assertEquals(PasskeyWords.ALREADY, PasskeyWords.domError("androidx.credentials.TYPE_INVALID_STATE_ERROR", adding = true, null))
        assertEquals(PasskeyWords.NOT_LINKED, PasskeyWords.domError("androidx.credentials.TYPE_SECURITY_ERROR", adding = false, null))
        assertEquals(PasskeyWords.DIDNT_WORK, PasskeyWords.domError("androidx.credentials.TYPE_NOT_ALLOWED_ERROR", adding = false, null))
        assertEquals("Odd", PasskeyWords.domError("androidx.credentials.TYPE_UNKNOWN_ERROR", adding = false, "Odd"))
    }

    @Test
    fun `the phone's answer goes to the server as it is`() {
        val answer = answerObject("""{"id":"AQ","rawId":"AQ","type":"public-key","response":{"clientDataJSON":"e30"}}""")
        assertEquals("AQ", answer["id"]!!.jsonPrimitive.content)
        assertEquals("e30", answer["response"]!!.jsonObject["clientDataJSON"]!!.jsonPrimitive.content)
    }
}
