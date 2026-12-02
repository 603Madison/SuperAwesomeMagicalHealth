package com.health.server.keys

import com.health.api.AccessKind
import com.health.api.ApiJson
import com.health.api.KeyDeviceRequest
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.OwnKeyConfirm
import com.health.api.OwnKeyProgress
import com.health.api.OwnKeySetup
import com.health.api.OwnKeyState
import com.health.api.OwnKeyStatus
import com.health.api.OwnKeyText
import com.health.api.Profile
import com.health.api.SessionInfo
import com.health.api.SessionKind
import com.health.api.User
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.Principal
import com.health.server.auth.SessionStore
import com.health.server.platform.FeatureHooks
import com.health.server.security.Where
import com.health.server.security.where
import com.health.server.util.Random
import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/** The request's [KeyRing], put there before anything else runs (App.kt). */
val KeyRingKey = AttributeKey<KeyRing>("samh.keyring")

/** The token the request was signed in with: in memory for the request only, to make or open its wrap. */
val TokenKey = AttributeKey<String>("samh.token")

/** Whether this request's own sign-in has the person's key (set where the sign-in is found). */
val UnlockedKey = AttributeKey<Boolean>("samh.unlocked")

/**
 * Each person's own key (Security › Lock my data with my own key): turning it on and off, giving it
 * to each request that brings a sign-in holding a wrap of it, new sign-ins waiting for approval,
 * the recovery key, shares, and background work that waits for one of the person's devices.
 */
class KeyService(private val services: Services) : FeatureHooks {
    override val module: Module? = null
    override val ownOnly: Boolean = true

    private val log = LoggerFactory.getLogger("samh.keys")
    private val vault get() = services.vault
    private val db get() = services.db
    private val clock get() = services.clock
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** How the recovery key is stretched; tests make it cheaper. */
    var argon2 = KeyCrypto.Argon2()

    /** Re-sealing a person's data as their key is turned on or off. */
    val migration = KeyMigration(services)

    /** Background work runs as it's asked (tests); otherwise launched. */
    var inBackground = true

    // ---- Who can turn it on ----

    /** Why [user] can't turn it on, or null if they can: single sign-on accounts only. */
    fun unavailable(user: User): String? = when {
        user.breakGlass -> "The break-glass admin signs in with the server's own password, so it keeps the server's key."
        !user.oidc -> "Only accounts that sign in through single sign-on can lock their data with their own key."
        user.hasPassword -> "This account also has a password here, so it keeps the server's key."
        else -> null
    }

    // ---- Each request ----

    /**
     * A request signed in as [user] with [session] (whose token is [token]): if they have their own
     * key, it's unwrapped with the token and put in the request's ring. A sign-in without a wrap
     * is locked: one from before the key was on gets it now if another device has it in hand
     * (carried over); a new one waits for approval (asked once).
     */
    suspend fun attach(call: ApplicationCall, user: User, session: SessionInfo, token: String) {
        call.attributes.put(TokenKey, token)
        if (!vault.personal(user.id)) return
        val ring = call.attributes.getOrNull(KeyRingKey) ?: Keys.ring() ?: return
        val unlocked = unlockWith(ring, user.id, session, token) || carryOver(ring, user, session, token)
        call.attributes.put(UnlockedKey, unlocked)
        if (!unlocked && session.kind != SessionKind.UPLOAD) askApproval(call, user, session, token)
    }

    /** [attach] for a key or connector link, which has no call of its own to keep the ring on. */
    private suspend fun unlockWith(ring: KeyRing, userId: String, session: SessionInfo, token: String): Boolean {
        val dek = vault.unwrapSession(userId, session.id, token) ?: return false
        try {
            ring.put(userId, dek)
            checkIn(userId, dek)
        } finally {
            KeyCrypto.wipe(dek)
        }
        return true
    }

    /** Whether this request's own sign-in has the person's key. */
    fun unlocked(call: ApplicationCall, userId: String): Boolean =
        !vault.personal(userId) || call.attributes.getOrNull(KeyRingKey)?.has(userId) == true || Keys.dek(userId) != null

    /** Sealed areas say "Locked" (423) where this request doesn't have [userId]'s key. */
    fun requireUnlocked(userId: String) {
        if (vault.personal(userId) && Keys.dek(userId) == null) throw KeyLocked(userId)
    }

