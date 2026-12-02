package com.health.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.health.app.attempt
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The app's sign-in token, sealed with a key the phone's keystore holds (AES-GCM, never leaving
 * the keystore, hardware-backed where the phone has it), so a copy of the app's files alone can't
 * sign in as the person. Where the keystore can't be used, the token is kept as before (in the
 * app's own private storage), so nobody is signed out by this. A sealed token the keystore can no
 * longer open (its key gone) reads as signed out: signing in again mends it.
 */
object TokenSeal {
    private const val ALIAS = "samh.sign-in"
    private const val PREFIX = "ks1:"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /** The last token opened, so reading settings doesn't ask the keystore each time. */
    @Volatile private var opened: Pair<String, String>? = null

    /** Whether [stored] is sealed already (tokens themselves are base64url: never a colon). */
    fun isSealed(stored: String): Boolean = stored.startsWith(PREFIX)

    /** [token] sealed, or as it is where the keystore can't be used. */
    fun seal(token: String): String = attempt {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        (PREFIX + Base64.encodeToString(sealed, Base64.NO_WRAP)).also { opened = it to token }
    }.getOrDefault(token)

    /** The token in [stored]: as it is when it isn't sealed; null when it can't be opened. */
    fun open(stored: String): String? {
        if (!isSealed(stored)) return stored
        opened?.let { (s, plain) -> if (s == stored) return plain }
        return attempt {
            val bytes = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            require(bytes.size > IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, existingKey() ?: error("No key"), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            }
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        }.getOrNull()?.also { opened = stored to it }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun existingKey(): SecretKey? = (keyStore().getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey

    private fun key(): SecretKey = existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        // No screen lock needed: background sync and reminders use the token with the phone locked.
        init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generateKey()
    }
}
