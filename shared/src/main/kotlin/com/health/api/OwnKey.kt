package com.health.api

import kotlinx.serialization.Serializable

/**
 * "Lock my data with my own key" (Security; single sign-on accounts only). Where a person's own
 * key stands: [OFF] (the server's key, as for everyone else), [TURNING_ON] and [TURNING_OFF]
 * while their sealed data is re-sealed in the background ([OwnKeyStatus.progress]), [ON].
 */
@Serializable
enum class OwnKeyState { OFF, TURNING_ON, ON, TURNING_OFF }

/** How far turning it on or off has got: sealed things re-sealed so far, of all of them. */
@Serializable
data class OwnKeyProgress(val done: Int, val total: Int)

/**
 * A sign-in waiting for this person's key: a new browser or app (or a key or connector link made
 * before it was on, or since without the key). Approving it from a signed-in device gives it the
 * key (`POST /api/keys/devices/{id}/approve`); "Not me" signs it out (`DELETE /api/keys/devices/{id}`).
 */
@Serializable
data class KeyDeviceRequest(
    /** The waiting sign-in's id (as in the list of sign-ins). */
    val id: String,
    val kind: SessionKind,
    /** Its name: "Firefox on Windows", the phone's name, a connector link's name. */
    val device: String,
    /** The address it asked from, as the server saw it (never looked up anywhere). */
    val ip: String? = null,
    /** A rough device from the browser or app that asked ("Firefox on Windows", "The Android app"). */
    val agent: String? = null,
    val method: SignInMethod? = null,
    /** When it first asked. */
    val at: Long,
)

/**
 * `GET /api/keys`: this person's own key, as this sign-in sees it. [unlocked] false: this sign-in
 * doesn't have the key yet, so sealed areas answer 423 with [ErrorBody.code] "locked" and the apps
 * show [lockedText] there; everything not sealed works as usual.
 */
@Serializable
data class OwnKeyStatus(
    /** Whether this account can turn it on: single sign-on accounts only (not password accounts, not the break-glass admin). */
    val available: Boolean,
    /** Why not, in plain words, when it isn't [available]. */
    val unavailableReason: String? = null,
    val state: OwnKeyState = OwnKeyState.OFF,
    /** This sign-in has the key (always true while [state] is OFF). */
    val unlocked: Boolean = true,
    /** While turning on or off. */
    val progress: OwnKeyProgress? = null,
    /** When it was turned on. */
    val since: Long? = null,
    /** When the current recovery key was made. */
    val recoveryKeyAt: Long? = null,
    /** Sign-ins waiting for approval (listed only to a sign-in that has the key). */
    val devices: List<KeyDeviceRequest> = emptyList(),
    /** Background work waiting for one of the person's devices to check in: "Medical records", "Weekly digest", "Reminders". */
    val waiting: List<String> = emptyList(),
    /** Since when the oldest of [waiting] has waited. */
    val waitingSince: Long? = null,
    /** How long after a device's last request background work can still use the key (`SAMH_KEY_CACHE_HOURS`, 24 by default). */
    val cacheHours: Int = 24,
    /** What sealed areas say while this sign-in is locked. */
    val lockedText: String = OwnKeyText.LOCKED,
    /** What the key covers, and what it doesn't yet: shown with the setting. */
    val covers: String = OwnKeyText.COVERS,
    val notCovered: String = OwnKeyText.NOT_COVERED,
)

/** `POST /api/keys/start`: a new key (or a new recovery key), not saved until [OwnKeyConfirm]. */
@Serializable
data class OwnKeySetup(
    val setupId: String,
    /** Shown once, never again: eight groups of four letters and digits. */
    val recoveryKey: String,
    /** Which groups (1–8) the person types back to show they kept it. */
    val confirmGroups: List<Int>,
    val expiresAt: Long,
    /** The trade-offs, to show before they confirm (turning it on only). */
    val tradeOffs: List<String> = emptyList(),
    /** True: a new recovery key for a key that's on already (the old one stops working on confirm). */
    val newRecoveryKey: Boolean = false,
)

/** `POST /api/keys/confirm`: the groups asked for, in the order [OwnKeySetup.confirmGroups] lists them. */
@Serializable
data class OwnKeyConfirm(val setupId: String, val groups: List<String>)

/** `POST /api/keys/unlock`: this sign-in unlocked with the recovery key. */
@Serializable
data class OwnKeyUnlock(val recoveryKey: String)

object OwnKeyText {
    const val LOCKED = "Locked: approve from your phone or enter your recovery key"
    const val LOCKED_SHARE = "This is locked with their own key. Once you turn on your own key (Security), it follows the next time they open the app."
    const val COVERS = "Your diary and health modules, medications, supplies, medical records and claims, " +
        "health alerts, progress photos, meditation sessions, your settings, digests and access history."
    const val NOT_COVERED = "Not yet: what devices measure (heart rate, sleep, steps, workouts), food, water and drinks, " +
        "weight and body measurements, blood pressure and glucose, habits and the daily check-in stay protected by the " +
        "server's own encryption for now, so the server can work out your days and trends."
    val TRADE_OFFS = listOf(
        "Only your signed-in devices can open your data, so an admin can't.",
        "A new device needs approving from one already signed in, or your recovery key.",
        "Background work (medical records and claims syncs, the weekly digest, reminders) waits until one of your devices checks in.",
        "If you lose every signed-in device and your recovery key, your data can't be recovered by anyone.",
        "Someone who controls the server machine could change its code to catch your key while you're signed in: " +
            "this stops casual and admin access, not a determined owner of the server.",
    )
}
