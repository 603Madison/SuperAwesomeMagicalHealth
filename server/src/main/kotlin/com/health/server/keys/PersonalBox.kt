package com.health.server.keys

import com.health.api.OwnKeyState
import com.health.server.util.SecretBox

/**
 * Seals and opens what's each person's own (the sensitive modules' entries, medications,
 * supplies, settings, records and claims, alerts, photos, digests, the access history…), bound
 * to its row like [SecretBox] does, under the right key:
 *
 * - everyone who hasn't turned on their own key: the server's key, exactly as before (`v1:`);
 * - someone who has: their data key, from the request's [KeyRing] (`u1:`). Without it in hand,
 *   sealing and opening throw [KeyLocked]: never the server's key instead. Rows still under the
 *   server's key while it's turning on or off are opened with it only while their key is in hand.
 * - [sealForLater]: things written about someone while their key isn't in hand (an access history
 *   entry, a new sign-in's details) are sealed to their public key (`p1:`), which only their data
 *   key opens.
 *
 * Each value says which key it's under, so a person's data can be part one way and part the other
 * while it's being re-sealed (keys/KeyMigration.kt).
 */
class PersonalBox(val server: SecretBox, private val vault: KeyVault) {
    /** [userId]'s key in hand for this request or job, or [KeyLocked]. */
    private fun dek(userId: String): ByteArray = Keys.dek(userId) ?: throw KeyLocked(userId)

    /** Whether new things of [userId]'s go under their own key (on, or turning on). */
    private fun ownKeyFor(userId: String): Boolean = when (vault.state(userId)) {
        OwnKeyState.ON, OwnKeyState.TURNING_ON -> true
        OwnKeyState.OFF, OwnKeyState.TURNING_OFF -> false
    }

    fun seal(userId: String, plain: String, context: String): String =
        if (ownKeyFor(userId)) sealPersonal(dek(userId), plain.toByteArray(), context) else server.seal(plain, context)

    /** As [seal], but without the key in hand it's sealed to the person's public key instead of failing. */
    fun sealForLater(userId: String, plain: String, context: String): String {
        if (!ownKeyFor(userId)) return server.seal(plain, context)
        Keys.dek(userId)?.let { return sealPersonal(it, plain.toByteArray(), context) }
        val row = vault.row(userId) ?: throw KeyLocked(userId)
        return P1 + KeyCrypto.b64(KeyCrypto.sealTo(row.publicKey, plain.toByteArray(), context))
    }

    fun open(userId: String, sealed: String, context: String): String = String(openToBytes(userId, sealed, context))

    private fun openToBytes(userId: String, sealed: String, context: String): ByteArray = when {
        sealed.startsWith(U1) -> KeyCrypto.open(dek(userId), KeyCrypto.unb64(sealed.substring(U1.length)), context)
        sealed.startsWith(P1) -> {
            val dek = dek(userId)
            val row = vault.row(userId) ?: throw KeyLocked(userId)
            KeyCrypto.openWith(vault.privateKey(userId, dek), row.publicKey, KeyCrypto.unb64(sealed.substring(P1.length)), context)
        }
        else -> {
            // Under the server's key: for someone with their own key, only while it's in hand (it's being re-sealed).
            if (vault.personal(userId)) dek(userId)
            server.open(sealed, context).toByteArray()
        }
    }

    /** Seals bytes (a photo's file): [MAGIC] then the IV, ciphertext and tag under their key; or the server's key's format. */
    fun sealBytes(userId: String, plain: ByteArray, context: String): ByteArray =
        if (ownKeyFor(userId)) MAGIC + KeyCrypto.seal(dek(userId), plain, context) else server.sealBytes(plain, context)

    fun openBytes(userId: String, sealed: ByteArray, context: String): ByteArray {
        if (isPersonalBytes(sealed)) return KeyCrypto.open(dek(userId), sealed, context, offset = MAGIC.size)
        if (vault.personal(userId)) dek(userId)
        return server.openBytes(sealed, context)
    }

    /** Whether [userId] may have sealed things only their key opens (their key is on, or turning on or off). */
    fun personal(userId: String): Boolean = vault.personal(userId)

    /** Whether [userId]'s key is in hand here. */
    fun unlocked(userId: String): Boolean = !vault.personal(userId) || Keys.dek(userId) != null

    companion object {
        /** Under the person's own data key (version 1). */
        const val U1 = "u1:"
        /** Sealed to the person's public key, while their data key wasn't in hand. */
        const val P1 = "p1:"
        /** The server's key ([SecretBox]). */
        const val V1 = "v1:"

        /** A sealed file under someone's own key starts with this (one under the server's key starts with a random IV). */
        val MAGIC: ByteArray = "SAMHu1\u0000\u0001".toByteArray(Charsets.ISO_8859_1)

        fun isPersonal(sealed: String) = sealed.startsWith(U1) || sealed.startsWith(P1)

        fun isPersonalBytes(sealed: ByteArray) = sealed.size > MAGIC.size && MAGIC.indices.all { sealed[it] == MAGIC[it] }

        fun sealPersonal(dek: ByteArray, plain: ByteArray, context: String): String = U1 + KeyCrypto.b64(KeyCrypto.seal(dek, plain, context))
    }
}
