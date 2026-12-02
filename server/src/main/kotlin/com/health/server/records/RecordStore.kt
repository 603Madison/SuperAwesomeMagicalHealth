package com.health.server.records

import com.health.api.ApiJson
import com.health.api.Claim
import com.health.api.ClaimStatus
import com.health.api.CoverageSummary
import com.health.api.RecordItem
import com.health.api.RecordKind
import com.health.api.RecordProvider
import com.health.server.db.Database
import com.health.server.util.Random
import com.health.server.keys.PersonalBox
import com.health.server.keys.sealedOrNull
import com.health.server.util.hex
import com.health.server.util.sha256
import kotlinx.serialization.Serializable

/**
 * Medical records as kept: each connection's access and what it brought in, sealed (AES-GCM, bound
 * to the person and the row), with only what finding them needs in the clear (provider, kind, day).
 */
class RecordStore(private val db: Database, private val box: PersonalBox, private val clock: () -> Long) {
    /** Sign-ins on their way to a portal and back: minutes long, finished by a redirect that may carry no sign-in, so under the server's key. */
    private val server get() = box.server

    /** What's sealed for a connection: where it reads from, and its access there. */
    @Serializable
    data class Access(
        val organization: String,
        val fhirBaseUrl: String,
        val tokenEndpoint: String,
        val revokeEndpoint: String? = null,
        val accessToken: String? = null,
        val refreshToken: String? = null,
        val expiresAt: Long? = null,
        val patient: String,
        val scope: String? = null,
        val problem: String? = null,
    )

    data class Connection(
        val id: String,
        val userId: String,
        val provider: RecordProvider,
        val createdAt: Long,
        val lastSyncAt: Long?,
        val lastAttemptAt: Long?,
        val access: Access,
    )

    /** A sign-in on its way to the portal and back, found by its `state` (kept only as a hash). */
    @Serializable
    data class Pending(
        val provider: RecordProvider,
        val organization: String,
        val fhirBaseUrl: String,
        val tokenEndpoint: String,
        val revokeEndpoint: String? = null,
        val verifier: String,
        val redirectUri: String,
        val app: Boolean = false,
        /**
         * Once the portal has sent the person back: its code, kept (sealed, under a new single-use
         * token) until the person who started it confirms it from their signed-in app.
         */
        val code: String? = null,
    )

    private fun connectionContext(userId: String, id: String) = "record-connection:$userId:$id"
    private fun itemContext(userId: String, id: String) = "record-item:$userId:$id"
    private fun pendingContext(userId: String, hash: String) = "record-pending:$userId:$hash"
    private fun claimContext(userId: String, id: String) = "record-claim:$userId:$id"

    // ---- Connections

    suspend fun connections(userId: String): List<Connection> = db.tx {
        query("SELECT * FROM record_connections WHERE user_id = ? ORDER BY created_at", userId) { it.toRaw() }
    }.mapNotNull { open(it) }

    suspend fun connection(userId: String, id: String): Connection? = db.tx {
        one("SELECT * FROM record_connections WHERE user_id = ? AND id = ?", userId, id) { it.toRaw() }
    }?.let { open(it) }

    /** Connections with lasting access not tried since [before], for the daily round. */
    suspend fun due(before: Long): List<Connection> = db.tx {
        query("SELECT * FROM record_connections WHERE lasting = 1 AND (last_attempt_at IS NULL OR last_attempt_at < ?)", before) { it.toRaw() }
    }.mapNotNull { open(it) }

    suspend fun insert(userId: String, provider: RecordProvider, access: Access): Connection {
        val id = Random.id()
        val now = clock()
        db.tx {
            update(
                "INSERT INTO record_connections (id, user_id, provider, lasting, created_at, data) VALUES (?, ?, ?, ?, ?, ?)",
                id, userId, provider, access.refreshToken != null, now, seal(access, userId, id),
            )
        }
        return Connection(id, userId, provider, now, null, null, access)
    }

