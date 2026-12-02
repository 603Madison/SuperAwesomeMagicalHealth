package com.health.server.keys

import com.health.api.OwnKeyState
import com.health.server.db.Database
import com.health.server.db.Tx
import com.health.server.util.Random
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.PrivateKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Who has their own key, its wraps, and the data keys kept in memory for background work.
 *
 * - [state] is kept in memory (loaded at start, changed only through here), so sealing knows at
 *   once whether a person's data goes under their key.
 * - Wraps live in `key_wraps`: a sign-in's is made with a key from its token (HKDF; the server
 *   keeps only the token's hash, so only that sign-in can open it), and goes with the sign-in.
 * - The cache holds a person's data key for [cacheMs] after their last request, in memory only
 *   (never written, never logged), for background work; wiped on sign-out, revoke and shutdown.
 */
class KeyVault(private val db: Database, private val clock: () -> Long, val cacheMs: Long) {
    class Row(
        val userId: String,
        val state: OwnKeyState,
        val publicKey: ByteArray,
        val privateSealed: String,
        val createdAt: Long,
        val updatedAt: Long,
        val recoveryAt: Long,
        val migratedAt: Long?,
    )

    private val rows = ConcurrentHashMap<String, Row>()

    init {
        // At start-up, before anything else uses the database.
        db.blockingTx { query("SELECT * FROM user_keys") { toRow(it) } }.forEach { rows[it.userId] = it }
    }

    /** A row that doesn't read right still counts as ON: never the server's key for someone who may have their own. */
    private fun toRow(r: com.health.server.db.Row) = Row(
        r.string("user_id"),
        OwnKeyState.entries.firstOrNull { it.name == r.string("state") } ?: OwnKeyState.ON,
        runCatching { KeyCrypto.unb64(r.string("public_key")) }.getOrDefault(ByteArray(0)),
        r.string("private_key"),
        r.long("created_at"), r.long("updated_at"), r.long("recovery_at"), r.longOrNull("migrated_at"),
    )

    /** [userId]'s own key: null for everyone who hasn't turned it on (the server's key, as ever). */
    fun row(userId: String): Row? = rows[userId]

    fun state(userId: String): OwnKeyState = rows[userId]?.state ?: OwnKeyState.OFF

    /** Whether [userId]'s sealed data needs their own key to read (anything but OFF). */
    fun personal(userId: String): Boolean = rows.containsKey(userId)

    fun everyone(): List<Row> = rows.values.toList()

    /** Reads [userId]'s row again after a change (called after the transaction that made it). */
    suspend fun reload(userId: String) {
        val row = db.tx { one("SELECT * FROM user_keys WHERE user_id = ?", userId) { toRow(it) } }
        if (row == null) rows.remove(userId) else rows[userId] = row
    }

    /**
     * Reads every row again: the table was replaced underneath (a standby taking its main's copy).
     * A row that went is dropped only after the new ones are in, so nobody is ever without theirs.
     */
    suspend fun reloadAll() {
        val fresh = db.tx { query("SELECT * FROM user_keys") { toRow(it) } }.associateBy { it.userId }
        rows.putAll(fresh)
        rows.keys.filter { it !in fresh }.forEach { rows.remove(it) }
    }

    // ---- The data key in memory, for background work ----

    private class Cached(val dek: ByteArray, @Volatile var lastUsed: Long)

    private val cache = ConcurrentHashMap<String, Cached>()

    /** [userId]'s data key if one of their devices made a request in the last [cacheMs]. */
    fun cached(userId: String): ByteArray? {
        val c = cache[userId] ?: return null
        if (clock() - c.lastUsed > cacheMs) {
            forget(userId)
            return null
        }
        return c.dek
    }