    private suspend fun carryOver(ring: KeyRing, user: User, session: SessionInfo, token: String): Boolean {
        val carried = db.tx { one("SELECT 1 FROM key_requests WHERE session_id = ? AND user_id = ? AND kind = ?", session.id, user.id, CARRY) { true } } ?: return false
        if (!carried) return false
        val dek = vault.cached(user.id)?.copyOf() ?: return false
        try {
            val (salt, kek) = vault.newSessionKek(token, user.id, session.id)
            try {
                db.tx {
                    vault.wrapSession(this, user.id, session.id, salt, kek, dek)
                    update("DELETE FROM key_requests WHERE session_id = ?", session.id)
                }
            } finally {
                KeyCrypto.wipe(kek)
            }
            ring.put(user.id, dek)
            checkIn(user.id, dek)
        } finally {
            KeyCrypto.wipe(dek)
        }
        if (session.kind != SessionKind.WEB && session.kind != SessionKind.APP) {
            services.access.record(user.id, AccessKind.KEY_WRAPPED, "Your key was given to \"${session.name}\" (made before you turned it on) when it was next used")
        }
        return true
    }

    @Serializable
    private data class Asked(val kek: String, val salt: String, val ip: String? = null, val agent: String? = null)

    private fun requestAad(userId: String, sessionId: String) = "key-request:$userId:$sessionId"

    /** A locked sign-in asks (once) to be approved: its key-encryption key, sealed to the person's public key. */
    private suspend fun askApproval(call: ApplicationCall, user: User, session: SessionInfo, token: String) =
        askApproval(user.id, session.id, token, requestWhere(call))

    private suspend fun askApproval(userId: String, sessionId: String, token: String, where: Where?) {
        val row = vault.row(userId) ?: return
        if (row.state == OwnKeyState.TURNING_OFF) return
        val exists = db.tx { one("SELECT 1 FROM key_requests WHERE session_id = ?", sessionId) { true } } != null
        if (exists) return
        val (salt, kek) = vault.newSessionKek(token, userId, sessionId)
        val sealed = try {
            val asked = Asked(KeyCrypto.b64(kek), KeyCrypto.b64(salt), where?.ip, where?.device)
            KeyCrypto.sealTo(row.publicKey, ApiJson.encodeToString(Asked.serializer(), asked).toByteArray(), requestAad(userId, sessionId))
        } finally {
            KeyCrypto.wipe(kek)
        }
        db.tx {
            update(
                "INSERT OR IGNORE INTO key_requests (session_id, user_id, kind, sealed, created_at) VALUES (?, ?, ?, ?, ?)",
                sessionId, userId, APPROVAL, KeyCrypto.b64(sealed), clock(),
            )
        }
    }

    private fun requestWhere(call: ApplicationCall): Where = call.where(services)

    /** A new sign-in or key for [userId] was made: wrapped at once where this request has their key (a link made from an unlocked browser, the app approved from one). */
    suspend fun sessionCreated(userId: String, kind: SessionKind, sessionId: String, name: String, token: String) {
        if (!vault.personal(userId)) return
        val dek = Keys.dek(userId) ?: run {
            // A new sign-in (single sign-on on a new device): it waits for approval from the moment it's made.
            if (kind != SessionKind.UPLOAD) askApproval(userId, sessionId, token, null)
            return
        }
        vault.wrapForToken(userId, sessionId, token, dek)
        if (kind != SessionKind.WEB && kind != SessionKind.APP) {
            services.access.record(userId, AccessKind.KEY_WRAPPED, "Your key was given to \"$name\", so it can read what's locked")
        }
    }

    /** One of [userId]'s devices brought their key: kept for background work; on a check-in, what waited goes on. */
    private suspend fun checkIn(userId: String, dek: ByteArray) {
        if (!vault.remember(userId, dek)) return
        val row = vault.row(userId) ?: return
        if (row.state == OwnKeyState.TURNING_ON || row.state == OwnKeyState.TURNING_OFF) startMigration(userId)
        // Shares given while a viewer had no key, who has one now.
        runCatching { withKey(userId, dek) { fillShareWraps(userId) } }.onFailure { if (it is CancellationException) throw it }
    }

