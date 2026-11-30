package com.health.server.auth

import com.health.server.util.Random
import com.health.server.util.secureEquals
import java.util.concurrent.ConcurrentHashMap

/**
 * Sign-ins in progress, kept briefly in memory: browsers on their way to the identity provider
 * and back, codes handed to the app at the end of its browser sign-in, and right passwords
 * waiting for their two-factor code (no sign-in is made until the code is checked).
 */
class PendingLogins(private val clock: () -> Long = System::currentTimeMillis) {
    data class OidcState(val nonce: String, val verifier: String, val returnTo: String, val createdAt: Long)

    data class AppCode(val userId: String, val challenge: String, val createdAt: Long)

    /** A right password, waiting for the code: whose, for the app or a browser, and how many wrong codes so far. */
    data class SecondStep(val userId: String, val app: Boolean, val deviceName: String, val createdAt: Long, val wrong: Int = 0)

    private val states = ConcurrentHashMap<String, OidcState>()
    private val codes = ConcurrentHashMap<String, AppCode>()
    private val secondSteps = ConcurrentHashMap<String, SecondStep>()

    fun startOidc(returnTo: String): Pair<String, OidcState> {
        purge()
        val state = Random.token()
        val pending = OidcState(nonce = Random.token(), verifier = Random.token(48), returnTo = returnTo, createdAt = clock())
        states[state] = pending
        return state to pending
    }

    /** The sign-in [state] belongs to, once: it can't be replayed. */
    fun finishOidc(state: String): OidcState? = states.remove(state)?.takeIf { clock() - it.createdAt < STATE_TTL_MS }

    fun issueAppCode(userId: String, challenge: String): String {
        purge()
        val code = Random.token()
        codes[code] = AppCode(userId, challenge, clock())
        return code
    }

    /** The user for [code], if [verifier] is the one its challenge was made from (PKCE). */
    fun redeemAppCode(code: String, verifier: String): String? {
        val found = codes.remove(code) ?: return null
        if (clock() - found.createdAt > CODE_TTL_MS) return null
        return found.userId.takeIf { secureEquals(OidcClient.challengeOf(verifier), found.challenge) }
    }

    /** Starts the second step of a sign-in: the token to hand back with the code, and when it expires. */
    fun startSecondStep(userId: String, app: Boolean, deviceName: String): Pair<String, Long> {
        purge()
        val token = Random.token()
        val now = clock()
        secondSteps[token] = SecondStep(userId, app, deviceName, now)
        return token to now + SECOND_STEP_TTL_MS
    }

    /** The second step [token] belongs to, while it lasts (looking doesn't use it up). */
    fun secondStep(token: String): SecondStep? = secondSteps[token]?.takeIf { clock() - it.createdAt < SECOND_STEP_TTL_MS }

    /** A wrong code: after [SECOND_STEP_TRIES] the token is dropped, and the password is needed again. */
    fun secondStepWrong(token: String) {
        secondSteps.computeIfPresent(token) { _, step -> step.copy(wrong = step.wrong + 1).takeIf { it.wrong < SECOND_STEP_TRIES } }
    }

    /** The right code: the token is used up, so it can't be used again. */
    fun finishSecondStep(token: String): SecondStep? = secondSteps.remove(token)?.takeIf { clock() - it.createdAt < SECOND_STEP_TTL_MS }

    private fun purge() {
        val now = clock()
        states.entries.removeIf { now - it.value.createdAt > STATE_TTL_MS }
        codes.entries.removeIf { now - it.value.createdAt > CODE_TTL_MS }
        secondSteps.entries.removeIf { now - it.value.createdAt > SECOND_STEP_TTL_MS }
        // Someone opening thousands of sign-ins shouldn't fill the memory, nor end everyone else's:
        // the oldest go first.
        trim(states) { it.createdAt }
        trim(codes) { it.createdAt }
        trim(secondSteps) { it.createdAt }
    }

    private fun <V> trim(map: MutableMap<String, V>, createdAt: (V) -> Long) {
        val over = map.size - MAX_PENDING
        if (over <= 0) return
        map.entries.sortedBy { createdAt(it.value) }.take(over + MAX_PENDING / 10).forEach { map.remove(it.key) }
    }

    companion object {
        /** How long a right password waits for its code. */
        const val SECOND_STEP_TTL_MS = 5L * 60 * 1000

        /** Wrong codes one second step takes before the password is needed again. */
        const val SECOND_STEP_TRIES = 5
        private const val STATE_TTL_MS = 10L * 60 * 1000
        private const val CODE_TTL_MS = 2L * 60 * 1000
        private const val MAX_PENDING = 10_000
    }
}