    /** A request of [userId]'s brought their key: kept (a copy) until [cacheMs] after this. True if it wasn't kept before (a check-in). */
    fun remember(userId: String, dek: ByteArray): Boolean {
        val now = clock()
        val existing = cache[userId]
        if (existing != null && now - existing.lastUsed <= cacheMs && KeyCrypto.same(existing.dek, dek)) {
            existing.lastUsed = now
            return false
        }
        cache.put(userId, Cached(dek.copyOf(), now))?.let { KeyCrypto.wipe(it.dek) }
        return true
    }

    fun forget(userId: String) {
        cache.remove(userId)?.let { KeyCrypto.wipe(it.dek) }
    }

    fun forgetAll() {
        cache.keys.toList().forEach(::forget)
    }

    /** Drops the keys whose time is up (the scheduler, each minute). */
    fun sweep() {
        val now = clock()
        cache.entries.filter { now - it.value.lastUsed > cacheMs }.forEach { forget(it.key) }
    }

    // ---- Wraps ----

    enum class WrapKind { SESSION, RECOVERY, SHARE }

    @Serializable
    data class Params(val salt: String? = null, val argon2: KeyCrypto.Argon2? = null)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private fun sessionKek(token: String, salt: ByteArray, userId: String, sessionId: String): ByteArray =
        KeyCrypto.hkdf(token.toByteArray(), salt, "samh session key v1|$userId|$sessionId")

    private fun sessionAad(userId: String, sessionId: String) = "wrap:session:$userId:$sessionId"

    /** A sign-in's key-encryption key, with a new salt: for its wrap, or sealed in a request for approval. */
    fun newSessionKek(token: String, userId: String, sessionId: String): Pair<ByteArray, ByteArray> {
        val salt = Random.bytes(16)
        return salt to sessionKek(token, salt, userId, sessionId)
    }

    /** Wraps [dek] for the sign-in [sessionId] under [kek] (made with [salt]), in [tx]: replacing any it had. */
    fun wrapSession(tx: Tx, userId: String, sessionId: String, salt: ByteArray, kek: ByteArray, dek: ByteArray) {
        val wrapped = KeyCrypto.seal(kek, dek, sessionAad(userId, sessionId))
        tx.update("DELETE FROM key_wraps WHERE session_id = ?", sessionId)
        tx.update(
            "INSERT INTO key_wraps (id, user_id, kind, session_id, params, wrapped, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            Random.id(), userId, WrapKind.SESSION, sessionId, json.encodeToString(Params.serializer(), Params(salt = KeyCrypto.b64(salt))),
            KeyCrypto.b64(wrapped), clock(),
        )
    }

    /** Wraps [dek] for the sign-in whose token is [token]. */
    suspend fun wrapForToken(userId: String, sessionId: String, token: String, dek: ByteArray) {
        val (salt, kek) = newSessionKek(token, userId, sessionId)
        try {
            db.tx { wrapSession(this, userId, sessionId, salt, kek, dek) }
        } finally {
            KeyCrypto.wipe(kek)
        }
    }

    /** The data key, from the wrap of the sign-in whose token is [token]; null if it has none (or it doesn't open). */
    suspend fun unwrapSession(userId: String, sessionId: String, token: String): ByteArray? {
        val found = db.tx {
            one("SELECT params, wrapped FROM key_wraps WHERE session_id = ? AND user_id = ? AND kind = ?", sessionId, userId, WrapKind.SESSION) {
                it.string("params") to it.string("wrapped")
            }
        } ?: return null
        val params = runCatching { json.decodeFromString(Params.serializer(), found.first) }.getOrNull() ?: return null
        val kek = sessionKek(token, KeyCrypto.unb64(params.salt ?: return null), userId, sessionId)
        return try {
            KeyCrypto.open(kek, KeyCrypto.unb64(found.second), sessionAad(userId, sessionId))
        } catch (e: Exception) {
            null
        } finally {
            KeyCrypto.wipe(kek)
        }
    }

    suspend fun hasSessionWrap(sessionId: String): Boolean =
        db.tx { one("SELECT 1 FROM key_wraps WHERE session_id = ?", sessionId) { true } } != null

    // The recovery key's wrap.

    private fun recoveryAad(userId: String) = "wrap:recovery:$userId"

