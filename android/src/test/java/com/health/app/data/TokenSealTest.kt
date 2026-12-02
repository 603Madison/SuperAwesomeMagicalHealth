package com.health.app.data

import android.app.Application
import com.health.api.User
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The sign-in token kept sealed by the phone's keystore. The test phone has no keystore: there the
 * token is kept as before, so nobody is ever signed out by the sealing itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TokenSealTest {
    @Test
    fun `without a keystore the token is kept as it was, and a sealed one that can't be opened reads as signed out`() {
        val token = "AbCdEf0123456789_-AbCdEf0123456789_-abcdef"
        val kept = TokenSeal.seal(token)
        assertEquals(token, kept)
        assertFalse(TokenSeal.isSealed(kept))
        assertEquals(token, TokenSeal.open(kept))
        assertTrue(TokenSeal.isSealed("ks1:AAAA"))
        assertNull(TokenSeal.open("ks1:bm90IHNlYWxlZCBoZXJl"))
    }

    @Test
    fun `signing in keeps the token readable, and sealing an old one changes nothing it can't`() = runBlocking {
        val prefs = Prefs(RuntimeEnvironment.getApplication())
        val user = User("u1", "maddie", "Maddie", com.health.api.Role.USER, createdAt = 0)
        prefs.signIn("https://health.example", "token-0123456789-abcdefghij", user, "Health")
        assertEquals("token-0123456789-abcdefghij", prefs.current().token)
        prefs.sealToken()
        assertEquals("token-0123456789-abcdefghij", prefs.current().token)
        assertTrue(prefs.current().signedIn)
        prefs.signOut()
        assertNull(prefs.current().token)
    }
}