    // ---- Shares ----

    /** Whether [userId]'s sealed data is under their own key (on, or turning on or off). */
    fun personal(userId: String): Boolean = vault.personal(userId)

    /** Whether [userId] has a key a share's owner can seal theirs to (on, or turning on). */
    fun canReceive(userId: String): Boolean = vault.state(userId).let { it == OwnKeyState.ON || it == OwnKeyState.TURNING_ON }

    /**
     * A share was made or changed by its owner: with the owner's key in hand and a viewer with a
     * key of their own, the owner's key is sealed to the viewer's public key; otherwise none (the
     * viewer then sees only what isn't sealed).
     */
    suspend fun shareChanged(ownerId: String, shareId: String, viewerId: String) {
        if (!vault.personal(ownerId)) return
        val dek = Keys.dek(ownerId) ?: return
        val viewer = vault.row(viewerId)?.takeIf { canReceive(viewerId) }
        db.tx {
            if (viewer == null) update("DELETE FROM key_wraps WHERE share_id = ?", shareId)
            else vault.wrapShare(this, shareId, ownerId, viewerId, viewer.publicKey, dek)
        }
    }

    private suspend fun fillShareWraps(ownerId: String) {
        val missing = db.tx {
            query(
                "SELECT s.id, s.viewer_id FROM shares s WHERE s.owner_id = ? AND NOT EXISTS (SELECT 1 FROM key_wraps w WHERE w.share_id = s.id)",
                ownerId,
            ) { it.string("id") to it.string("viewer_id") }
        }
        missing.filter { canReceive(it.second) }.forEach { (id, viewer) -> shareChanged(ownerId, id, viewer) }
    }

    /** Whether a viewer of share [shareId] sees [ownerId]'s sealed parts. */
    suspend fun shareOpens(ownerId: String, shareId: String): Boolean =
        !vault.personal(ownerId) || db.tx { one("SELECT 1 FROM key_wraps WHERE share_id = ?", shareId) { true } } != null

    /** A viewer's request: the owner's key, opened with the viewer's own private key, joins the ring. */
    suspend fun attachShare(call: ApplicationCall, viewer: Principal, ownerId: String) {
        if (!vault.personal(ownerId)) return
        val ring = call.attributes.getOrNull(KeyRingKey) ?: return
        if (!canReceive(viewer.user.id)) return
        val viewerDek = ring.dek(viewer.user.id) ?: return
        val shareId = db.tx { one("SELECT id FROM shares WHERE owner_id = ? AND viewer_id = ?", ownerId, viewer.user.id) { it.string("id") } } ?: return
        val viewerRow = vault.row(viewer.user.id) ?: return
        val owner = vault.unwrapShare(shareId, ownerId, viewer.user.id, vault.privateKey(viewer.user.id, viewerDek), viewerRow.publicKey) ?: return
        try {
            ring.put(ownerId, owner)
        } finally {
            KeyCrypto.wipe(owner)
        }
    }

    // ---- Turning it on, and new recovery keys ----

    private class Pending(
        val userId: String,
        val sessionId: String,
        val secret: ByteArray,
        val formatted: String,
        val groups: List<Int>,
        val expiresAt: Long,
        val newRecoveryKey: Boolean,
    )

    private val pending = ConcurrentHashMap<String, Pending>()

    /** A new key (off) or recovery key (on, with the key in hand): shown once, saved only once some of it is typed back. */
    suspend fun start(principal: Principal): OwnKeySetup {
        val user = principal.user
        val state = vault.state(user.id)
        val rotate = state == OwnKeyState.ON || state == OwnKeyState.TURNING_ON
        when {
            state == OwnKeyState.TURNING_OFF -> throw ApiError.conflict("Your key is still being turned off. Try again once that's done.")
            rotate -> requireUnlocked(user.id)
            else -> unavailable(user)?.let { throw ApiError.forbidden(it) }
        }
        if (!rotate && principal.session.kind != SessionKind.WEB && principal.session.kind != SessionKind.APP) throw ApiError.forbidden("Turn it on from the app or a browser")
        val now = clock()
        pending.entries.filter { it.value.expiresAt < now || it.value.userId == user.id }.forEach { pending.remove(it.key)?.let { p -> KeyCrypto.wipe(p.secret) } }
        val (formatted, secret) = RecoveryKey.generate()
        val groups = (1..RecoveryKey.GROUPS).shuffled(java.security.SecureRandom()).take(2).sorted()
        val id = Random.token()
        val expiresAt = now + SETUP_MS
        pending[id] = Pending(user.id, principal.session.id, secret, formatted, groups, expiresAt, rotate)
        return OwnKeySetup(id, formatted, groups, expiresAt, if (rotate) emptyList() else OwnKeyText.TRADE_OFFS, newRecoveryKey = rotate)
    }