    fun wrapRecovery(tx: Tx, userId: String, secret: ByteArray, dek: ByteArray, cost: KeyCrypto.Argon2) {
        val salt = Random.bytes(16)
        val kek = KeyCrypto.argon2id(secret, salt, cost)
        try {
            val wrapped = KeyCrypto.seal(kek, dek, recoveryAad(userId))
            tx.update("DELETE FROM key_wraps WHERE user_id = ? AND kind = ?", userId, WrapKind.RECOVERY)
            tx.update(
                "INSERT INTO key_wraps (id, user_id, kind, params, wrapped, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                Random.id(), userId, WrapKind.RECOVERY, json.encodeToString(Params.serializer(), Params(KeyCrypto.b64(salt), cost)),
                KeyCrypto.b64(wrapped), clock(),
            )
        } finally {
            KeyCrypto.wipe(kek)
        }
    }

    /** The data key from the recovery key's [secret]; null if it's the wrong one. Slow on purpose (Argon2id). */
    suspend fun unwrapRecovery(userId: String, secret: ByteArray): ByteArray? {
        val found = db.tx {
            one("SELECT params, wrapped FROM key_wraps WHERE user_id = ? AND kind = ?", userId, WrapKind.RECOVERY) { it.string("params") to it.string("wrapped") }
        } ?: return null
        val params = runCatching { json.decodeFromString(Params.serializer(), found.first) }.getOrNull() ?: return null
        val kek = KeyCrypto.argon2id(secret, KeyCrypto.unb64(params.salt ?: return null), params.argon2 ?: return null)
        return try {
            KeyCrypto.open(kek, KeyCrypto.unb64(found.second), recoveryAad(userId))
        } catch (e: Exception) {
            null
        } finally {
            KeyCrypto.wipe(kek)
        }
    }

    // A share's: the owner's data key sealed to the viewer's public key.

    private fun shareAad(shareId: String, ownerId: String, viewerId: String) = "wrap:share:$shareId:$ownerId:$viewerId"

    fun wrapShare(tx: Tx, shareId: String, ownerId: String, viewerId: String, viewerPublic: ByteArray, ownerDek: ByteArray) {
        val sealed = KeyCrypto.sealTo(viewerPublic, ownerDek, shareAad(shareId, ownerId, viewerId))
        tx.update("DELETE FROM key_wraps WHERE share_id = ?", shareId)
        tx.update(
            "INSERT INTO key_wraps (id, user_id, kind, share_id, params, wrapped, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            Random.id(), ownerId, WrapKind.SHARE, shareId, "{}", KeyCrypto.b64(sealed), clock(),
        )
    }

    /** The owner's data key for a viewer of share [shareId], opened with the viewer's [viewerPrivate] key. */
    suspend fun unwrapShare(shareId: String, ownerId: String, viewerId: String, viewerPrivate: PrivateKey, viewerPublic: ByteArray): ByteArray? {
        val wrapped = db.tx { one("SELECT wrapped FROM key_wraps WHERE share_id = ? AND user_id = ?", shareId, ownerId) { it.string("wrapped") } } ?: return null
        return try {
            KeyCrypto.openWith(viewerPrivate, viewerPublic, KeyCrypto.unb64(wrapped), shareAad(shareId, ownerId, viewerId))
        } catch (e: Exception) {
            null
        }
    }

    // ---- The person's X25519 key pair ----

    fun privateAad(userId: String) = "keys:private:$userId"

    /** [userId]'s private key, opened with their data key [dek]. */
    fun privateKey(userId: String, dek: ByteArray): PrivateKey {
        val row = rows[userId] ?: throw IllegalStateException("No key")
        val encoded = KeyCrypto.open(dek, KeyCrypto.unb64(row.privateSealed.removePrefix(PersonalBox.U1)), privateAad(userId))
        try {
            return KeyCrypto.privateKey(encoded)
        } finally {
            KeyCrypto.wipe(encoded)
        }
    }
}
