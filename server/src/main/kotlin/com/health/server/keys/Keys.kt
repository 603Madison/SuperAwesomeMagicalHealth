package com.health.server.keys

import com.health.api.OwnKeyText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement
import java.util.concurrent.ConcurrentHashMap

/**
 * Sealed data of [userId], who has their own key, was asked for where the key isn't in hand: a
 * sign-in not approved yet, a share whose viewer has no key, background work while none of their
 * devices has checked in lately. Never answered with the server's key instead. Requests get 423.
 */
class KeyLocked(val userId: String) : RuntimeException(OwnKeyText.LOCKED) {
    // Thrown often and expected: no stack trace to fill in.
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The data keys in hand for one request (or one piece of background work): the person's own,
 * unwrapped with their sign-in's token, and an owner's, for a viewer of their share. Kept in
 * memory only, copied in and wiped when the request ends.
 */
class KeyRing {
    private val keys = ConcurrentHashMap<String, ByteArray>()

    fun dek(userId: String): ByteArray? = keys[userId]

    fun has(userId: String): Boolean = keys.containsKey(userId)

    /** Keeps a copy of [dek] for [userId]. */
    fun put(userId: String, dek: ByteArray) {
        keys.put(userId, dek.copyOf())?.let { KeyCrypto.wipe(it) }
    }

    fun wipe() {
        keys.values.forEach { KeyCrypto.wipe(it) }
        keys.clear()
    }
}

/** Where sealing finds the keys in hand: the request's (or job's) [KeyRing], carried with its coroutines. */
object Keys {
    private val current = ThreadLocal<KeyRing?>()

    fun ring(): KeyRing? = current.get()

    fun dek(userId: String): ByteArray? = current.get()?.dek(userId)

    /** For `withContext`: [ring] is the keys in hand wherever the coroutine runs (database transactions included). */
    fun element(ring: KeyRing): ThreadContextElement<KeyRing?> = current.asContextElement(ring)
}

/**
 * [block]'s result, or null if it fails, as reading something sealed did before: except that a
 * missing key ([KeyLocked]) is never swallowed (the caller says "Locked", not "nothing there"),
 * nor is a cancelled coroutine.
 */
inline fun <T> sealedOrNull(block: () -> T): T? = try {
    block()
} catch (e: KeyLocked) {
    throw e
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/**
 * [block]'s result, or [default] where it needs the person's own key and it isn't in hand: for a
 * sealed part of something that isn't sealed itself (a day, Today), so the rest still shows.
 */
inline fun <T> lockedOr(default: T, block: () -> T): T = try {
    block()
} catch (e: KeyLocked) {
    default
}
