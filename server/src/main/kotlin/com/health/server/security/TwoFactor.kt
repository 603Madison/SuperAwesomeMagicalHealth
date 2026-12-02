package com.health.server.security

import com.health.api.RecoveryCodes
import com.health.api.SignInMethod
import com.health.api.TwoFactorSetup
import com.health.api.TwoFactorStatus
import com.health.api.User
import com.health.server.ApiError
import com.health.server.auth.UserStore
import com.health.server.modules.UserSettingsStore
import com.health.server.util.Random
import com.health.server.util.hex
import com.health.server.util.sha256
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Two-factor sign-in for accounts with a password (single sign-on relies on its provider): an
 * authenticator app's codes ([Totp]), and ten one-time recovery codes. The secret is sealed in the
 * person's settings (`security.twoFactor`), the recovery codes only as hashes inside it; nothing
 * ever sends the secret back after setup, admins included. `users.two_factor_at` says it's on.
 */
class TwoFactorService(
    private val users: UserStore,
    private val settings: UserSettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What's kept, sealed: the secret (base32), the last step used, the recovery codes' hashes, a setup waiting for its first code. */
    @Serializable
    data class State(
        val secret: String? = null,
        val enabledAt: Long? = null,
        val lastStep: Long = Long.MIN_VALUE,
        val recovery: List<String> = emptyList(),
        val pendingSecret: String? = null,
        val pendingAt: Long? = null,
    )

    /** One check at a time, so a code can't be used twice by two requests at the same moment. */
    private val lock = Mutex()

    private suspend fun state(userId: String): State = settings.get(userId, KEY, State.serializer()) ?: State()

    private suspend fun save(userId: String, state: State) {
        if (state.secret == null && state.pendingSecret == null) settings.delete(userId, KEY) else settings.put(userId, KEY, state, State.serializer())
    }

    /** Whether [user] can use two-factor here: they sign in with a password. */
    fun available(user: User): Boolean = user.hasPassword

    suspend fun status(user: User, required: Boolean): TwoFactorStatus {
        val state = state(user.id)
        val on = user.twoFactor && state.secret != null
        return TwoFactorStatus(
            available = available(user),
            enabled = on,
            enabledAt = state.enabledAt.takeIf { on },
            recoveryCodesLeft = if (on) state.recovery.size else 0,
            required = required && available(user),
            clearedByAdminAt = user.twoFactorClearedByAdminAt,
        )
    }

    /** A new secret to add to an authenticator app; nothing changes until [confirm]. */
    suspend fun startSetup(user: User, issuer: String): TwoFactorSetup = lock.withLock {
        if (!available(user)) throw ApiError.badRequest("This account signs in through single sign-on, which has its own two-factor")
        val state = state(user.id)
        if (user.twoFactor && state.secret != null) throw ApiError.conflict("Two-factor sign-in is already on. Turn it off first to move it to another app.")
        val secret = Base32.encode(Random.bytes(SECRET_BYTES))
        val now = clock()
        save(user.id, state.copy(pendingSecret = secret, pendingAt = now))
        val name = issuer.trim().ifBlank { "SuperAwesomeMagicalHealth" }.replace(":", "")
        TwoFactorSetup(
            secret = secret,
            otpauthUri = Totp.uri(name, user.username, secret),
            issuer = name,
            accountName = user.username,
            algorithm = Totp.ALGORITHM,
            digits = Totp.DIGITS,
            periodSeconds = Totp.PERIOD_SECONDS,
            expiresAt = now + SETUP_TTL_MS,
        )
    }

    /** The first code from the new authenticator: two-factor is on, and here are the recovery codes (shown once). */
    suspend fun confirm(user: User, code: String): List<String> = lock.withLock {
        val state = state(user.id)
        val pending = state.pendingSecret?.takeIf { (state.pendingAt ?: 0) > clock() - SETUP_TTL_MS }
            ?: throw ApiError.badRequest("That setup expired. Start again to get a new QR code.")
        val step = Totp.verify(Base32.decode(pending)!!, code, clock())
            ?: throw ApiError.badRequest("That code isn't right. Check the app shows this server, and try the newest code.")
        val codes = newCodes()
        val now = clock()
        save(user.id, State(secret = pending, enabledAt = now, lastStep = step, recovery = codes.map { hash(user.id, it) }))
        users.setTwoFactor(user.id, now)
        codes
    }

    /**
     * Checks a code at sign-in or for a change: an authenticator code (6 digits) or a recovery code
     * (used up). Returns how it was right, or null.
     */
    suspend fun verify(userId: String, code: String): SignInMethod? = lock.withLock {
        val state = state(userId)
        val secret = state.secret?.let(Base32::decode) ?: return@withLock null
        val trimmed = code.trim()
        val digits = trimmed.filter { !it.isWhitespace() }
        // Six digits: the authenticator's code. Anything else: a recovery code (ten characters).
        if (digits.length == Totp.DIGITS && digits.all { it in '0'..'9' }) {
            val step = Totp.verify(secret, digits, clock(), state.lastStep) ?: return@withLock null
            save(userId, state.copy(lastStep = step))
            return@withLock SignInMethod.TWO_FACTOR
        }
        val hashed = hash(userId, trimmed)
        val match = state.recovery.firstOrNull { MessageDigest.isEqual(it.toByteArray(), hashed.toByteArray()) } ?: return@withLock null
        save(userId, state.copy(recovery = state.recovery - match))
        SignInMethod.RECOVERY_CODE
    }

    /** Ten new recovery codes (the old ones stop working), shown this once. */
    suspend fun newRecoveryCodes(user: User, required: Boolean): RecoveryCodes {
        val codes = lock.withLock {
            val state = state(user.id)
            if (state.secret == null) throw ApiError.badRequest("Turn two-factor sign-in on first")
            newCodes().also { codes -> save(user.id, state.copy(recovery = codes.map { hash(user.id, it) })) }
        }
        return RecoveryCodes(codes, status(user, required))
    }

    /**
     * Turns two-factor off: by the person, by the person's own reset after losing it, or ([byAdmin])
     * from the server's command line for the break-glass admin, which they're told about. Admins can't.
     */
    suspend fun clear(userId: String, byAdmin: Boolean = false) {
        lock.withLock { settings.delete(userId, KEY) }
        users.setTwoFactor(userId, null, byAdmin = byAdmin)
    }

    /** How many recovery codes are left (for history's "a recovery code was used, N left"). */
    suspend fun recoveryLeft(userId: String): Int = state(userId).recovery.size

    private fun newCodes(): List<String> = List(RECOVERY_CODES) {
        val chars = (1..10).map { RECOVERY_ALPHABET[random.nextInt(RECOVERY_ALPHABET.length)] }.joinToString("")
        chars.substring(0, 5) + "-" + chars.substring(5)
    }

    companion object {
        const val KEY = "security.twoFactor"
        const val RECOVERY_CODES = 10
        const val SETUP_TTL_MS = 15L * 60 * 1000
        private const val SECRET_BYTES = 20

        /** No look-alikes (0/o, 1/l/i). About 49 bits each: hashed once is enough, and they're sealed besides. */
        private const val RECOVERY_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        private val random = SecureRandom()

        /** A recovery code as it's typed, whatever its case, spaces and hyphens. */
        fun normalize(code: String) = code.lowercase().filter { it.isLetterOrDigit() }

        fun hash(userId: String, code: String): String = sha256("samh-recovery:$userId:${normalize(code)}").hex()
    }
}