    /** Saves [access] for connection [c]; with [synced], that it was brought up to date then; with [attempted], that it was tried then. */
    suspend fun save(c: Connection, access: Access, synced: Long? = null, attempted: Long? = null) = db.tx {
        update(
            "UPDATE record_connections SET data = ?, lasting = ?, last_sync_at = COALESCE(?, last_sync_at), last_attempt_at = COALESCE(?, last_attempt_at) WHERE id = ? AND user_id = ?",
            seal(access, c.userId, c.id), access.refreshToken != null, synced, attempted, c.id, c.userId,
        )
    }

    suspend fun delete(userId: String, id: String): Boolean = db.tx { update("DELETE FROM record_connections WHERE user_id = ? AND id = ?", userId, id) > 0 }

    /** How many of each kind each of the person's connections brought in. */
    suspend fun counts(userId: String): Map<String, Map<RecordKind, Int>> = db.tx {
        query("SELECT connection_id, kind, COUNT(*) AS n FROM record_items WHERE user_id = ? GROUP BY connection_id, kind", userId) {
            Triple(it.string("connection_id"), it.string("kind"), it.int("n"))
        }
    }.groupBy { it.first }.mapValues { (_, rows) ->
        rows.mapNotNull { (_, kind, n) -> RecordKind.entries.firstOrNull { it.name == kind }?.let { it to n } }.toMap()
    }

    private class Raw(val id: String, val userId: String, val provider: String, val createdAt: Long, val lastSync: Long?, val lastAttempt: Long?, val data: String)

    private fun com.health.server.db.Row.toRaw() = Raw(
        string("id"), string("user_id"), string("provider"), long("created_at"), longOrNull("last_sync_at"), longOrNull("last_attempt_at"), string("data"),
    )

    private fun open(r: Raw): Connection? = sealedOrNull {
        Connection(
            r.id, r.userId, RecordProvider.valueOf(r.provider), r.createdAt, r.lastSync, r.lastAttempt,
            ApiJson.decodeFromString(Access.serializer(), box.open(r.userId, r.data, connectionContext(r.userId, r.id))),
        )
    }

    private fun seal(access: Access, userId: String, id: String) = box.seal(userId, ApiJson.encodeToString(Access.serializer(), access), connectionContext(userId, id))

    // ---- Items

    suspend fun items(userId: String, kind: RecordKind? = null, connectionId: String? = null): List<RecordItem> {
        val rows = db.tx {
            query(
                "SELECT id, connection_id, data FROM record_items WHERE user_id = ?" +
                    (if (kind != null) " AND kind = ?" else "") + (if (connectionId != null) " AND connection_id = ?" else ""),
                *listOfNotNull(userId, kind?.name, connectionId).toTypedArray(),
            ) { Triple(it.string("id"), it.string("connection_id"), it.string("data")) }
        }
        return rows.mapNotNull { (id, connection, data) ->
            sealedOrNull { ApiJson.decodeFromString(RecordItem.serializer(), box.open(userId, data, itemContext(userId, id))).copy(id = id, connectionId = connection) }
        }.sortedWith(compareByDescending<RecordItem> { it.date ?: "" }.thenByDescending { it.at ?: 0L }.thenBy { it.title.lowercase() })
    }

    /**
     * Saves what a sync read for [kinds] (each [Fhir.Mapped] in place of the one with its key, or
     * new) and, for the kinds in [complete], removes what's no longer there. Returns the items removed.
     */
    suspend fun replace(userId: String, connectionId: String, mapped: List<Fhir.Mapped>, complete: Set<RecordKind>): Int {
        val now = clock()
        return db.tx {
            val existing = query("SELECT id, source_key, kind FROM record_items WHERE user_id = ? AND connection_id = ?", userId, connectionId) {
                Triple(it.string("id"), it.string("source_key"), it.string("kind"))
            }
            val byKey = existing.associate { it.second to it.first }
            for (m in mapped) {
                val id = byKey[m.key]
                val rowId = id ?: Random.id()
                val sealed = box.seal(userId, ApiJson.encodeToString(RecordItem.serializer(), m.item.copy(id = "", connectionId = "")), itemContext(userId, rowId))
                if (id != null) {
                    update("UPDATE record_items SET kind = ?, date = ?, at = ?, data = ?, updated_at = ? WHERE id = ?", m.item.kind, m.item.date, m.item.at, sealed, now, id)
                } else {
                    update(
                        "INSERT INTO record_items (id, user_id, connection_id, source_key, kind, date, at, data, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        rowId, userId, connectionId, m.key, m.item.kind, m.item.date, m.item.at, sealed, now,
                    )
                }
            }
            val seen = mapped.map { it.key }.toSet()
            val gone = existing.filter { (_, key, kind) -> key !in seen && complete.any { it.name == kind } }
            gone.forEach { (id, _, _) -> update("DELETE FROM record_items WHERE id = ?", id) }
            gone.size
        }
    }

