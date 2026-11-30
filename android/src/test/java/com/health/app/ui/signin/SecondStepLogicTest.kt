package com.health.app.ui.signin

import com.health.api.SecondStepMethod
import com.health.app.net.ServerException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The second step of a password sign-in: what the server's 401 asks for, the code as typed, and every way it can go. */
class SecondStepLogicTest {
    private val needed = """{"error":"Enter the 6-digit code from your authenticator app.","secondStep":{"token":"tok","expiresAt":300000,"methods":["TOTP","RECOVERY_CODE"]}}"""

    @Test
    fun `a 401 with a second step asks for a code, and any other refusal doesn't`() {
        val step = SecondStepLogic.secondStep(ServerException(401, "Enter the 6-digit code", fromServer = true, body = needed))
        assertEquals("tok", step?.token)
        assertEquals(300_000L, step?.expiresAt)
        assertTrue(SecondStepLogic.takesRecovery(step!!))
        assertFalse(SecondStepLogic.takesRecovery(step.copy(methods = listOf(SecondStepMethod.TOTP))))
        // A wrong password: the server's own 401 without a second step.
        assertNull(SecondStepLogic.secondStep(ServerException(401, "Wrong username or password", fromServer = true, body = """{"error":"Wrong username or password"}""")))
        // A proxy's 401 (no JSON), or another code.
        assertNull(SecondStepLogic.secondStep(ServerException(401, "The server answered HTTP 401")))
        assertNull(SecondStepLogic.secondStep(ServerException(400, "x", fromServer = true, body = needed)))
    }

    @Test
    fun `each refusal of a code means something different`() {
        val wrong = ServerException(400, "That code didn't work", fromServer = true)
        assertEquals(SecondStepLogic.Outcome.TRY_AGAIN, SecondStepLogic.outcome(wrong))
        assertEquals("That code didn't work", SecondStepLogic.message(wrong))
        assertEquals(SecondStepLogic.WRONG, SecondStepLogic.message(ServerException(400, "The server answered HTTP 400")))

        val expired = ServerException(401, "That sign-in timed out. Enter your password again.", fromServer = true)
        assertEquals(SecondStepLogic.Outcome.START_AGAIN, SecondStepLogic.outcome(expired))
        assertEquals(SecondStepLogic.EXPIRED, SecondStepLogic.message(ServerException(401, "The server answered HTTP 401")))

        assertEquals(SecondStepLogic.Outcome.WAIT, SecondStepLogic.outcome(ServerException(429, "Too many tries", fromServer = true)))
        assertEquals(SecondStepLogic.WAIT, SecondStepLogic.message(ServerException(429, "The server answered HTTP 429")))

        val offline = ServerException(0, "Can't reach the server (timeout)")
        assertEquals(SecondStepLogic.Outcome.OTHER, SecondStepLogic.outcome(offline))
        assertEquals("Can't reach the server (timeout)", SecondStepLogic.message(offline))
        assertEquals(SecondStepLogic.Outcome.OTHER, SecondStepLogic.outcome(IllegalStateException("x")))
    }

    @Test
    fun `codes as typed`() {
        assertEquals("123456", SecondStepLogic.clean("123 456", recovery = false))
        assertTrue(SecondStepLogic.ready("123 456", recovery = false))
        assertFalse(SecondStepLogic.ready("12345", recovery = false))
        assertEquals("123456", SecondStepLogic.typed("12a3456789", recovery = false))
        // Recovery codes: any case, hyphen or not.
        assertTrue(SecondStepLogic.ready("ABCDE-FGHJK", recovery = true))
        assertTrue(SecondStepLogic.ready("abcdefghjk", recovery = true))
        assertFalse(SecondStepLogic.ready("abcde", recovery = true))
        assertEquals("abcde-fghjk", SecondStepLogic.clean("  abcde-fghjk ", recovery = true))
        assertEquals("abcde-fghjk", SecondStepLogic.typed("abcde-fghjk!", recovery = true))
    }

    @Test
    fun `the step runs out after its five minutes`() {
        val step = SecondStepLogic.secondStep(ServerException(401, "x", fromServer = true, body = needed))!!
        assertFalse(SecondStepLogic.expired(step, 299_999))
        assertTrue(SecondStepLogic.expired(step, 300_000))
    }
}
