package com.health.server.keys

import com.health.server.util.Random
import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.HKDFParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The building blocks of each person's own key, all vetted primitives put together, nothing new:
 * AES-256-GCM and X25519 from the JDK, HKDF-SHA256 and Argon2id from BouncyCastle's lightweight API.
 *
 * - A person's data key (DEK) is 32 random bytes.
 * - A wrap is the DEK sealed (AES-GCM) under a key-encryption key (KEK) made from something only a
 *   device or the person holds: a sign-in's token (HKDF), or the recovery key (Argon2id).
 * - Sealing to someone (a share's viewer, or the person themself while their key isn't in hand) is
 *   HPKE-style: a fresh X25519 key pair, ECDH with the recipient's public key, HKDF, AES-GCM.
 * Every AES-GCM seal binds what it belongs to ([aad]), so a sealed value can't be moved to another row.
 */
object KeyCrypto {
    const val DEK_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun newDek(): ByteArray = Random.bytes(DEK_BYTES)

    // ---- AES-256-GCM ----

    /** [plain] sealed under [key]: the 12-byte IV, then the ciphertext and its tag, bound to [aad]. */
    fun seal(key: ByteArray, plain: ByteArray, aad: String): ByteArray {
        require(key.size == 32) { "A key is 32 bytes" }
        val iv = Random.bytes(IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray())
        return iv + cipher.doFinal(plain)
    }

    /** Opens what [seal] made; throws (javax.crypto.AEADBadTagException) if the key or [aad] is wrong, or it was changed. */
    fun open(key: ByteArray, sealed: ByteArray, aad: String, offset: Int = 0): ByteArray {
        require(key.size == 32) { "A key is 32 bytes" }
        require(sealed.size - offset > IV_BYTES) { "Too short to be sealed" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, sealed, offset, IV_BYTES))
        cipher.updateAAD(aad.toByteArray())
        return cipher.doFinal(sealed, offset + IV_BYTES, sealed.size - offset - IV_BYTES)
    }

    // ---- Key derivation ----

    /** HKDF-SHA256 (RFC 5869): [length] bytes from [ikm], [salt] and [info]. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: String, length: Int = 32): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(ikm, salt, info.toByteArray()))
        return ByteArray(length).also { generator.generateBytes(it, 0, length) }
    }

    /** How a recovery key is stretched: Argon2id, its cost kept with each wrap so it can rise later. */
    @Serializable
    data class Argon2(val memoryKiB: Int = 65_536, val iterations: Int = 3, val parallelism: Int = 1) {
        init {
            require(memoryKiB in 8..4_194_304 && iterations in 1..100 && parallelism in 1..16) { "Unreasonable Argon2id settings" }
        }
    }

    /** Argon2id (RFC 9106) of [secret] with [salt]: a 32-byte key. */
    fun argon2id(secret: ByteArray, salt: ByteArray, cost: Argon2): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(cost.memoryKiB)
            .withIterations(cost.iterations)
            .withParallelism(cost.parallelism)
            .withSalt(salt)
            .build()
        val generator = Argon2BytesGenerator()
        generator.init(params)
        return ByteArray(32).also { generator.generateBytes(secret, it) }
    }

    // ---- X25519: sealing to a public key ----

    /** A new X25519 key pair (the JDK's "X25519"). */
    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair()

    fun publicKey(encoded: ByteArray): PublicKey = KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(encoded))

    fun privateKey(encoded: ByteArray): PrivateKey = KeyFactory.getInstance("X25519").generatePrivate(PKCS8EncodedKeySpec(encoded))

    private const val SEAL_TO_INFO = "samh seal-to v1"

    /**
     * [plain] sealed so only the holder of [recipient]'s private key opens it (HPKE-style, base mode):
     * the ephemeral public key's length (1 byte) and the key, then [seal] under
     * HKDF(ECDH(ephemeral, recipient), salt = ephemeral ‖ recipient), bound to [aad].
     */
    fun sealTo(recipient: ByteArray, plain: ByteArray, aad: String): ByteArray {
        val ephemeral = newKeyPair()
        val ephemeralPublic = ephemeral.public.encoded
        require(ephemeralPublic.size < 256)
        val shared = agree(ephemeral.private, publicKey(recipient))
        val key = hkdf(shared, ephemeralPublic + recipient, SEAL_TO_INFO)
        try {
            return byteArrayOf(ephemeralPublic.size.toByte()) + ephemeralPublic + seal(key, plain, aad)
        } finally {
            wipe(shared, key)
        }
    }

    /** Opens what [sealTo] made for [recipient] (its public key, encoded) with its [private] key. */
    fun openWith(private: PrivateKey, recipient: ByteArray, sealed: ByteArray, aad: String): ByteArray {
        require(sealed.isNotEmpty()) { "Nothing sealed" }
        val length = sealed[0].toInt() and 0xff
        require(sealed.size > 1 + length) { "Too short to be sealed" }
        val ephemeralPublic = sealed.copyOfRange(1, 1 + length)
        val shared = agree(private, publicKey(ephemeralPublic))
        val key = hkdf(shared, ephemeralPublic + recipient, SEAL_TO_INFO)
        try {
            return open(key, sealed, aad, offset = 1 + length)
        } finally {
            wipe(shared, key)
        }
    }

    /** X25519; the JDK refuses a result of all zeros (a low-order point), so a crafted key can't force a known secret. */
    private fun agree(private: PrivateKey, public: PublicKey): ByteArray =
        KeyAgreement.getInstance("X25519").apply {
            init(private)
            doPhase(public, true)
        }.generateSecret()

    // ---- Bits and pieces ----

    /** Overwrites each of [arrays] with zeros (where they're the only copy, the key is gone from memory). */
    fun wipe(vararg arrays: ByteArray?) = arrays.forEach { it?.fill(0) }

    /** Constant-time comparison. */
    fun same(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun unb64(text: String): ByteArray = Base64.getDecoder().decode(text)
}

/**
 * The recovery key: 160 random bits in Crockford's base32, shown as eight groups of four
 * ("7K2M-…"). Typed back, case, spaces and dashes don't matter, and O/I/L read as 0/1/1.
 */
object RecoveryKey {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val BYTES = 20
    const val GROUPS = 8
    const val GROUP_LENGTH = 4

    fun generate(): Pair<String, ByteArray> {
        val secret = Random.bytes(BYTES)
        return format(secret) to secret
    }

    fun format(secret: ByteArray): String {
        require(secret.size == BYTES)
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in secret) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                out.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        return out.chunked(GROUP_LENGTH).joinToString("-")
    }

    /** Only the letters and digits, as the alphabet has them. */
    fun normalize(text: String): String = text.uppercase().filter { it.isLetterOrDigit() }
        .map { c -> when (c) { 'O' -> '0'; 'I', 'L' -> '1'; else -> c } }.joinToString("")

    /** The secret from what was typed, or null if it can't be one. */
    fun parse(text: String): ByteArray? {
        val clean = normalize(text)
        if (clean.length != BYTES * 8 / 5 || clean.any { it !in ALPHABET }) return null
        val out = ByteArray(BYTES)
        var buffer = 0
        var bits = 0
        var at = 0
        for (c in clean) {
            buffer = (buffer shl 5) or ALPHABET.indexOf(c)
            bits += 5
            if (bits >= 8) {
                out[at++] = (buffer shr (bits - 8)).toByte()
                bits -= 8
            }
        }
        return out
    }

    /** Group [index] (1-based) of a formatted key. */
    fun group(formatted: String, index: Int): String = normalize(formatted).chunked(GROUP_LENGTH)[index - 1]
}
