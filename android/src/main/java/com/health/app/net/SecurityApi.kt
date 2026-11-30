package com.health.app.net

import com.health.api.AccessHistory
import com.health.api.ApiJson
import com.health.api.CodeRequest
import com.health.api.DisclaimerStatus
import com.health.api.IdleChange
import com.health.api.IdleSettings
import com.health.api.IdleSignOut
import com.health.api.RecoveryCodes
import com.health.api.SecurityOverview
import com.health.api.SignInSession
import com.health.api.SignedOut
import com.health.api.TwoFactorOff
import com.health.api.TwoFactorSetup
import com.health.api.TwoFactorStatus
import kotlinx.serialization.builtins.ListSerializer

/*
 * You › Security (docs/API.md, "Security"): two-factor sign-in, who's signed in, the access history,
 * signing out automatically (which the app mirrors with its own lock) and the first-run notice.
 * Always the person's own, never through a share: call these on [com.health.app.Container.api].
 */

suspend fun ServerApi.security(): SecurityOverview = get("${base()}/api/security", SecurityOverview.serializer())

suspend fun ServerApi.twoFactor(): TwoFactorStatus = get("${base()}/api/security/two-factor", TwoFactorStatus.serializer())

/** A new authenticator to add: nothing changes until [confirmTwoFactor] takes its first code. */
suspend fun ServerApi.setUpTwoFactor(): TwoFactorSetup =
    send("POST", "${base()}/api/security/two-factor/setup", "{}", TwoFactorSetup.serializer())

/** Turns two-factor on with the new app's first code: the recovery codes come back this once. */
suspend fun ServerApi.confirmTwoFactor(code: String): RecoveryCodes =
    send("POST", "${base()}/api/security/two-factor/confirm", ApiJson.encodeToString(CodeRequest.serializer(), CodeRequest(code)), RecoveryCodes.serializer())

/** Ten new recovery codes for a current code; the old ones stop working. */
suspend fun ServerApi.newRecoveryCodes(code: String): RecoveryCodes =
    send("POST", "${base()}/api/security/two-factor/recovery-codes", ApiJson.encodeToString(CodeRequest.serializer(), CodeRequest(code)), RecoveryCodes.serializer())

suspend fun ServerApi.turnOffTwoFactor(password: String, code: String): TwoFactorStatus =
    send("POST", "${base()}/api/security/two-factor/off", ApiJson.encodeToString(TwoFactorOff.serializer(), TwoFactorOff(password, code)), TwoFactorStatus.serializer())

suspend fun ServerApi.accessHistory(days: Int): AccessHistory = get("${base()}/api/security/history?days=$days", AccessHistory.serializer())

suspend fun ServerApi.signInSessions(): List<SignInSession> = get("${base()}/api/security/sessions", ListSerializer(SignInSession.serializer()))

suspend fun ServerApi.signOutSession(id: String): SignedOut = send("DELETE", "${base()}/api/security/sessions/${enc(id)}", null, SignedOut.serializer())

suspend fun ServerApi.signOutOthers(): SignedOut = send("POST", "${base()}/api/security/sessions/sign-out-others", "{}", SignedOut.serializer())

suspend fun ServerApi.idleSignOut(): IdleSettings = get("${base()}/api/security/idle", IdleSettings.serializer())

suspend fun ServerApi.setIdleSignOut(choice: IdleSignOut): IdleSettings =
    send("PUT", "${base()}/api/security/idle", ApiJson.encodeToString(IdleChange.serializer(), IdleChange(choice)), IdleSettings.serializer())

/** The first-run notice's "Got it". */
suspend fun ServerApi.acknowledgeDisclaimer(): DisclaimerStatus = send("POST", "${base()}/api/security/disclaimer", "{}", DisclaimerStatus.serializer())
