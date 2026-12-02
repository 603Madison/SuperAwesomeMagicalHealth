package com.health.server.ha

import com.health.api.HaRole
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the two servers say to each other (all of it signed and sealed, but [Hello]). */
internal val PeerJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** `GET /api/replication/hello` (no signature): enough to check a pairing can work before it's tried. Nothing personal. */
@Serializable
data class Hello(val keyId: String, val schema: Int, val version: String, val role: HaRole, val term: Long)

/** `POST /api/replication/pair`, from the server becoming the standby. */
@Serializable
data class PairOffer(val code: String, val standbyUrl: String, val proof: String, val schema: Int, val version: String)

@Serializable
data class PairAnswer(val pairId: String, val wrappedKey: String, val term: Long, val termId: String, val termStart: Long, val failoverWaitMs: Long, val autoFailover: Boolean)

/** Where a server stands: sent with every heartbeat, both ways. */
@Serializable
data class PeerState(
    val role: HaRole,
    val term: Long,
    val termId: String,
    /** The first change number of [term] on its main. */
    val termStart: Long,
    /** The last change made (a main) or copied (a standby). */
    val seq: Long,
    val schema: Int,
    val handingOver: Boolean = false,
)

/** One change from the main's log, as it was written (the row as JSON, as SQLite made it). */
@Serializable
data class Change(val seq: Long, val t: String, val pk: String, val op: String, val row: String? = null, val at: Long)

/** `GET /api/replication/changes?after=…`: the next changes after the standby's last, or none after waiting. */
@Serializable
data class Changes(
    val state: PeerState,
    val changes: List<Change> = emptyList(),
    /** The standby is too far behind (what it needs was trimmed): it takes a whole copy again. */
    val recopy: Boolean = false,
    /** The main's admin paused copying. */
    val paused: Boolean = false,
    val failoverWaitMs: Long? = null,
    val autoFailover: Boolean? = null,
)

/** A whole copy, ready on the main: the database (encrypted with the shared key) as of change [seq]. */
@Serializable
data class CopyInfo(val id: String, val seq: Long, val size: Long, val schema: Int)

@Serializable
data class FileEntry(val path: String, val size: Long, val mtime: Long)

@Serializable
data class FileList(val files: List<FileEntry>)

/** `POST /api/replication/handover`: the standby asks the main to hand over for [term]. */
@Serializable
data class Handover(val term: Long)

@Serializable
data class HandoverAnswer(val finalSeq: Long)

/** `POST /api/replication/step-down`: a newer main tells the old one; also what a reconcile says it's from. */
@Serializable
data class StepDown(val term: Long, val termId: String, val termStart: Long)

/** `POST /api/replication/reconcile`: what an old main took after [after] (its term [fromTerm]), for the new main to merge. */
@Serializable
data class Reconcile(val fromTerm: Long, val after: Long, val changes: List<Change>)

@Serializable
data class PeerSettings(val failoverWaitMs: Long, val autoFailover: Boolean)

@Serializable
data class Ok(val ok: Boolean = true)
