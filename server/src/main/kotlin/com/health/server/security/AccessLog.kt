package com.health.server.security

import com.health.api.AccessEvent
import com.health.api.AccessKind
import com.health.api.ApiJson
import com.health.api.SessionInfo
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.server.auth.Principal
import com.health.server.db.Database
import com.health.server.health.ProfileStore
import com.health.server.util.Random
import com.health.server.keys.KeyLocked
import com.health.server.keys.PersonalBox
import java.util.concurrent.ConcurrentHashMap

/** Where something came from: the address the server saw (never looked up anywhere), and a rough device. */
data class Where(val ip: String? = null, val device: String? = null)

/**
 * Each person's own access history: sign-ins and sign-outs, two-factor and password changes, keys
 * made, who looked at what they share, AI connector links used, medical records brought up to date,
 * exports and reports, and the ways out they paused or resumed. Each entry is sealed to its person
 * (`access_events`), kept [KEEP_DAYS] days (the scheduler trims it), and only ever read by them:
 * never by an admin, never through a share, never offered to AI.
 *
 * Things that happen many times a day (a share viewed, a connector link used, wrong passwords
 * from one address) are one entry a day, from the first time to the last.
 */
class AccessLog(
    private val db: Database,
    private val box: PersonalBox,
    private val profiles: ProfileStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private fun context(userId: String, id: String) = "access:$userId:$id"

    /** When each day's summary was last written, so a busy one is written every few minutes, not on every request. */
    private val lastWritten = ConcurrentHashMap<String, Long>()

    suspend fun record(
        userId: String,
        kind: AccessKind,
        what: String,
        where: Where? = null,
        method: SignInMethod? = null,
        session: SessionInfo? = null,
        newDevice: Boolean = false,
        attention: Boolean = false,
    ): AccessEvent {
        val now = clock()
        val event = AccessEvent(
            id = Random.id(), at = now, kind = kind, what = what, method = method, ip = where?.ip, device = where?.device,
            sessionId = session?.id, session = session?.name, newDevice = newDevice, attention = attention,
        )
        db.tx { update("INSERT INTO access_events (id, user_id, at, day_key, data) VALUES (?, ?, ?, NULL, ?)", event.id, userId, now, seal(userId, event)) }
        return event
    }

    /**
     * Today's one entry for [key] (in the person's own time zone): made the first time, then its last
     * time moved on. [counted]: each call counts (wrong passwords); otherwise a busy entry is written
     * at most every few minutes.
     */
    suspend fun daily(
        userId: String,
        key: String,
        kind: AccessKind,
        what: String,
        where: Where? = null,
        session: SessionInfo? = null,
        counted: Boolean = false,
        attention: Boolean = false,
    ) {
        val now = clock()
        // Before anything is read: a share or a connector link makes many requests a minute.
        if (!counted) {
            val memo = "$userId|$key"
            val last = lastWritten[memo]
            if (last != null && now - last < BUSY_WRITE_MS) return
            lastWritten[memo] = now
            if (lastWritten.size > 20_000) lastWritten.entries.removeIf { now - it.value > BUSY_WRITE_MS }
        }
        val date = profiles.days(userId).dateOf(now)
        val dayKey = box.server.sign("$userId|$key|$date")
        db.tx {
            val existing = one("SELECT id, data FROM access_events WHERE user_id = ? AND day_key = ?", userId, dayKey) { it.string("id") to it.string("data") }
            if (existing == null) {
                val event = AccessEvent(
                    id = Random.id(), at = now, until = now, count = if (counted) 1 else null, kind = kind, what = what,
                    ip = where?.ip, device = where?.device, sessionId = session?.id, session = session?.name, attention = attention,
                )
                update("INSERT INTO access_events (id, user_id, at, day_key, data) VALUES (?, ?, ?, ?, ?)", event.id, userId, now, dayKey, seal(userId, event))
            } else {
                val (id, sealed) = existing
                // Without their own key in hand (a locked sign-in, a viewer without a key), the day's first time stays as it was.
                val before = (if (box.unlocked(userId)) open(userId, id, sealed) else null) ?: return@tx
                val after = before.copy(
                    until = now, what = what, count = if (counted) (before.count ?: 1) + 1 else before.count,
                    ip = where?.ip ?: before.ip, device = where?.device ?: before.device,
                    sessionId = session?.id ?: before.sessionId, session = session?.name ?: before.session,
                )
                update("UPDATE access_events SET at = ?, data = ? WHERE id = ?", now, seal(userId, after), id)
            }
        }
    }

    /** The person's own history for the last [days] days, newest first. */
    suspend fun list(userId: String, days: Int): List<AccessEvent> {
        val since = clock() - days.coerceIn(1, KEEP_DAYS) * DAY_MS
        val rows = db.tx {
            query("SELECT id, data FROM access_events WHERE user_id = ? AND at >= ? ORDER BY at DESC LIMIT ?", userId, since, MAX_LISTED) {
                it.string("id") to it.string("data")
            }
        }
        if (!box.unlocked(userId)) throw KeyLocked(userId)
        return rows.mapNotNull { (id, sealed) -> open(userId, id, sealed) }
    }

    /** Drops what's older than [KEEP_DAYS] days. */
    suspend fun trim(now: Long = clock()): Int = db.tx { update("DELETE FROM access_events WHERE at < ?", now - KEEP_DAYS * DAY_MS) }

    /** Someone looking at what [ownerId] shares with them: by their name, one entry a day (never their address). */
    suspend fun shareViewed(ownerId: String, viewer: Principal) {
        val device = if (viewer.session.kind == SessionKind.APP) "The app" else "A browser"
        daily(ownerId, "share:${viewer.user.id}", AccessKind.SHARE_VIEWED, "${viewer.user.displayName} looked at what you share with them", Where(device = device))
    }

    /** An AI connector link used: one entry a day for each link. */
    suspend fun connectorUsed(userId: String, link: SessionInfo, where: Where) {
        daily(userId, "connector:${link.id}", AccessKind.CONNECTOR_USED, "The AI connector link \"${link.name}\" read your data", where, session = link)
    }

    /** Written whether or not the person's own key is in hand (sealed to their public key if not): a history mustn't miss anything. */
    private fun seal(userId: String, event: AccessEvent) = box.sealForLater(userId, ApiJson.encodeToString(AccessEvent.serializer(), event), context(userId, event.id))

    private fun open(userId: String, id: String, sealed: String): AccessEvent? =
        runCatching { ApiJson.decodeFromString(AccessEvent.serializer(), box.open(userId, sealed, context(userId, id))) }.getOrNull()

    companion object {
        const val KEEP_DAYS = 400
        const val DAY_MS = 86_400_000L
        private const val BUSY_WRITE_MS = 5L * 60 * 1000
        private const val MAX_LISTED = 5_000
    }
}