    /** The groups typed back match: the key (or the new recovery key) is saved, and re-sealing begins. */
    suspend fun confirm(call: ApplicationCall, principal: Principal, input: OwnKeyConfirm): OwnKeyStatus {
        val user = principal.user
        val setup = pending[input.setupId]?.takeIf { it.userId == user.id && it.sessionId == principal.session.id && it.expiresAt >= clock() }
            ?: throw ApiError.badRequest("That set-up timed out. Start again.")
        val typed = input.groups.map { RecoveryKey.normalize(it) }
        val expected = setup.groups.map { RecoveryKey.group(setup.formatted, it) }
        val matches = typed.size == expected.size && typed.zip(expected).all { (a, b) -> KeyCrypto.same(a.toByteArray(), b.toByteArray()) }
        if (!matches) throw ApiError.badRequest("Those groups don't match your recovery key. Check it and try again.")
        pending.remove(input.setupId)
        val token = call.attributes.getOrNull(TokenKey) ?: throw ApiError.unauthorized()
        try {
            if (setup.newRecoveryKey) {
                val dek = Keys.dek(user.id) ?: throw KeyLocked(user.id)
                db.tx {
                    vault.wrapRecovery(this, user.id, setup.secret, dek, argon2)
                    update("UPDATE user_keys SET recovery_at = ?, updated_at = ? WHERE user_id = ?", clock(), clock(), user.id)
                }
                vault.reload(user.id)
                services.access.record(user.id, AccessKind.RECOVERY_KEY_USED, "You made a new recovery key; the old one no longer works", where(call), session = principal.session, attention = true)
            } else {
                turnOn(call, principal, token, setup.secret)
            }
        } finally {
            KeyCrypto.wipe(setup.secret)
        }
        return status(call, user)
    }

    private suspend fun turnOn(call: ApplicationCall, principal: Principal, token: String, secret: ByteArray) {
        val user = principal.user
        unavailable(user)?.let { throw ApiError.forbidden(it) }
        if (vault.personal(user.id)) throw ApiError.conflict("Your key is on already")
        val dek = KeyCrypto.newDek()
        try {
            val pair = KeyCrypto.newKeyPair()
            val privateEncoded = pair.private.encoded
            val privateSealed = PersonalBox.sealPersonal(dek, privateEncoded, vault.privateAad(user.id))
            KeyCrypto.wipe(privateEncoded)
            val now = clock()
            val (salt, kek) = vault.newSessionKek(token, user.id, principal.session.id)
            try {
                db.tx {
                    update(
                        "INSERT INTO user_keys (user_id, state, public_key, private_key, created_at, updated_at, recovery_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        user.id, OwnKeyState.TURNING_ON, KeyCrypto.b64(pair.public.encoded), privateSealed, now, now, now,
                    )
                    vault.wrapRecovery(this, user.id, secret, dek, argon2)
                    vault.wrapSession(this, user.id, principal.session.id, salt, kek, dek)
                    // Everything signed in now gets the key the next time it's used while it's in hand.
                    query("SELECT id FROM sessions WHERE user_id = ? AND id != ?", user.id, principal.session.id) { it.string("id") }.forEach { id ->
                        update("INSERT OR IGNORE INTO key_requests (session_id, user_id, kind, created_at) VALUES (?, ?, ?, ?)", id, user.id, CARRY, now)
                    }
                }
            } finally {
                KeyCrypto.wipe(kek)
            }
            vault.reload(user.id)
            call.attributes.getOrNull(KeyRingKey)?.put(user.id, dek)
            Keys.ring()?.put(user.id, dek)
            call.attributes.put(UnlockedKey, true)
            vault.remember(user.id, dek)
            services.access.record(
                user.id, AccessKind.OWN_KEY_ON, "You locked your data with your own key; it's being re-sealed now",
                where(call), session = principal.session, attention = true,
            )
            withKey(user.id, dek) { fillShareWraps(user.id) }
        } finally {
            KeyCrypto.wipe(dek)
        }
        startMigration(user.id)
    }

