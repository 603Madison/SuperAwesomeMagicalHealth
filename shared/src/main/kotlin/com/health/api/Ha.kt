package com.health.api

import kotlinx.serialization.Serializable

/**
 * High availability (docs/API.md, "High availability"): two of the owner's own servers, a main
 * that takes every change and a standby that copies them within seconds and takes over when the
 * main has been gone for the failover wait. Nothing goes anywhere but those two servers.
 */
@Serializable
enum class HaRole {
    /** Not paired: an ordinary server. */
    ALONE,
    /** Takes every change, and sends them to the standby. */
    MAIN,
    /** Copies the main's changes; answers reads, and refuses changes (409, code "standby"). */
    STANDBY,
}

/**
 * `GET /api/ha` (no sign-in, for the apps): which server this is, and both addresses. Each
 * /api answer of a paired server also says `X-SAMH-Role` and `X-SAMH-Term`; the apps send back
 * the highest term they've seen as `X-SAMH-Term`, so an old main that comes back hears of the
 * new one.
 */
@Serializable
data class HaInfo(
    val role: HaRole = HaRole.ALONE,
    /** Raised each time a server becomes the main: the highest one is the main now. */
    val term: Long = 0,
    /** Where changes go: this server's address when it's the main, the other one's on a standby. */
    val main: String? = null,
    /** Both servers' addresses (this one first), for the apps to keep. Empty when not paired. */
    val servers: List<String> = emptyList(),
    /** True on a standby (and briefly on a main handing over): changes are refused here. */
    val readOnly: Boolean = false,
)

/** What a paired server is doing, for Admin › Server › High availability. */
@Serializable
enum class HaState {
    ALONE,
    /** The main, with its standby keeping up. */
    MAIN,
    /** The main, but the standby hasn't been in touch lately. */
    STANDBY_AWAY,
    /** A standby copying the main's whole database and photos (the first time, or after falling too far behind). */
    COPYING,
    /** A standby with changes still to copy. */
    CATCHING_UP,
    /** A standby that has everything. */
    IN_SYNC,
    /** A standby that can't reach its main (it takes over once the failover wait has gone by). */
    MAIN_AWAY,
    /** Paused by an admin: nothing is copied, and the standby doesn't take over. */
    PAUSED,
    /** The two servers run different versions: copying waits until both are updated. */
    VERSION_MISMATCH,
    /** An old main sending what it took while it was cut off to the new main. */
    RECONCILING,
    /** A main handing over to its standby: changes wait a few seconds. */
    HANDING_OVER,
    /** The other server doesn't know this pairing any more: unpair here, and pair again. */
    PAIRING_LOST,
}

@Serializable
enum class HaEventKind { PAIRED, PROMOTED, FAILOVER, DEMOTED, RECONCILED, COPIED, PAUSED, RESUMED, UNPAIRED, VERSION_MISMATCH, SETTINGS }

/** One thing that happened to the pairing (who or what did it; never anyone's data). */
@Serializable
data class HaEvent(
    val at: Long,
    val kind: HaEventKind,
    val detail: String,
    /** The admin who did it, or null when the server did it by itself. */
    val by: String? = null,
)

/** One change both servers made to the same row while they were cut off: which one was kept. Table and times only. */
@Serializable
data class HaConflict(
    val table: String,
    /** When the old main changed it. */
    val theirsAt: Long,
    /** When this server (the new main) changed it. */
    val oursAt: Long,
    /** "theirs" (the old main's change won, being later) or "ours". */
    val kept: String,
    /** What the old main did: "insert", "update" or "delete". */
    val change: String,
)

/** "Reconciled N changes, M conflicts": what an old main took while cut off, merged into this one. */
@Serializable
data class HaReconcileReport(
    val at: Long,
    /** The old main's term. */
    val fromTerm: Long,
    val changes: Int,
    val inserted: Int = 0,
    val updated: Int = 0,
    val deleted: Int = 0,
    /** Already the same here. */
    val unchanged: Int = 0,
    val conflicts: Int = 0,
    /** Rows that couldn't go in (their account or device was removed here meanwhile). */
    val skipped: Int = 0,
    val items: List<HaConflict> = emptyList(),
)

@Serializable
data class HaCopyProgress(val bytes: Long, val total: Long, val files: Int = 0)

/** `GET /api/admin/ha`: Admin › Server › High availability. */
@Serializable
data class HaStatus(
    val role: HaRole,
    val term: Long,
    val state: HaState,
    /** In plain words, when something needs the admin ("The main hasn't answered since 14:02"). */
    val problem: String? = null,
    /** This server's own address, as the other one reaches it. */
    val thisUrl: String? = null,
    val peerUrl: String? = null,
    val pairedAt: Long? = null,
    /** The database's schema version and the server's, which must match the other server's. */
    val schema: Int,
    val version: String,
    /** A short value derived from this server's key (never the key): both servers must show the same. */
    val keyId: String,
    /** The change numbers: the last one made (main) or known on the main (standby), and the last copied. */
    val lastSeq: Long = 0,
    val appliedSeq: Long = 0,
    val lagChanges: Long = 0,
    val lagSeconds: Long = 0,
    /** The other server's last word: the standby's last request (main), the main's last answer or heartbeat (standby). */
    val lastContactAt: Long? = null,
    /** Changes kept for the standby, and the oldest one still kept (main). */
    val logChanges: Long = 0,
    val failoverWaitMinutes: Int = 10,
    val autoFailover: Boolean = true,
    /** When this standby takes over if the main stays silent (null: it wouldn't). */
    val failoverAt: Long? = null,
    val paused: Boolean = false,
    val copy: HaCopyProgress? = null,
    /** Photos still to fetch from the main. */
    val filesPending: Int = 0,
    /** `SAMH_ALLOW_HTTP` is on, so the other server may be reached over plain HTTP (development only). */
    val allowHttp: Boolean = false,
    val reports: List<HaReconcileReport> = emptyList(),
    val events: List<HaEvent> = emptyList(),
)

/** `POST /api/admin/ha/pairing-code` (on the server to be the main): shown once, for 10 minutes, used once. */
@Serializable
data class HaPairingCode(val code: String, val expiresAt: Long, val mainUrl: String)

/**
 * `POST /api/admin/ha/pair` (on the server to be the standby): everything on this server is
 * replaced by the main's, so [confirm] must be true. [thisUrl]: how the main reaches this server
 * (its public address if empty).
 */
@Serializable
data class HaPairRequest(val mainUrl: String, val code: String, val thisUrl: String? = null, val confirm: Boolean = false)

/** Promote, make this the standby, unpair: [confirm] must be true. [force]: promote though the main doesn't answer. */
@Serializable
data class HaConfirm(val confirm: Boolean = false, val force: Boolean = false)

@Serializable
data class HaPause(val paused: Boolean)

@Serializable
data class HaSettingsChange(
    /** How long the standby waits without hearing from the main before taking over: 2 to 1440 minutes. */
    val failoverWaitMinutes: Int? = null,
    /** Whether the standby takes over by itself at all (off: only an admin's Promote does). */
    val autoFailover: Boolean? = null,
)

/** What the apps and the web app say on a standby. */
object HaText {
    const val STANDBY = "This is the standby server: it shows everything, but changes are made on the main."
    const val STANDBY_BANNER = "You're on the standby server. Everything is here to read; to change anything, use the main."
    const val HANDING_OVER = "This server is handing over to the other one: try again in a moment."
}
