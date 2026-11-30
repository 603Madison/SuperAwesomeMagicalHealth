package com.health.server.security

import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Time-based one-time passwords (RFC 6238): HMAC-SHA1, 30-second steps, 6 digits, the codes every
 * authenticator app makes. A code from the step before or after is taken too (a clock a little
 * off, a code typed as it changed), and never a step at or before the last one used ([verify]).
 */
object Totp {
    const val PERIOD_SECONDS = 30
    const val DIGITS = 6
    const val ALGORITHM = "SHA1"

    /** How many steps either side of now are taken. */
    const val WINDOW = 1

    /** The 30-second step [ms] falls in. */
    fun stepOf(ms: Long): Long = Math.floorDiv(ms, PERIOD_SECONDS * 1000L)

    /** The code for [step] (RFC 4226's HOTP with the step as the counter). */
    fun code(secret: ByteArray, step: Long): String {
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret, "HmacSHA1")) }
        val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array())
        val offset = hash[hash.size - 1].toInt() and 0x0f
        val binary = ((hash[offset].toInt() and 0x7f) shl 24) or
            ((hash[offset + 1].toInt() and 0xff) shl 16) or
            ((hash[offset + 2].toInt() and 0xff) shl 8) or
            (hash[offset + 3].toInt() and 0xff)
        return (binary % 1_000_000).toString().padStart(DIGITS, '0')
    }

    /**
     * The step [code] is right for at [now], within [WINDOW] steps and after [lastStep] (so a code
     * can't be used twice), or null. Every step in the window is checked, so timing tells nothing.
     */
    fun verify(secret: ByteArray, code: String, now: Long, lastStep: Long = Long.MIN_VALUE): Long? {
        val digits = code.filter { !it.isWhitespace() }
        if (digits.length != DIGITS || digits.any { it !in '0'..'9' }) return null
        val current = stepOf(now)
        var matched: Long? = null
        for (step in current - WINDOW..current + WINDOW) {
            val right = java.security.MessageDigest.isEqual(code(secret, step).toByteArray(), digits.toByteArray())
            if (right && step > lastStep && matched == null) matched = step
        }
        return matched
    }

    /** The address an authenticator app reads from a QR code (Google's Key URI format). */
    fun uri(issuer: String, account: String, secretBase32: String): String {
        val label = "${enc(issuer)}:${enc(account)}"
        return "otpauth://totp/$label?secret=$secretBase32&issuer=${enc(issuer)}&algorithm=$ALGORITHM&digits=$DIGITS&period=$PERIOD_SECONDS"
    }

    /** Percent-encoding for the URI: spaces as %20 (authenticator apps don't all read "+"). */
    private fun enc(text: String): String = java.net.URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
}

/** RFC 4648 base32, upper case and without padding, as authenticator apps take secrets. */
object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                out.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    /** Spaces, hyphens, padding and case don't matter; anything else that isn't base32 is null. */
    fun decode(text: String): ByteArray? {
        val clean = text.uppercase().filter { it != ' ' && it != '-' && it != '=' }
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (char in clean) {
            val value = ALPHABET.indexOf(char).takeIf { it >= 0 } ?: return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}