    /** Turns it off: re-sealed with the server's key (while the key is in hand), then the key and its wraps are gone. */
    suspend fun turnOff(call: ApplicationCall, principal: Principal): OwnKeyStatus {
        val user = principal.user
        val state = vault.state(user.id)
        if (state == OwnKeyState.OFF) return status(call, user)
        requireUnlocked(user.id)
        if (state != OwnKeyState.TURNING_OFF) {
            db.tx { update("UPDATE user_keys SET state = ?, updated_at = ? WHERE user_id = ?", OwnKeyState.TURNING_OFF, clock(), user.id) }
            vault.reload(user.id)
            services.access.record(
                user.id, AccessKind.OWN_KEY_OFF, "You turned your own key off; your data is being re-sealed with the server's key",
                where(call), session = principal.session, attention = true,
            )
        }
        startMigration(user.id)
        return status(call, user)
    }

    /** Re-sealing finished turning off: the key, its wraps and what was waiting for it go. */
    suspend fun finishOff(userId: String) {
        db.tx {
            update("DELETE FROM key_wraps WHERE user_id = ?", userId)
            update("DELETE FROM key_requests WHERE user_id = ?", userId)
            update("DELETE FROM user_keys WHERE user_id = ? AND state = ?", userId, OwnKeyState.TURNING_OFF)
            // Shares others gave this person, sealed to the key that's gone.
            update("DELETE FROM key_wraps WHERE share_id IN (SELECT id FROM shares WHERE viewer_id = ?)", userId)
        }
        vault.reload(userId)
        vault.forget(userId)
        waiting.remove(userId)
        services.access.record(userId, AccessKind.OWN_KEY_OFF, "Your data is under the server's key again")
    }

    suspend fun finishOn(userId: String) {
        db.tx { update("UPDATE user_keys SET state = ?, migrated_at = ?, updated_at = ? WHERE user_id = ? AND state = ?", OwnKeyState.ON, clock(), clock(), userId, OwnKeyState.TURNING_ON) }
        vault.reload(userId)
    }

    private val migrations = ConcurrentHashMap<String, Job>()

