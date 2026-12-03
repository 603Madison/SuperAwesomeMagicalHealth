package com.health.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.health.app.attempt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals bytes kept on the phone; null when it can't (then nothing is kept). */
interface Sealer {
    fun seal(plain: ByteArray): ByteArray?
    fun open(sealed: ByteArray): ByteArray?
}

/**
 * Seals with a key the phone's keystore holds (AES-GCM, as [TokenSeal] seals the sign-in), so a
 * copy of the app's files alone can't be read. Where the keystore can't be used, nothing is sealed
 * and the callers keep nothing (never plain on disk).
 */
class KeystoreSealer(private val alias: String) : Sealer {
    override fun seal(plain: ByteArray): ByteArray? = attempt {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        cipher.iv + cipher.doFinal(plain)
    }.getOrNull()

    override fun open(sealed: ByteArray): ByteArray? = attempt {
        require(sealed.size > IV_BYTES)
        val key = existingKey() ?: error("No key")
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES)) }
        cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }.getOrNull()

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun existingKey(): SecretKey? = (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey

    private fun key(): SecretKey = existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        // No screen lock needed: the background sync reads and writes with the phone locked.
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generateKey()
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/**
 * The last copy of what Today, Body (24 hours and the week), Care's cards and the medication list
 * loaded, kept sealed on the phone ([Sealer]) under the account it's for, so they still show with
 * no connection: "Offline · as of 2:14 PM" instead of an error. Only the person's own (never a
 * share being viewed), never while this sign-in is locked with the person's own key (and dropped
 * when it locks), and all of it gone on signing out. Only the reads in [keyOf]'s list are kept;
 * medical records, claims, photos and the assistant never are.
 */
class OfflineCache(
    private val dir: File,
    private val sealer: Sealer,
    /** The account signed in ([Settings.account]); null when signed out. */
    private val account: () -> String?,
    /** Whether keeping and showing copies is allowed now: signed in, the person's own data, not locked. */
    private val allowed: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val limit: Int = 80,
) {
    @Serializable
    private data class Entry(val key: String, val savedAt: Long, val body: String)

    /** A copy: what the server said, and when. */
    data class Copy(val body: String, val savedAt: Long)

    private val _asOf = MutableStateFlow<Long?>(null)

    /** While pages show kept copies (the server can't be reached): the oldest copy's time. Null once the server answers again. */
    val asOf: StateFlow<Long?> = _asOf.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }

    /** The key [url] is kept under (its path and query on the server at [base]), or null when it isn't kept. */
    fun keyOf(url: String, base: String): String? {
        val home = base.trimEnd('/')
        if (home.isEmpty() || !url.startsWith("$home/")) return null
        val rest = url.removePrefix(home)
        val path = rest.substringBefore('?')
        val query = rest.substringAfter('?', "")
        if (KEPT.none { it.matches(path) }) return null
        // Long spans are big and not for offline: only up to a month of days.
        val days = Regex("""(?:^|&)days=(\d+)""").find(query)?.groupValues?.get(1)?.toIntOrNull()
        if (days != null && days > maxDays(path)) return null
        return rest
    }

    private fun maxDays(path: String) = when (path) {
        "/api/measurements" -> 90
        "/api/appointments" -> 365
        "/api/labs" -> 3650
        else -> 30
    }

    private fun folder(): File? {
        val a = account()?.takeIf { it.isNotBlank() && it.none { c -> c == '/' || c == '.' } } ?: return null
        return File(dir, a)
    }

    private fun fileOf(folder: File, key: String): File =
        File(folder, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(40) + ".bin")

    /** Keeps [body], the answer to [key] (sealed; nothing is kept where it can't be). */
    @Synchronized
    fun save(key: String, body: String) {
        if (!allowed()) return
        val folder = folder() ?: return
        val sealed = sealer.seal(json.encodeToString(Entry.serializer(), Entry(key, clock(), body)).toByteArray()) ?: return
        attempt {
            folder.mkdirs()
            val file = fileOf(folder, key)
            val temp = File(folder, file.name + ".tmp")
            temp.writeBytes(sealed)
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
            val files = folder.listFiles { f -> f.name.endsWith(".bin") }.orEmpty()
            if (files.size > limit) files.sortedBy { it.lastModified() }.take(files.size - limit).forEach { it.delete() }
        }
    }

    /** The kept copy for [key], if there is one and it may be shown. */
    @Synchronized
    fun load(key: String): Copy? {
        if (!allowed()) return null
        val folder = folder() ?: return null
        val file = fileOf(folder, key)
        if (!file.exists()) return null
        val entry = attempt {
            val plain = sealer.open(file.readBytes()) ?: error("Can't open")
            json.decodeFromString(Entry.serializer(), String(plain))
        }.getOrNull()
        if (entry == null || entry.key != key) {
            file.delete()
            return null
        }
        return Copy(entry.body, entry.savedAt)
    }

    /** A page is showing a copy from [savedAt]: the note says the oldest. */
    fun served(savedAt: Long) {
        _asOf.value = _asOf.value?.let { minOf(it, savedAt) } ?: savedAt
    }

    /** The server answered: pages are current again. */
    fun reached() {
        if (_asOf.value != null) _asOf.value = null
    }

    /** Forgets every copy (signing out, or this sign-in locking with the person's own key). */
    @Synchronized
    fun clear() {
        attempt { dir.deleteRecursively() }
        _asOf.value = null
    }

    companion object {
        /** The reads kept for offline: Today, Body's 24 hours and week, Care's cards, the medications, and what the app needs to start. */
        val KEPT: List<Regex> = listOf(
            "/api/feed", "/api/day/[^/]+", "/api/recent", "/api/trends", "/api/measurements", "/api/devices",
            "/api/profile", "/api/fields", "/api/layout",
            "/api/meds", "/api/meds/day/[^/]+", "/api/labs", "/api/hormones",
            "/api/continence/wearing", "/api/continence/summary", "/api/supplies/status", "/api/appointments",
            "/api/food/\\d{4}-\\d{2}-\\d{2}", "/api/transition", "/api/transition/voice/progress",
            "/api/neuro/routines", "/api/meditations/summary",
        ).map { Regex("^$it$") }
    }
}
