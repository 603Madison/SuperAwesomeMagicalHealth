package com.health.server.auth

import com.health.server.db.Database
import com.health.server.util.Random
import com.health.server.keys.PersonalBox
import com.health.server.util.hex
import com.health.server.util.sha256
import com.health.api.ApiJson
import com.health.api.SessionInfo
import com.health.api.Module
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.SignInSession
import com.health.api.User
import kotlinx.serialization.Serializable

/**
 * Sign-ins. Each is a random token given to the browser (as a cookie) or the app; only its hash
 * is stored, so the database can't be used to sign in. A sign-in lasts while it's used: a browser
 * until the person's automatic sign-out ([idle][create], a week unused by default; at most a
 * month), the app (which may spend weeks offline) and upload keys for a year.
 */
class SessionStore(private val db: Database, private val clock: () -> Long = System::currentTimeMillis, private val box: PersonalBox? = null) {
    /** Where a sign-in came from and how, sealed on its row: shown only to the person, in "Was this you?". */
    @Serializable
    data class Meta(val ip: String? = null, val method: SignInMethod? = null)

    /** A sign-in that's valid, and whether it was made while two-factor had to be set up first. */
    data class Found(val user: User, val session: SessionInfo, val needsTwoFactor: Boolean)

    /** Told when a browser's sign-in ended because it wasn't used for its automatic sign-out time. */
    var onIdle: (suspend (User, SessionInfo) -> Unit)? = null

    /** Told of each new sign-in or key, with its token (keys/: wrapped for it where the person's own key is in hand). */
    var onCreated: (suspend (userId: String, kind: SessionKind, id: String, name: String, token: String) -> Unit)? = null

