package com.health.app.net

import com.health.api.ApiJson
import com.health.api.Passkey
import com.health.api.PasskeyAdd
import com.health.api.PasskeyConfirm
import com.health.api.PasskeyConfirmed
import com.health.api.PasskeyList
import com.health.api.PasskeyOptions
import com.health.api.PasskeyRename
import com.health.api.PasskeySignIn
import com.health.api.PasskeySignInStart
import com.health.api.SignedIn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/*
 * Passkeys (docs/API.md, "Passkeys"): signing in with one, and You › Security › Passkeys. What the
 * phone's Credential Manager is handed is the options' `publicKey` as JSON; what it answers goes
 * back as it is.
 */

/** The authenticator's answer (a PublicKeyCredential's JSON, as Credential Manager gives it) as an object. */
internal fun answerObject(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

/** What to sign for a sign-in: [username]'s passkeys, or any of this server's (chosen on the phone). */
suspend fun ServerApi.passkeyOptions(server: String, username: String?): PasskeyOptions = send(
    "POST", "$server/api/auth/passkey/options",
    ApiJson.encodeToString(PasskeySignInStart.serializer(), PasskeySignInStart(username?.trim()?.ifBlank { null })),
    PasskeyOptions.serializer(), auth = false,
)

/** The phone's answer to [token]'s options: the app's sign-in. */
suspend fun ServerApi.passkeySignIn(server: String, token: String, answer: String, deviceName: String): SignedIn = send(
    "POST", "$server/api/auth/passkey",
    ApiJson.encodeToString(PasskeySignIn.serializer(), PasskeySignIn(token, answerObject(answer), app = true, deviceName = deviceName)),
    SignedIn.serializer(), auth = false,
)

suspend fun ServerApi.passkeys(): PasskeyList = get("${base()}/api/security/passkeys", PasskeyList.serializer())

/** "It's you" with the password (and a code where two-factor is on), before adding one. */
suspend fun ServerApi.confirmForPasskeys(password: String, code: String?): PasskeyConfirmed = send(
    "POST", "${base()}/api/security/passkeys/confirm",
    ApiJson.encodeToString(PasskeyConfirm.serializer(), PasskeyConfirm(password = password, code = code?.ifBlank { null })),
    PasskeyConfirmed.serializer(),
)

/** What to sign to confirm it's them with a passkey already on the account. */
suspend fun ServerApi.confirmPasskeyOptions(): PasskeyOptions =
    send("POST", "${base()}/api/security/passkeys/confirm/options", "{}", PasskeyOptions.serializer())

suspend fun ServerApi.confirmWithPasskey(token: String, answer: String): PasskeyConfirmed = send(
    "POST", "${base()}/api/security/passkeys/confirm",
    ApiJson.encodeToString(PasskeyConfirm.serializer(), PasskeyConfirm(token = token, credential = answerObject(answer))),
    PasskeyConfirmed.serializer(),
)

/** What the phone is asked to make (403 "confirm_first" until it's confirmed). */
suspend fun ServerApi.addPasskeyOptions(): PasskeyOptions = send("POST", "${base()}/api/security/passkeys/options", "{}", PasskeyOptions.serializer())

suspend fun ServerApi.addPasskey(token: String, answer: String, name: String): Passkey = send(
    "POST", "${base()}/api/security/passkeys",
    ApiJson.encodeToString(PasskeyAdd.serializer(), PasskeyAdd(token, answerObject(answer), name)),
    Passkey.serializer(),
)

suspend fun ServerApi.renamePasskey(id: String, name: String): Passkey = send(
    "PATCH", "${base()}/api/security/passkeys/${enc(id)}", ApiJson.encodeToString(PasskeyRename.serializer(), PasskeyRename(name)), Passkey.serializer(),
)

suspend fun ServerApi.removePasskey(id: String): PasskeyList = send("DELETE", "${base()}/api/security/passkeys/${enc(id)}", null, PasskeyList.serializer())
