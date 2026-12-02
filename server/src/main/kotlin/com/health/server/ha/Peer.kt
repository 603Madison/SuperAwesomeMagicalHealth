package com.health.server.ha

import com.health.server.util.OutboundDns
import com.health.server.util.Random
import com.health.server.util.SecretBox
import com.health.server.util.base64Url
import com.health.server.util.call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * What the two servers of a pair share, and how they prove it on every request:
 *
 * - each request is signed with HMAC-SHA256 under the pair's own key (made at pairing, kept
 *   sealed on both), over the method, path and query, the time, a random nonce and the body's
 *   hash; a request more than [MAX_SKEW_MS] off, or whose nonce was seen, is refused;
 * - each body, both ways, is also sealed (AES-256-GCM) with a key derived from both the pair's key
 *   and the servers' shared `secret.key` (which never crosses the wire), bound to the request's
 *   nonce: a proxy that terminates TLS in between still reads nothing, and an answer can't be
 *   replayed for another request.
 */
class PeerCrypto(box: SecretBox, pairKey: ByteArray) {
    private val macKey = hmac(pairKey, "samh ha request signing v1".toByteArray())
    private val sealKey = hmac(box.derive("samh ha transport v1"), pairKey)

    fun sign(method: String, pathAndQuery: String, time: Long, nonce: String, body: ByteArray): String =
        hmac(macKey, canonical(method, pathAndQuery, time, nonce, body).toByteArray()).base64Url()

    fun verify(method: String, pathAndQuery: String, time: Long, nonce: String, body: ByteArray, signature: String): Boolean =
        MessageDigest.isEqual(sign(method, pathAndQuery, time, nonce, body).toByteArray(), signature.toByteArray())

    fun seal(plain: ByteArray, aad: String): ByteArray {
        val iv = Random.bytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sealKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray())
        return iv + cipher.doFinal(plain)
    }

    fun open(sealed: ByteArray, aad: String): ByteArray {
        if (sealed.size < 28) throw IOException("The other server's answer was cut short")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sealKey, "AES"), GCMParameterSpec(128, sealed, 0, 12))
        cipher.updateAAD(aad.toByteArray())
        return try {
            cipher.doFinal(sealed, 12, sealed.size - 12)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw IOException("The other server's answer didn't open with this pair's keys")
        }
    }

    companion object {
        const val MAX_SKEW_MS = 120_000L
        const val PAIR = "X-SAMH-Pair"
        const val TIME = "X-SAMH-Time"
        const val NONCE = "X-SAMH-Nonce"
        const val SIGNATURE = "X-SAMH-Signature"

        fun canonical(method: String, pathAndQuery: String, time: Long, nonce: String, body: ByteArray) =
            "samh-ha-v1\n${method.uppercase()}\n$pathAndQuery\n$time\n$nonce\n" + MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }

        fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        fun requestAad(nonce: String) = "req:$nonce"
        fun answerAad(nonce: String) = "res:$nonce"

        // ---- Pairing: the code is the only thing both admins type; the key never leaves either server ----

        /** The pairing code as typed: letters and digits only, upper case. */
        fun normalize(code: String) = code.uppercase().filter { it.isLetterOrDigit() }

        /** Proof that the standby has the same `secret.key`, for this code: refused if not. */
        fun pairingProof(box: SecretBox, code: String): String = hmac(box.derive("samh ha pairing proof v1"), normalize(code).toByteArray()).base64Url()

        /** The pair's key, sealed for the standby under a key that needs both the code and `secret.key`. */
        fun wrapPairKey(box: SecretBox, code: String, pairId: String, pairKey: ByteArray): String {
            val key = hmac(box.derive("samh ha pairing wrap v1"), normalize(code).toByteArray())
            val iv = Random.bytes(12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD("pair:$pairId".toByteArray())
            return Base64.getEncoder().encodeToString(iv + cipher.doFinal(pairKey))
        }

        fun unwrapPairKey(box: SecretBox, code: String, pairId: String, wrapped: String): ByteArray {
            val bytes = Base64.getDecoder().decode(wrapped)
            val key = hmac(box.derive("samh ha pairing wrap v1"), normalize(code).toByteArray())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD("pair:$pairId".toByteArray())
            return cipher.doFinal(bytes, 12, bytes.size - 12)
        }
    }
}

/** Nonces seen lately: a signed request is taken once. */
class NonceCache(private val windowMs: Long = 2 * PeerCrypto.MAX_SKEW_MS + 60_000) {
    private val seen = ConcurrentHashMap<String, Long>()

    /** True the first time [nonce] is seen (as of [now]); false for a replay. */
    fun first(nonce: String, now: Long): Boolean {
        if (seen.size > 10_000) seen.entries.removeIf { it.value < now }
        val before = seen.put(nonce, now + windowMs)
        return before == null || before < now
    }
}

/** One request to the other server and its answer. */
class PeerResponse(val status: Int, val body: ByteArray, val headers: Map<String, String> = emptyMap())

/** How a server reaches the other one (tests cut it to stand in for a network that's down). */
fun interface PeerTransport {
    /** Throws an [IOException] when the other server can't be reached. */
    suspend fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Long): PeerResponse
}

/**
 * Over OkHttp, as everything the server calls: addresses checked by [OutboundDns] (the other
 * server is usually on the home network, so private addresses are allowed; this machine only in
 * tests), and no redirects (an answer from anywhere but the other server is never followed).
 */
class OkPeerTransport(loopback: () -> Boolean) : PeerTransport {
    private val client = OkHttpClient.Builder()
        .dns(OutboundDns(private = { true }, loopback = loopback))
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Long): PeerResponse {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        builder.method(method, body?.toRequestBody("application/octet-stream".toMediaType()) ?: if (method == "POST") ByteArray(0).toRequestBody() else null)
        val call = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        return call.call(builder.build()) { response ->
            val bytes = response.body?.byteStream()?.use { it.readNBytes(MAX_ANSWER + 1) } ?: ByteArray(0)
            if (bytes.size > MAX_ANSWER) throw IOException("The other server's answer was too big")
            PeerResponse(response.code, bytes, response.headers.toMap())
        }
    }

    companion object {
        const val MAX_ANSWER = 64 * 1024 * 1024
    }
}