    /**
     * A new sign-in. [idleMs]: a browser's automatic sign-out (null: the longest, [WEB_LIFETIME_MS]);
     * [needsTwoFactor]: made while the server asks this person to set up two-factor first.
     */
    suspend fun create(
        userId: String,
        kind: SessionKind,
        name: String,
        scope: Set<Module> = emptySet(),
        idleMs: Long? = null,
        needsTwoFactor: Boolean = false,
        meta: Meta? = null,
    ): String {
        val token = Random.token()
        val id = idOf(token)
        val now = clock()
        val idle = idleMs.takeIf { kind == SessionKind.WEB }
        // Sealed to the person; a new sign-in doesn't have their own key yet, so it's sealed to their public key then.
        val sealed = meta?.let { m -> box?.sealForLater(userId, ApiJson.encodeToString(Meta.serializer(), m), metaContext(id)) }
        db.tx {
            update(
                """INSERT INTO sessions (id, user_id, kind, name, created_at, last_seen_at, expires_at, scope, idle_ms, needs_two_factor, meta)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, userId, kind, name.take(120).ifBlank { kind.name.lowercase() }, now, now, now + lifetime(kind, idle),
                scope.joinToString(",") { it.name }.ifEmpty { null }, idle, needsTwoFactor, sealed,
            )
        }
        onCreated?.invoke(userId, kind, id, name.take(120).ifBlank { kind.name.lowercase() }, token)
        return token
    }

    /** The user and sign-in for [token], if it's valid; using it keeps it alive. */
    suspend fun resolve(token: String): Pair<User, SessionInfo>? = find(token)?.let { it.user to it.session }

    /** [resolve], with what only the server needs. */
    suspend fun find(token: String): Found? {
        if (token.length !in 20..200) return null
        val id = idOf(token)
        val now = clock()
        var idled: Pair<User, SessionInfo>? = null
        val result = db.tx {
            val found = one(
                """SELECT s.id AS s_id, s.kind, s.name, s.created_at AS s_created, s.last_seen_at, s.expires_at, s.scope, s.idle_ms, s.needs_two_factor, u.*
                   FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.id = ?""",
                id,
            ) { row ->
                Triple(
                    UserStore.toUser(row),
                    SessionInfo(
                        id = row.string("s_id"),
                        kind = SessionKind.valueOf(row.string("kind")),
                        name = row.string("name"),
                        createdAt = row.long("s_created"),
                        lastSeenAt = row.long("last_seen_at"),
                        expiresAt = row.long("expires_at"),
                        current = true,
                        scope = scopeOf(row.stringOrNull("scope")),
                    ),
                    row.longOrNull("idle_ms") to row.bool("needs_two_factor"),
                )
            } ?: return@tx null
            val (user, session, extra) = found
            val (idleMs, needsTwoFactor) = extra
            // A browser signed in through single sign-on signs in there again within a month, so a person
            // the identity provider has since removed (or moved out of the group) doesn't stay signed in here.
            val ssoLapsed = session.kind == SessionKind.WEB && user.oidc && now - session.createdAt > SSO_WEB_MAX_MS
            if (session.expiresAt < now || user.disabled || ssoLapsed) {
                update("DELETE FROM sessions WHERE id = ?", id)
                if (session.expiresAt < now && session.kind == SessionKind.WEB && idleMs != null && !user.disabled) idled = user to session
                return@tx null
            }
            // Writing on every request isn't needed: every few minutes is plenty (more often for a short automatic sign-out).
            if (now - session.lastSeenAt > touchInterval(idleMs)) {
                update("UPDATE sessions SET last_seen_at = ?, expires_at = ? WHERE id = ?", now, now + lifetime(session.kind, idleMs), id)
            }
            Found(user, session, needsTwoFactor)
        }
        idled?.let { (user, session) -> onIdle?.invoke(user, session) }
        return result
    }

    suspend fun list(userId: String, currentId: String? = null): List<SessionInfo> = db.tx {
        query("SELECT * FROM sessions WHERE user_id = ? AND expires_at > ? ORDER BY last_seen_at DESC", userId, clock()) { row ->
            SessionInfo(
                id = row.string("id"),
                kind = SessionKind.valueOf(row.string("kind")),
                name = row.string("name"),
                createdAt = row.long("created_at"),
                lastSeenAt = row.long("last_seen_at"),
                expiresAt = row.long("expires_at"),
                current = row.string("id") == currentId,
                scope = scopeOf(row.stringOrNull("scope")),
            )
        }
    }

    /** The browsers and apps signed in (not keys or links), with where and how each signed in. */
    suspend fun signIns(userId: String, currentId: String? = null): List<SignInSession> {
        val rows = db.tx {
            query(
                "SELECT * FROM sessions WHERE user_id = ? AND expires_at > ? AND kind IN ('WEB', 'APP') ORDER BY last_seen_at DESC",
                userId, clock(),
            ) { row ->
                val id = row.string("id")
                SignInSession(
                    id = id,
                    kind = SessionKind.valueOf(row.string("kind")),
                    device = row.string("name"),
                    createdAt = row.long("created_at"),
                    lastSeenAt = row.long("last_seen_at"),
                    expiresAt = row.long("expires_at"),
                    current = id == currentId,
                ) to row.stringOrNull("meta")
            }
        }
        return rows.map { (session, sealed) ->
            // Without the person's own key in hand (a locked sign-in), where each signed in isn't shown.
            val meta = sealed?.let { s -> runCatching { ApiJson.decodeFromString(Meta.serializer(), box!!.open(userId, s, metaContext(session.id))) }.getOrNull() }
            session.copy(signedInFrom = meta?.ip, method = meta?.method)
        }
    }

    /** One of [userId]'s sessions, if it's theirs and still valid. */
    suspend fun get(userId: String, sessionId: String): SessionInfo? = list(userId).firstOrNull { it.id == sessionId }

    /**
     * Told when a sign-in of [userId]'s is signed out or revoked (its wrap of their own key goes with
     * its row): their key leaves memory, to come back with their next request from another device.
     */
    var onRevoked: ((userId: String) -> Unit)? = null

    suspend fun revoke(userId: String, sessionId: String): Boolean =
        (db.tx { update("DELETE FROM sessions WHERE id = ? AND user_id = ?", sessionId, userId) } > 0).also { if (it) onRevoked?.invoke(userId) }

    suspend fun revokeToken(token: String) {
        val userId = db.tx {
            val owner = one("SELECT user_id FROM sessions WHERE id = ?", idOf(token)) { it.string("user_id") }
            update("DELETE FROM sessions WHERE id = ?", idOf(token))
            owner
        }
        userId?.let { onRevoked?.invoke(it) }
    }

    suspend fun revokeAll(userId: String) = db.tx { update("DELETE FROM sessions WHERE user_id = ?", userId) }.also { onRevoked?.invoke(userId) }

    /** Signs out every browser and app of [userId]'s but [keepId] (keys and links stay). Returns the ones signed out. */
    suspend fun revokeOtherSignIns(userId: String, keepId: String?): List<SessionInfo> {
        val others = list(userId).filter { (it.kind == SessionKind.WEB || it.kind == SessionKind.APP) && it.id != keepId }
        db.tx { others.forEach { update("DELETE FROM sessions WHERE id = ? AND user_id = ?", it.id, userId) } }
        if (others.isNotEmpty()) onRevoked?.invoke(userId)
        return others
    }

    /** A new automatic sign-out for [userId]'s browsers (null: the longest), counted from when each was last used. */
    suspend fun setIdle(userId: String, idleMs: Long?) = db.tx {
        update(
            "UPDATE sessions SET idle_ms = ?, expires_at = last_seen_at + ? WHERE user_id = ? AND kind = 'WEB'",
            idleMs, idleMs?.coerceAtMost(WEB_LIFETIME_MS) ?: WEB_LIFETIME_MS, userId,
        )
    }

    /** Two-factor is set up: the sign-ins that were waiting for it open fully. */
    suspend fun twoFactorDone(userId: String) = db.tx { update("UPDATE sessions SET needs_two_factor = 0 WHERE user_id = ?", userId) }

    /** This sign-in must set two-factor up (again) before anything else. */
    suspend fun needTwoFactor(sessionId: String) = db.tx { update("UPDATE sessions SET needs_two_factor = 1 WHERE id = ?", sessionId) }

    suspend fun purgeExpired() = db.tx { update("DELETE FROM sessions WHERE expires_at < ?", clock()) }

    companion object {
        /** The longest a browser signed in through single sign-on stays signed in, however often it's used. */
        const val SSO_WEB_MAX_MS = 30L * 24 * 3600 * 1000

        /** The longest a browser stays signed in unused, whatever its automatic sign-out (Off included). */
        const val WEB_LIFETIME_MS = 30L * 24 * 3600 * 1000
        const val APP_LIFETIME_MS = 365L * 24 * 3600 * 1000
        private const val TOUCH_INTERVAL_MS = 5L * 60 * 1000

        fun lifetime(kind: SessionKind, idleMs: Long? = null) =
            if (kind == SessionKind.WEB) idleMs?.coerceAtMost(WEB_LIFETIME_MS) ?: WEB_LIFETIME_MS else APP_LIFETIME_MS

        /** How often using a sign-in is written down: often enough that its automatic sign-out is kept to within a twentieth. */
        fun touchInterval(idleMs: Long?): Long = idleMs?.let { (it / 20).coerceIn(15_000L, TOUCH_INTERVAL_MS) } ?: TOUCH_INTERVAL_MS

        fun idOf(token: String): String = sha256(token).hex()

        fun scopeOf(text: String?): List<Module> = text.orEmpty().split(',').mapNotNull { name -> Module.entries.firstOrNull { it.name == name } }

        fun metaContext(sessionId: String) = "session:$sessionId"
    }
}