    // ---- An insurer's claims and coverage

    /** How many claims each of the person's connections brought in. */
    suspend fun claimCounts(userId: String): Map<String, Int> = db.tx {
        query("SELECT connection_id, COUNT(*) AS n FROM record_claims WHERE user_id = ? AND kind = ? GROUP BY connection_id", userId, CLAIM) {
            it.string("connection_id") to it.int("n")
        }
    }.toMap()

    private class ClaimRow(val id: String, val connectionId: String, val noticeAt: Long?, val seenAt: Long?, val dismissedAt: Long?, val data: String)

    private fun com.health.server.db.Row.toClaimRow() = ClaimRow(
        string("id"), string("connection_id"), longOrNull("notice_at"), longOrNull("seen_at"), longOrNull("dismissed_at"), string("data"),
    )

    private fun openClaim(userId: String, r: ClaimRow): Claim? = sealedOrNull {
        ApiJson.decodeFromString(Claim.serializer(), box.open(userId, r.data, claimContext(userId, r.id)))
            .copy(id = r.id, connectionId = r.connectionId, deniedSeenAt = r.noticeAt, seenAt = r.seenAt, dismissedAt = r.dismissedAt)
    }

    /**
     * The person's claims, newest first: with [since] (a day, "YYYY-MM-DD"), those whose care was
     * on or after it (and those without a day); with [from] and [to], only those days.
     */
    suspend fun claims(userId: String, since: String? = null, from: String? = null, to: String? = null): List<Claim> {
        val days = from != null && to != null
        val rows = db.tx {
            query(
                "SELECT id, connection_id, notice_at, seen_at, dismissed_at, data FROM record_claims WHERE user_id = ? AND kind = ?" +
                    (if (since != null) " AND (date IS NULL OR date >= ?)" else "") +
                    (if (days) " AND date >= ? AND date <= ?" else ""),
                *listOfNotNull(userId, CLAIM, since, from.takeIf { days }, to.takeIf { days }).toTypedArray(),
            ) { it.toClaimRow() }
        }
        return rows.mapNotNull { openClaim(userId, it) }.sortedWith(CLAIM_ORDER)
    }

    suspend fun claim(userId: String, id: String): Claim? = db.tx {
        one("SELECT id, connection_id, notice_at, seen_at, dismissed_at, data FROM record_claims WHERE user_id = ? AND kind = ? AND id = ?", userId, CLAIM, id) { it.toClaimRow() }
    }?.let { openClaim(userId, it) }

    /** Denials first seen here since [since], not opened or put away: for Right now and the phone's notification. */
    suspend fun newDenials(userId: String, since: Long): List<Claim> = db.tx {
        query(
            "SELECT id, connection_id, notice_at, seen_at, dismissed_at, data FROM record_claims " +
                "WHERE user_id = ? AND kind = ? AND notice_at >= ? AND seen_at IS NULL AND dismissed_at IS NULL",
            userId, CLAIM, since,
        ) { it.toClaimRow() }
    }.mapNotNull { openClaim(userId, it) }.filter { it.status == ClaimStatus.DENIED }.sortedByDescending { it.deniedSeenAt ?: 0L }

    /** Marks claim [id] seen (or, with none, every claim); false when there's no such claim. */
    suspend fun claimSeen(userId: String, id: String?): Boolean {
        val now = clock()
        return db.tx {
            if (id == null) {
                update("UPDATE record_claims SET seen_at = ? WHERE user_id = ? AND kind = ? AND seen_at IS NULL", now, userId, CLAIM)
                true
            } else {
                update("UPDATE record_claims SET seen_at = COALESCE(seen_at, ?) WHERE user_id = ? AND kind = ? AND id = ?", now, userId, CLAIM, id) > 0
            }
        }
    }