    private suspend fun startMigration(userId: String) {
        if (!inBackground) {
            try {
                background(userId, MIGRATION_JOB) { migration.run(userId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Re-sealing a person's data stopped ({}); it goes on at their next request", e.javaClass.simpleName)
            }
            return
        }
        migrations.compute(userId) { _, running ->
            running?.takeIf { it.isActive } ?: scope.launch {
                try {
                    background(userId, MIGRATION_JOB) { migration.run(userId) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Re-sealing a person's data stopped ({}); it goes on at their next request", e.javaClass.simpleName)
                }
            }
        }
    }

    /** Re-sealing in this call (tests, and the command line). */
    suspend fun migrateNow(userId: String) = background(userId, MIGRATION_JOB) { migration.run(userId) }

    // ---- New devices ----

    /** Gives the key to a waiting sign-in, from this (unlocked) one. */
    suspend fun approve(call: ApplicationCall, principal: Principal, requestId: String) {
        val user = principal.user
        if (principal.session.kind != SessionKind.WEB && principal.session.kind != SessionKind.APP) throw ApiError.forbidden()
        requireUnlocked(user.id)
        val dek = Keys.dek(user.id)!!
        val sealed = db.tx { one("SELECT sealed FROM key_requests WHERE session_id = ? AND user_id = ? AND kind = ?", requestId, user.id, APPROVAL) { it.stringOrNull("sealed") } }
            ?: throw ApiError.notFound("That sign-in isn't waiting any more")
        val session = services.sessions.list(user.id).firstOrNull { it.id == requestId } ?: throw ApiError.notFound("That sign-in isn't waiting any more")
        val asked = open(user.id, dek, requestId, sealed) ?: throw ApiError.notFound("That sign-in isn't waiting any more")
        val kek = KeyCrypto.unb64(asked.kek)
        try {
            db.tx {
                vault.wrapSession(this, user.id, requestId, KeyCrypto.unb64(asked.salt), kek, dek)
                update("DELETE FROM key_requests WHERE session_id = ?", requestId)
            }
        } finally {
            KeyCrypto.wipe(kek)
        }
        val what = if (session.kind == SessionKind.WEB || session.kind == SessionKind.APP) "You gave your key to a new sign-in: ${session.name}" + (asked.ip?.let { " (from $it)" } ?: "")
        else "You gave your key to \"${session.name}\""
        services.access.record(user.id, if (session.kind == SessionKind.WEB || session.kind == SessionKind.APP) AccessKind.DEVICE_APPROVED else AccessKind.KEY_WRAPPED, what, where(call), session = principal.session)
    }

    /** "Not me": the waiting sign-in is signed out. */
    suspend fun turnAway(call: ApplicationCall, principal: Principal, requestId: String) {
        val user = principal.user
        val waitingSession = services.sessions.list(user.id).firstOrNull { it.id == requestId }
            ?: throw ApiError.notFound("That sign-in isn't waiting any more")
        if (waitingSession.id == principal.session.id) throw ApiError.badRequest("That's this sign-in")
        db.tx { one("SELECT 1 FROM key_requests WHERE session_id = ? AND user_id = ? AND kind = ?", requestId, user.id, APPROVAL) { true } }
            ?: throw ApiError.notFound("That sign-in isn't waiting any more")
        services.sessions.revoke(user.id, requestId)
        services.access.record(
            user.id, AccessKind.DEVICE_APPROVED, "You turned away a sign-in waiting for your key (${waitingSession.name}) and signed it out",
            where(call), session = principal.session, attention = true,
        )
    }

    private fun open(userId: String, dek: ByteArray, sessionId: String, sealed: String?): Asked? {
        sealed ?: return null
        val row = vault.row(userId) ?: return null
        return try {
            val plain = KeyCrypto.openWith(vault.privateKey(userId, dek), row.publicKey, KeyCrypto.unb64(sealed), requestAad(userId, sessionId))
            ApiJson.decodeFromString(Asked.serializer(), String(plain)).also { KeyCrypto.wipe(plain) }
        } catch (e: Exception) {
            null
        }
    }

    /** This (locked) sign-in unlocked with the recovery key. */
    suspend fun unlock(call: ApplicationCall, principal: Principal, recoveryKey: String): OwnKeyStatus {
        val user = principal.user
        if (!vault.personal(user.id)) throw ApiError.badRequest("Your data isn't locked with your own key")
        val token = call.attributes.getOrNull(TokenKey) ?: throw ApiError.unauthorized()
        val address = "ip:${where(call).ip}"
        val account = "ownkey:${user.id}"
        val attempt = services.codeThrottle.check(address, account)
        val secret = RecoveryKey.parse(recoveryKey) ?: throw ApiError.badRequest(WRONG_RECOVERY_KEY)
        val dek = try {
            withContext(Dispatchers.Default) { vault.unwrapRecovery(user.id, secret) }
        } finally {
            KeyCrypto.wipe(secret)
        } ?: run {
            services.access.record(user.id, AccessKind.RECOVERY_KEY_USED, "A wrong recovery key was tried", where(call), session = principal.session, attention = true)
            throw ApiError.badRequest(WRONG_RECOVERY_KEY)
        }
        services.codeThrottle.succeeded(address, account, attempt)
        try {
            val (salt, kek) = vault.newSessionKek(token, user.id, principal.session.id)
            try {
                db.tx {
                    vault.wrapSession(this, user.id, principal.session.id, salt, kek, dek)
                    update("DELETE FROM key_requests WHERE session_id = ?", principal.session.id)
                }
            } finally {
                KeyCrypto.wipe(kek)
            }
            call.attributes.getOrNull(KeyRingKey)?.put(user.id, dek)
            Keys.ring()?.put(user.id, dek)
            call.attributes.put(UnlockedKey, true)
            checkIn(user.id, dek)
        } finally {
            KeyCrypto.wipe(dek)
        }
        services.access.record(
            user.id, AccessKind.RECOVERY_KEY_USED, "Your recovery key unlocked ${principal.session.name}", where(call), session = principal.session, attention = true,
        )
        return status(call, user)
    }

    // ---- The app's sign-in, approved from a browser ----

    private class Held(val userId: String, val dek: ByteArray, val until: Long)

    private val held = ConcurrentHashMap<String, Held>()

    /** A browser with the key hands the app a sign-in code: the key goes with it (in memory, for minutes). */
    fun holdForAppCode(code: String, userId: String) {
        val now = clock()
        held.entries.filter { it.value.until < now }.forEach { held.remove(it.key)?.let { h -> KeyCrypto.wipe(h.dek) } }
        val dek = Keys.dek(userId) ?: return
        held[code] = Held(userId, dek.copyOf(), now + APP_CODE_MS)
    }

    /** The app redeems the code: the key is in hand for its new sign-in, which is wrapped as it's made. */
    suspend fun <T> withHeld(code: String, userId: String, block: suspend () -> T): T {
        val h = held.remove(code)?.takeIf { it.userId == userId && it.until >= clock() }
        return try {
            if (h != null) Keys.ring()?.put(userId, h.dek)
            block()
        } finally {
            h?.let { KeyCrypto.wipe(it.dek) }
        }
    }

    // ---- Background work ----

    private class Waiting(val jobs: MutableSet<String>, val since: Long)

    private val waiting = ConcurrentHashMap<String, Waiting>()

    private fun wait(userId: String, job: String) {
        waiting.compute(userId) { _, w -> (w ?: Waiting(ConcurrentHashMap.newKeySet(), clock())).also { it.jobs += job } }
    }

    private fun done(userId: String, job: String) {
        waiting.computeIfPresent(userId) { _, w -> w.jobs -= job; w.takeIf { it.jobs.isNotEmpty() } }
    }

    /**
     * Runs [block] for [userId] in the background ([job] names it for "waiting for your device"):
     * at once for everyone without their own key; for someone with one, only while one of their
     * devices has checked in lately (their key is in memory), else not at all (null) until then.
     */
    suspend fun <T> background(userId: String, job: String, block: suspend () -> T): T? {
        if (!vault.personal(userId)) return block()
        val dek = vault.cached(userId) ?: run {
            wait(userId, job)
            return null
        }
        val ring = KeyRing().also { it.put(userId, dek) }
        return try {
            withContext(Keys.element(ring)) { block() }.also { done(userId, job) }
        } catch (e: KeyLocked) {
            wait(userId, job)
            null
        } finally {
            ring.wipe()
        }
    }

    /** Whether background work for [userId] can run now. */
    fun canRun(userId: String): Boolean = !vault.personal(userId) || vault.cached(userId) != null

    /** Notes [job] as waiting for [userId]'s device (where background work skipped them itself). */
    fun waitingFor(userId: String, job: String) = wait(userId, job)

    private suspend fun <T> withKey(userId: String, dek: ByteArray, block: suspend () -> T): T {
        if (Keys.dek(userId) != null) return block()
        val ring = KeyRing().also { it.put(userId, dek) }
        return try {
            withContext(Keys.element(ring)) { block() }
        } finally {
            ring.wipe()
        }
    }

    /** Each minute (the scheduler): keys whose time is up are dropped from memory. */
    fun tick() = vault.sweep()

    /** Signed out, or a sign-in revoked: the key leaves memory (the next request from another device brings it back). */
    fun signedOut(userId: String) = vault.forget(userId)

    fun close() {
        scope.cancel()
        vault.forgetAll()
        held.values.forEach { KeyCrypto.wipe(it.dek) }
        held.clear()
        pending.values.forEach { KeyCrypto.wipe(it.secret) }
        pending.clear()
    }

    // ---- What the person sees ----

    suspend fun status(call: ApplicationCall?, user: User): OwnKeyStatus {
        val row = vault.row(user.id)
        val unlocked = row == null || (call?.let { unlocked(it, user.id) } ?: (Keys.dek(user.id) != null))
        val w = waiting[user.id]
        val reason = unavailable(user)
        return OwnKeyStatus(
            available = reason == null || row != null,
            unavailableReason = reason.takeIf { row == null },
            state = row?.state ?: OwnKeyState.OFF,
            unlocked = unlocked,
            progress = row?.takeIf { it.state == OwnKeyState.TURNING_ON || it.state == OwnKeyState.TURNING_OFF }?.let { migration.progress(user.id, it.state) },
            since = row?.createdAt,
            recoveryKeyAt = row?.recoveryAt,
            devices = if (row != null && unlocked) devices(user.id) else emptyList(),
            waiting = w?.jobs?.sorted().orEmpty(),
            waitingSince = w?.since,
            cacheHours = services.config.keyCacheHours,
        )
    }

    /** Sign-ins waiting for approval (needs the key in hand: what's shown of them is sealed to it). */
    suspend fun devices(userId: String): List<KeyDeviceRequest> {
        val dek = Keys.dek(userId) ?: return emptyList()
        val rows = db.tx {
            query(
                """SELECT r.session_id, r.sealed, r.created_at, s.kind, s.name, s.meta FROM key_requests r JOIN sessions s ON s.id = r.session_id
                   WHERE r.user_id = ? AND r.kind = ? AND s.expires_at > ? ORDER BY r.created_at DESC""",
                userId, APPROVAL, clock(),
            ) { listOf(it.string("session_id"), it.stringOrNull("sealed"), it.long("created_at").toString(), it.string("kind"), it.string("name"), it.stringOrNull("meta")) }
        }
        return rows.mapNotNull { r ->
            val asked = open(userId, dek, r[0]!!, r[1]) ?: return@mapNotNull null
            val meta = r[5]?.let { sealed ->
                sealedOrNull { ApiJson.decodeFromString(SessionStore.Meta.serializer(), services.personal.open(userId, sealed, SessionStore.metaContext(r[0]!!))) }
            }
            KeyDeviceRequest(r[0]!!, SessionKind.valueOf(r[3]!!), r[4]!!, meta?.ip ?: asked.ip, asked.agent, meta?.method, r[2]!!.toLong())
        }
    }

    /** Today's Right now: sign-ins waiting for the key (on an unlocked device), or this one waiting itself. */
    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        if (!vault.personal(userId)) return emptyList()
        if (Keys.dek(userId) == null) {
            return listOf(
                NowItem(
                    id = "key-locked", kind = NowKind.ACCOUNT, title = "This device is waiting for your key",
                    detail = "Approve it from a device that's signed in, or enter your recovery key. Until then, what's locked stays hidden here.",
                    action = NowAction("Unlock", NowAction.SECURITY_OPEN), priority = PRIORITY, at = at,
                ),
            )
        }
        return devices(userId).map { d ->
            NowItem(
                id = "key-request:${d.id}", kind = NowKind.ACCOUNT, title = "A new sign-in is waiting for your key",
                detail = listOfNotNull(d.device, d.ip?.let { "from $it" }).joinToString(", ") + ". Approve it only if it's you.",
                action = NowAction("Look", NowAction.KEY_APPROVE, mapOf("requestId" to d.id)), priority = PRIORITY, at = d.at,
            )
        }
    }

    /** Whether to offer turning it on (after the first-run notice), once. */
    suspend fun offer(user: User): Boolean {
        if (unavailable(user) != null || vault.personal(user.id)) return false
        return services.userSettings.get(user.id, OFFER_KEY, Long.serializer()) == null
    }

    suspend fun offered(userId: String) {
        services.userSettings.put(userId, OFFER_KEY, clock(), Long.serializer())
    }

    private fun where(call: ApplicationCall): Where = requestWhere(call)

    companion object {
        const val CARRY = "CARRY"
        const val APPROVAL = "APPROVAL"
        const val SETUP_MS = 15L * 60 * 1000
        const val APP_CODE_MS = 5L * 60 * 1000
        const val PRIORITY = 60
        const val MIGRATION_JOB = "Re-sealing your data"
        /** Kept with the server's key, like the rest of Security's settings. */
        const val OFFER_KEY = "security.ownKeyOffered"
        const val WRONG_RECOVERY_KEY = "That isn't your recovery key. Check it and try again."
    }
}
