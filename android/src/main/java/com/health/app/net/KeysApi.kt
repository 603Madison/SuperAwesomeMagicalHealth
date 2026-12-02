package com.health.app.net

import com.health.api.ApiJson
import com.health.api.OwnKeyConfirm
import com.health.api.OwnKeySetup
import com.health.api.OwnKeyStatus
import com.health.api.OwnKeyUnlock
import kotlinx.serialization.builtins.serializer

/*
 * You › Security › Your own key (docs/API.md, "Your own key"): single sign-on accounts can lock
 * their sealed data with a key only their signed-in devices hold. Always the person's own, never
 * through a share: call these on [com.health.app.Container.api].
 */

/** Where the person's own key stands, as this sign-in sees it (waiting devices only to one that has the key). */
suspend fun ServerApi.ownKey(): OwnKeyStatus = get("${base()}/api/keys", OwnKeyStatus.serializer())

/** A new key (turning it on), or a new recovery key (on and unlocked): shown once, nothing saved until [confirmOwnKey]. */
suspend fun ServerApi.startOwnKey(): OwnKeySetup = send("POST", "${base()}/api/keys/start", "{}", OwnKeySetup.serializer())

/** The groups the setup asked for, in its order: saved (400 when they don't match). */
suspend fun ServerApi.confirmOwnKey(setupId: String, groups: List<String>): OwnKeyStatus =
    send("POST", "${base()}/api/keys/confirm", ApiJson.encodeToString(OwnKeyConfirm.serializer(), OwnKeyConfirm(setupId, groups)), OwnKeyStatus.serializer())

/** Back to the server's key (from a sign-in that has the key). */
suspend fun ServerApi.turnOffOwnKey(): OwnKeyStatus = send("POST", "${base()}/api/keys/off", "{}", OwnKeyStatus.serializer())

/** Unlocks this sign-in with the recovery key (any case, spaces or dashes; 400 when it's wrong). */
suspend fun ServerApi.unlockOwnKey(recoveryKey: String): OwnKeyStatus =
    send("POST", "${base()}/api/keys/unlock", ApiJson.encodeToString(OwnKeyUnlock.serializer(), OwnKeyUnlock(recoveryKey)), OwnKeyStatus.serializer())

/** Gives the waiting sign-in [id] the key. */
suspend fun ServerApi.approveKeyDevice(id: String): OwnKeyStatus =
    send("POST", "${base()}/api/keys/devices/${enc(id)}/approve", "{}", OwnKeyStatus.serializer())

/** "Not me": the waiting sign-in [id] is signed out. */
suspend fun ServerApi.refuseKeyDevice(id: String): OwnKeyStatus =
    send("DELETE", "${base()}/api/keys/devices/${enc(id)}", null, OwnKeyStatus.serializer())

/** The one-time offer after the first-run notice, put away. */
suspend fun ServerApi.putAwayKeyOffer() = send("POST", "${base()}/api/keys/offer", "{}", Unit.serializer())

/**
 * Like [com.health.app.attempt], for a part a screen would otherwise fill with a default: something
 * locked with an own key (423) isn't swallowed into an empty list as if it were real, but thrown
 * on, so the screen shows the locked card in its place.
 */
inline fun <R> attemptUnlessLocked(block: () -> R): Result<R> = com.health.app.attempt(block).onFailure { if (it is LockedException) throw it }