    /** Puts claim [id] away (seen too); false when there's no such claim. */
    suspend fun claimDismissed(userId: String, id: String): Boolean {
        val now = clock()
        return db.tx {
            update(
                "UPDATE record_claims SET dismissed_at = COALESCE(dismissed_at, ?), seen_at = COALESCE(seen_at, ?) WHERE user_id = ? AND kind = ? AND id = ?",
                now, now, userId, CLAIM, id,
            ) > 0
        }
    }

    /** The plans the person is covered by: current ones first. */
    suspend fun coverage(userId: String): List<CoverageSummary> {
        val rows = db.tx {
            query("SELECT id, connection_id, data FROM record_claims WHERE user_id = ? AND kind = ?", userId, COVERAGE) {
                Triple(it.string("id"), it.string("connection_id"), it.string("data"))
            }
        }
        return rows.mapNotNull { (id, connection, data) ->
            sealedOrNull { ApiJson.decodeFromString(CoverageSummary.serializer(), box.open(userId, data, claimContext(userId, id))).copy(id = id, connectionId = connection) }
        }.sortedWith(compareByDescending<CoverageSummary> { it.active }.thenByDescending { it.memberSince ?: "" })
    }

    /**
     * Saves what a sync read: each claim and plan in place of the one with its key, or new; with
     * [claimsComplete] / [coverageComplete], what's no longer there goes. A claim that's denied now
     * and wasn't before (or is new) is marked as a new denial, to tell the person once. At a
     * connection's [firstImport], only those processed (or, without that, cared for) on or after
     * [recentSince] are, so years of history don't all arrive as news. Returns how many are new denials.
     */
    suspend fun replaceClaims(
        userId: String,
        connectionId: String,
        claims: List<Carin.MappedClaim>,
        coverage: List<Carin.MappedCoverage>,
        claimsComplete: Boolean,
        coverageComplete: Boolean,
        firstImport: Boolean,
        recentSince: String,
    ): Int {
        val now = clock()
        return db.tx {
            class Old(val id: String, val key: String, val kind: String, val noticeAt: Long?, val data: String)
            val existing = query("SELECT id, source_key, kind, notice_at, data FROM record_claims WHERE user_id = ? AND connection_id = ?", userId, connectionId) {
                Old(it.string("id"), it.string("source_key"), it.string("kind"), it.longOrNull("notice_at"), it.string("data"))
            }.associateBy { it.key }
            var news = 0
            for (m in claims) {
                val old = existing[m.key]
                val rowId = old?.id ?: Random.id()
                val denied = m.claim.status == ClaimStatus.DENIED
                val wasDenied = old != null && runCatching {
                    ApiJson.decodeFromString(Claim.serializer(), box.open(userId, old.data, claimContext(userId, old.id))).status == ClaimStatus.DENIED
                }.getOrDefault(false)
                val recent = (m.claim.processedOn ?: m.claim.serviceDate ?: "") >= recentSince
                val fresh = denied && !wasDenied && (!firstImport || old != null || recent)
                val notice = when {
                    !denied -> null
                    fresh -> now
                    else -> old?.noticeAt
                }
                if (fresh) news++
                val sealed = box.seal(
                    userId,
                    ApiJson.encodeToString(Claim.serializer(), m.claim.copy(id = "", connectionId = "", deniedSeenAt = null, seenAt = null, dismissedAt = null)),
                    claimContext(userId, rowId),
                )
                when {
                    // Newly denied: news again, until it's opened or put away.
                    old != null && fresh -> update(
                        "UPDATE record_claims SET kind = ?, date = ?, notice_at = ?, seen_at = NULL, dismissed_at = NULL, data = ?, updated_at = ? WHERE id = ?",
                        CLAIM, m.claim.serviceDate, notice, sealed, now, rowId,
                    )
                    old != null -> update(
                        "UPDATE record_claims SET kind = ?, date = ?, notice_at = ?, data = ?, updated_at = ? WHERE id = ?",
                        CLAIM, m.claim.serviceDate, notice, sealed, now, rowId,
                    )
                    else -> update(
                        "INSERT INTO record_claims (id, user_id, connection_id, source_key, kind, date, notice_at, data, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        rowId, userId, connectionId, m.key, CLAIM, m.claim.serviceDate, notice, sealed, now,
                    )
                }
            }
            for (m in coverage) {
                val old = existing[m.key]
                val rowId = old?.id ?: Random.id()
                val sealed = box.seal(userId, ApiJson.encodeToString(CoverageSummary.serializer(), m.coverage.copy(id = "", connectionId = "")), claimContext(userId, rowId))
                if (old != null) {
                    update("UPDATE record_claims SET kind = ?, date = ?, data = ?, updated_at = ? WHERE id = ?", COVERAGE, m.coverage.memberSince, sealed, now, rowId)
                } else {
                    update(
                        "INSERT INTO record_claims (id, user_id, connection_id, source_key, kind, date, data, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        rowId, userId, connectionId, m.key, COVERAGE, m.coverage.memberSince, sealed, now,
                    )
                }
            }
            val kept = (claims.map { it.key } + coverage.map { it.key }).toSet()
            existing.values.filter { o -> o.key !in kept && ((o.kind == CLAIM && claimsComplete) || (o.kind == COVERAGE && coverageComplete)) }
                .forEach { update("DELETE FROM record_claims WHERE id = ?", it.id) }
            news
        }
    }


    // ---- Sign-ins on their way

    /** Keeps a sign-in for ten minutes, by a hash of its [state]. */
    suspend fun startPending(userId: String, state: String, pending: Pending, ttlMs: Long) {
        val hash = hashOf(state)
        val now = clock()
        db.tx {
            update("DELETE FROM record_pending WHERE expires_at < ?", now)
            // Someone opening sign-in after sign-in keeps their last few.
            update(
                "DELETE FROM record_pending WHERE user_id = ? AND state_hash NOT IN (SELECT state_hash FROM record_pending WHERE user_id = ? ORDER BY created_at DESC LIMIT 9)",
                userId, userId,
            )
            update(
                "INSERT INTO record_pending (state_hash, user_id, data, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
                hash, userId, server.seal(ApiJson.encodeToString(Pending.serializer(), pending), pendingContext(userId, hash)), now, now + ttlMs,
            )
        }
    }

    /** The sign-in [state] belongs to, and whose it is, once: it's gone after (and never if it expired). */
    suspend fun finishPending(state: String): Pair<String, Pending>? {
        val hash = hashOf(state)
        val now = clock()
        val row = db.tx {
            val found = one("SELECT user_id, data, expires_at FROM record_pending WHERE state_hash = ?", hash) {
                Triple(it.string("user_id"), it.string("data"), it.long("expires_at"))
            }
            if (found != null) update("DELETE FROM record_pending WHERE state_hash = ?", hash)
            found
        } ?: return null
        if (row.third < now) return null
        return runCatching { row.first to ApiJson.decodeFromString(Pending.serializer(), server.open(row.second, pendingContext(row.first, hash))) }.getOrNull()
    }

    private fun hashOf(state: String) = sha256("records:$state").hex()

    companion object {
        const val CLAIM = "claim"
        const val COVERAGE = "coverage"

        /** Newest care first; then the newest processed. */
        val CLAIM_ORDER: Comparator<Claim> = compareByDescending<Claim> { it.serviceDate ?: it.processedOn ?: "" }
            .thenByDescending { it.processedOn ?: "" }
            .thenBy { it.id }
    }

    // ---- Epic's list of organizations (public)

    suspend fun directory(provider: RecordProvider): Pair<String, Long>? = db.tx {
        one("SELECT data, fetched_at FROM record_directory WHERE provider = ?", provider) { it.string("data") to it.long("fetched_at") }
    }

    suspend fun saveDirectory(provider: RecordProvider, data: String) = db.tx {
        update("INSERT OR REPLACE INTO record_directory (provider, data, fetched_at) VALUES (?, ?, ?)", provider, data, clock())
    }
}
