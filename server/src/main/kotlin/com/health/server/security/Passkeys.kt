package com.health.server.security

import com.health.api.AccessKind
import com.health.api.Passkey
import com.health.api.PasskeyAdd
import com.health.api.PasskeyConfirm
import com.health.api.PasskeyList
import com.health.api.PasskeyOptions
import com.health.api.PasskeyText
import com.health.api.User
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.Principal
import com.health.server.auth.clientAddress
import com.health.server.auth.publicBase
import com.health.server.util.Random
import com.health.server.util.base64Url
import com.webauthn4j.WebAuthnManager
import com.webauthn4j.converter.AttestedCredentialDataConverter
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.credential.CredentialRecordImpl
import com.webauthn4j.data.AuthenticationData
import com.webauthn4j.data.AuthenticationParameters
import com.webauthn4j.data.AuthenticatorTransport
import com.webauthn4j.data.PublicKeyCredentialParameters
import com.webauthn4j.data.PublicKeyCredentialType
import com.webauthn4j.data.RegistrationParameters
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement
import com.webauthn4j.data.client.Origin
import com.webauthn4j.data.client.challenge.DefaultChallenge
import com.webauthn4j.server.ServerProperty
import com.webauthn4j.verifier.exception.MaliciousCounterValueException
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Passkeys (WebAuthn) for local accounts: a sign-in that takes the place of the password and the
 * code, since the device checks it's the person (user verification is required). Checked by
 * webauthn4j. Each is tied to the host of the server's public address (the RP ID); answers may come
 * from that address's page, or from the Android app signed with a certificate named in
 * `SAMH_ANDROID_CERT_SHA256` (served in `/.well-known/assetlinks.json`, so Android's Credential
 * Manager lets the app use the site's passkeys).
 *
 * The keys are public, so they're kept plainly in `passkeys` (and copied to a standby with the
 * rest). Challenges live in memory for five minutes and are used once; so is "it's you" before
 * adding one (ten minutes for the sign-in that confirmed it).
 */
class PasskeyService(private val services: Services) {
    private val log = LoggerFactory.getLogger("samh.passkeys")
    private val db get() = services.db
    private val clock get() = services.clock

    private val manager: WebAuthnManager = WebAuthnManager.createNonStrictWebAuthnManager()
    private val credentialData = AttestedCredentialDataConverter(ObjectConverter())

    /** One check at a time, so a signature counter only ever goes up. */
    private val lock = Mutex()

    enum class Purpose { SIGN_IN, CONFIRM, ADD }

    /** Who's asking ([rpId] and the [origins] answers may come from), and what they were asked. */
    data class Party(val rpId: String, val origins: Set<String>)

    private class Pending(
        val purpose: Purpose,
        val challenge: ByteArray,
        val party: Party,
        val userId: String?,
        val userHandle: String?,
        val createdAt: Long,
    )

    private val pending = ConcurrentHashMap<String, Pending>()

    /** Sign-ins (by session id) that confirmed it's them lately, and until when. */
    private val confirmed = ConcurrentHashMap<String, Long>()

    /** The Android app's origins (`android:apk-key-hash:…`) from its signing certificates. */
    val androidFingerprints: List<String> = services.config.androidCertSha256.mapNotNull { raw ->
        normalizeFingerprint(raw).also { if (it == null) log.warn("SAMH_ANDROID_CERT_SHA256: \"{}\" isn't a SHA-256 fingerprint (64 hex digits); left out", raw.take(100)) }
    }

    private val androidOrigins: Set<String> = androidFingerprints.map { "android:apk-key-hash:" + hexBytes(it).base64Url() }.toSet()

    data class Stored(
        val id: String,
        val userId: String,
        val credentialId: String,
        val userHandle: String,
        val rpId: String,
        val publicKey: String,
        val signCount: Long,
        val transports: List<String>,
        val aaguid: String?,
        val backupEligible: Boolean,
        val backedUp: Boolean,
        val name: String,
        val createdAt: Long,
        val lastUsedAt: Long?,
    ) {
        fun toApi() = Passkey(id, name, createdAt, lastUsedAt, transports, aaguid, synced = backupEligible)
    }

    // ---- Who and where ----

    /** Why [user] can't use passkeys, or null if they can: only accounts that sign in with a password here. */
    fun unavailable(user: User): String? = if (user.oidc || !user.hasPassword) PasskeyText.SSO else null

    /** The RP ID and origins for [call]: the host of the server's public address (null: an address without a name). */
    suspend fun party(call: ApplicationCall): Party? {
        val uri = runCatching { URI(publicBase(services, call)) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { named(it) } ?: return null
        val port = uri.port.takeIf { it != -1 && !(scheme == "https" && it == 443) && !(scheme == "http" && it == 80) }
        return Party(host, setOf("$scheme://$host" + (port?.let { ":$it" } ?: "")) + androidOrigins)
    }

    // ---- The person's passkeys ----

    suspend fun has(userId: String): Boolean = db.tx { one("SELECT 1 FROM passkeys WHERE user_id = ? LIMIT 1", userId) { true } } == true

    suspend fun stored(userId: String): List<Stored> = db.tx { query("SELECT * FROM passkeys WHERE user_id = ? ORDER BY created_at", userId, map = ::toStored) }

    private suspend fun byCredential(credentialId: String): Stored? = db.tx { one("SELECT * FROM passkeys WHERE credential_id = ?", credentialId, map = ::toStored) }

    suspend fun list(principal: Principal, call: ApplicationCall): PasskeyList {
        val user = principal.user
        unavailable(user)?.let { return PasskeyList(available = false, why = it) }
        val party = party(call) ?: return PasskeyList(available = false, why = PasskeyText.NO_NAME, passkeys = stored(user.id).map { it.toApi() })
        return PasskeyList(
            available = true,
            passkeys = stored(user.id).map { it.toApi() },
            rpId = party.rpId,
            confirmedUntil = confirmedUntil(principal),
            confirmNeedsCode = user.twoFactor,
        )
    }

    suspend fun rename(userId: String, id: String, name: String): Passkey {
        val clean = cleanName(name) ?: throw ApiError.badRequest("Give it a name")
        if (db.tx { update("UPDATE passkeys SET name = ? WHERE id = ? AND user_id = ?", clean, id, userId) } == 0) throw ApiError.notFound("That passkey isn't here any more")
        return stored(userId).first { it.id == id }.toApi()
    }

    /** Removes one (the last one too: the password, and its code, still sign in). */
    suspend fun remove(userId: String, id: String): Stored {
        val found = stored(userId).firstOrNull { it.id == id } ?: throw ApiError.notFound("That passkey isn't here any more")
        db.tx { update("DELETE FROM passkeys WHERE id = ? AND user_id = ?", id, userId) }
        return found
    }

    // ---- Signing in ----

    /** What the authenticator is asked to sign: [user]'s passkeys, or (none) any for this server, chosen on the device. */
    suspend fun signInOptions(call: ApplicationCall, user: User?): PasskeyOptions {
        val party = party(call) ?: throw ApiError.notFound(PasskeyText.NO_NAME)
        val allow = user?.takeIf { !it.disabled && unavailable(it) == null }?.let { stored(it.id) }.orEmpty()
        return requestOptions(start(Purpose.SIGN_IN, party, null, null), allow)
    }

    /**
     * Checks a sign-in's answer: the account it's for and the passkey used, or 401. Counted like
     * wrong passwords (from this address, for that account), and a passkey that didn't work goes in
     * the account's history.
     */
    suspend fun signIn(call: ApplicationCall, token: String, credential: JsonObject): Pair<User, Stored> {
        val pending = take(token, Purpose.SIGN_IN, null)
        return answer(call, pending, credential, null)
    }

    // ---- Confirming it's them, before adding one ----

    fun confirmedUntil(principal: Principal): Long? = confirmed[principal.session.id]?.takeIf { it > clock() }

    suspend fun confirmOptions(call: ApplicationCall, user: User): PasskeyOptions {
        unavailable(user)?.let { throw ApiError.badRequest(it) }
        val party = party(call) ?: throw ApiError.badRequest(PasskeyText.NO_NAME)
        val mine = stored(user.id)
        if (mine.isEmpty()) throw ApiError.badRequest("There's no passkey on this account yet: confirm with your password")
        return requestOptions(start(Purpose.CONFIRM, party, user.id, null), mine)
    }

    /** "It's you": the password (and a code where two-factor is on), or one of their passkeys. Counted like sign-in. */
    suspend fun confirm(call: ApplicationCall, principal: Principal, request: PasskeyConfirm): Long {
        val user = principal.user
        unavailable(user)?.let { throw ApiError.badRequest(it) }
        if (request.credential != null && request.token != null) {
            val pending = take(request.token!!, Purpose.CONFIRM, user.id)
            val (_, used) = answer(call, pending, request.credential!!, user.id)
            services.access.record(user.id, AccessKind.PASSKEY_USED, "You confirmed it's you with the passkey \"${used.name}\"", call.where(services), session = principal.session)
        } else {
            val password = request.password?.takeIf { it.isNotEmpty() } ?: throw ApiError.badRequest("Enter your password")
            val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
            val account = "user:${user.username.lowercase()}"
            val attempt = services.throttle.check(address, account)
            if (services.users.checkPassword(user.username, password) == null) {
                call.wrongPassword(services, user.id)
                throw ApiError.badRequest("The password is wrong")
            }
            services.throttle.succeeded(address, account, attempt)
            if (user.twoFactor) {
                val code = request.code?.takeIf { it.isNotBlank() } ?: throw ApiError(io.ktor.http.HttpStatusCode.BadRequest, "Enter the code from your authenticator app too", "code_needed")
                call.checkingCode(services, user.id) { services.twoFactor.verify(user.id, code) ?: throw ApiError.badRequest(WRONG_CODE) }
            }
        }
        val until = clock() + CONFIRMED_MS
        confirmed[principal.session.id] = until
        if (confirmed.size > MAX_PENDING) confirmed.entries.removeIf { it.value < clock() }
        return until
    }

    private fun requireConfirmed(principal: Principal) {
        if (confirmedUntil(principal) == null) throw ApiError(io.ktor.http.HttpStatusCode.Forbidden, PasskeyText.CONFIRM_FIRST, "confirm_first")
    }

    // ---- Adding one ----

    /** What the authenticator is asked to make: a discoverable passkey for this account, checked with the person's fingerprint, face or screen lock. */
    suspend fun addOptions(call: ApplicationCall, principal: Principal): PasskeyOptions {
        val user = principal.user
        unavailable(user)?.let { throw ApiError.badRequest(it) }
        val party = party(call) ?: throw ApiError.badRequest(PasskeyText.NO_NAME)
        requireConfirmed(principal)
        val mine = stored(user.id)
        // One handle for the account (random: never the username), so a device keeps one passkey per account.
        val handle = mine.firstOrNull()?.userHandle ?: Random.bytes(32).base64Url()
        val (token, p) = start(Purpose.ADD, party, user.id, handle)
        val serverName = services.settings.get().serverName.ifBlank { "SuperAwesomeMagicalHealth" }
        val publicKey = buildJsonObject {
            putJsonObject("rp") {
                put("id", party.rpId)
                put("name", serverName)
            }
            putJsonObject("user") {
                put("id", handle)
                put("name", user.username)
                put("displayName", user.displayName.ifBlank { user.username })
            }
            put("challenge", p.challenge.base64Url())
            putJsonArray("pubKeyCredParams") {
                ALGORITHMS.forEach { alg -> addJsonObject { put("type", "public-key"); put("alg", alg.value) } }
            }
            put("timeout", TTL_MS)
            put("attestation", "none")
            putJsonObject("authenticatorSelection") {
                put("residentKey", "required")
                put("requireResidentKey", true)
                put("userVerification", "required")
            }
            put("excludeCredentials", descriptors(mine))
        }
        return PasskeyOptions(token, publicKey, p.createdAt + TTL_MS)
    }

    /** Checks the new passkey and keeps it. */
    suspend fun add(call: ApplicationCall, principal: Principal, request: PasskeyAdd): Passkey {
        val user = principal.user
        unavailable(user)?.let { throw ApiError.badRequest(it) }
        requireConfirmed(principal)
        val pending = take(request.token, Purpose.ADD, user.id)
        val data = try {
            manager.verifyRegistrationResponseJSON(request.credential.toString(), RegistrationParameters(serverProperty(pending), PARAMETERS, true, true))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("A new passkey wasn't accepted: {}", e.javaClass.simpleName)
            throw ApiError.badRequest("That passkey couldn't be added. Try again.")
        }
        val authenticatorData = data.attestationObject?.authenticatorData ?: throw ApiError.badRequest("That passkey couldn't be added. Try again.")
        val attested = authenticatorData.attestedCredentialData ?: throw ApiError.badRequest("That passkey couldn't be added. Try again.")
        val credentialId = attested.credentialId.base64Url()
        if (byCredential(credentialId) != null) throw ApiError.conflict("That passkey is already added")
        val aaguid = attested.aaguid.value?.toString()?.takeIf { it != ZERO_AAGUID }
        val transports = data.transports.orEmpty().map { it.value }.sorted()
        val now = clock()
        val id = Random.id()
        val name = cleanName(request.name) ?: defaultName(call, transports)
        db.tx {
            update(
                """INSERT INTO passkeys (id, user_id, credential_id, user_handle, rp_id, public_key, sign_count, transports, aaguid, backup_eligible, backed_up, name, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, user.id, credentialId, pending.userHandle!!, pending.party.rpId, Base64.getEncoder().encodeToString(credentialData.convert(attested)),
                authenticatorData.signCount, transports.joinToString(",").ifEmpty { null }, aaguid, authenticatorData.isFlagBE, authenticatorData.isFlagBS, name, now,
            )
        }
        services.access.record(user.id, AccessKind.PASSKEY_ADDED, "You added the passkey \"$name\"", call.where(services), session = principal.session)
        // Where two-factor was asked for (or due again after a reset), the passkey is it.
        if (!user.twoFactor) {
            if (user.twoFactorSetupDue) services.users.setTwoFactorDue(user.id, false)
            if (principal.needsTwoFactor) services.sessions.twoFactorDone(user.id)
        }
        confirmed.remove(principal.session.id)
        log.info("A passkey was added for {}", user.username)
        return stored(user.id).first { it.id == id }.toApi()
    }

    // ---- Checking an answer ----

    /** [pending]'s answer [credential] checked: whose passkey, which, with its counter brought up; [forUser]: it must be theirs. */
    private suspend fun answer(call: ApplicationCall, pending: Pending, credential: JsonObject, forUser: String?): Pair<User, Stored> {
        val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
        val data = runCatching { manager.parseAuthenticationResponseJSON(credential.toString()) }.getOrNull()
        val row = data?.credentialId?.let { byCredential(it.base64Url()) }?.takeIf { forUser == null || it.userId == forUser }
        val user = row?.let { services.users.byId(it.userId) }
        val account = user?.let { "user:${it.username.lowercase()}" } ?: "passkey:unknown"
        val attempt = services.throttle.check(address, account)
        if (data == null || row == null || user == null) throw ApiError.unauthorized(PasskeyText.DIDNT_WORK)
        if (user.disabled) throw ApiError.forbidden("This account is turned off")
        unavailable(user)?.let { throw ApiError.unauthorized(PasskeyText.DIDNT_WORK) }
        // The handle the device keeps for the account, where it says one, must be the one it was made with.
        val handle = data.userHandle?.takeIf { it.isNotEmpty() }?.base64Url()
        val updated = try {
            if (handle != null && handle != row.userHandle) throw com.webauthn4j.verifier.exception.BadSignatureException("Another account's handle")
            verify(row, data, pending)
        } catch (e: MaliciousCounterValueException) {
            // The counter went backwards: two copies of the key may exist. Refused, and worth a look.
            services.access.record(
                user.id, AccessKind.SIGN_IN_FAILED,
                "The passkey \"${row.name}\" was refused: its counter went backwards, so it may have been copied. If that wasn't you, remove it.",
                call.where(services), attention = true,
            )
            throw ApiError.unauthorized(PasskeyText.DIDNT_WORK)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("A passkey answer wasn't accepted: {}", e.javaClass.simpleName)
            val where = call.where(services)
            services.access.daily(user.id, "wrong-passkey:${where.ip}", AccessKind.SIGN_IN_FAILED, "A passkey that didn't work", where, counted = true, attention = true)
            throw ApiError.unauthorized(PasskeyText.DIDNT_WORK)
        }
        services.throttle.succeeded(address, account, attempt)
        return user to updated
    }

    private suspend fun verify(row: Stored, data: AuthenticationData, pending: Pending): Stored = lock.withLock {
        // Read again under the lock: the counter as it is now.
        val now = byCredential(row.credentialId) ?: throw IllegalStateException("Removed")
        val record = CredentialRecordImpl(
            NoneAttestationStatement(), true, now.backupEligible, now.backedUp, now.signCount,
            credentialData.convert(Base64.getDecoder().decode(now.publicKey)),
            null, null, null, now.transports.map { AuthenticatorTransport.create(it) }.toSet(),
        )
        manager.verify(data, AuthenticationParameters(serverProperty(pending), record, null, true, true))
        val usedAt = clock()
        db.tx {
            update(
                "UPDATE passkeys SET sign_count = ?, backed_up = ?, last_used_at = ? WHERE id = ?",
                record.counter, record.isBackedUp == true, usedAt, now.id,
            )
        }
        now.copy(signCount = record.counter, backedUp = record.isBackedUp == true, lastUsedAt = usedAt)
    }

    private fun serverProperty(pending: Pending): ServerProperty = ServerProperty.builder()
        .origins(pending.party.origins.map { Origin.create(it) }.toSet())
        .rpId(pending.party.rpId)
        .challenge(DefaultChallenge(pending.challenge))
        .build()

    // ---- Challenges ----

    private fun start(purpose: Purpose, party: Party, userId: String?, userHandle: String?): Pair<String, Pending> {
        purge()
        val token = Random.token()
        val p = Pending(purpose, Random.bytes(32), party, userId, userHandle, clock())
        pending[token] = p
        return token to p
    }

    /** The challenge [token] stands for, used up: it can't be answered twice. */
    private fun take(token: String, purpose: Purpose, userId: String?): Pending {
        val p = pending.remove(token)?.takeIf { it.purpose == purpose && clock() - it.createdAt <= TTL_MS && (userId == null || it.userId == userId) }
        return p ?: throw ApiError.unauthorized(PasskeyText.EXPIRED)
    }

    private fun requestOptions(started: Pair<String, Pending>, allow: List<Stored>): PasskeyOptions {
        val (token, p) = started
        val publicKey = buildJsonObject {
            put("challenge", p.challenge.base64Url())
            put("rpId", p.party.rpId)
            put("timeout", TTL_MS)
            put("userVerification", "required")
            if (allow.isNotEmpty()) put("allowCredentials", descriptors(allow))
        }
        return PasskeyOptions(token, publicKey, p.createdAt + TTL_MS)
    }

    private fun descriptors(passkeys: List<Stored>): JsonArray = buildJsonArray {
        passkeys.forEach { k ->
            addJsonObject {
                put("type", "public-key")
                put("id", k.credentialId)
                if (k.transports.isNotEmpty()) putJsonArray("transports") { k.transports.forEach { add(it) } }
            }
        }
    }

    private fun purge() {
        val now = clock()
        pending.entries.removeIf { now - it.value.createdAt > TTL_MS }
        if (pending.size > MAX_PENDING) pending.entries.sortedBy { it.value.createdAt }.take(pending.size - MAX_PENDING + MAX_PENDING / 10).forEach { pending.remove(it.key) }
        confirmed.entries.removeIf { it.value < now }
    }

    /** A name from the device it was added on, when the person gave none: "Chrome on Android", "Security key". */
    private fun defaultName(call: ApplicationCall, transports: List<String>): String = when {
        transports.isNotEmpty() && transports.none { it == "internal" || it == "hybrid" } -> "Security key"
        else -> deviceLabel(call)
    }.take(PasskeyText.MAX_NAME)

    private fun toStored(row: com.health.server.db.Row) = Stored(
        id = row.string("id"),
        userId = row.string("user_id"),
        credentialId = row.string("credential_id"),
        userHandle = row.string("user_handle"),
        rpId = row.string("rp_id"),
        publicKey = row.string("public_key"),
        signCount = row.long("sign_count"),
        transports = row.stringOrNull("transports")?.split(',')?.filter { it.isNotBlank() }.orEmpty(),
        aaguid = row.stringOrNull("aaguid"),
        backupEligible = row.bool("backup_eligible"),
        backedUp = row.bool("backed_up"),
        name = row.string("name"),
        createdAt = row.long("created_at"),
        lastUsedAt = row.longOrNull("last_used_at"),
    )

    companion object {
        /** How long a challenge waits for its answer. */
        const val TTL_MS = 5L * 60 * 1000

        /** How long "it's you" lasts for adding passkeys. */
        const val CONFIRMED_MS = 10L * 60 * 1000
        private const val MAX_PENDING = 10_000
        private const val ZERO_AAGUID = "00000000-0000-0000-0000-000000000000"

        /** ES256 (most), EdDSA, RS256 (Windows Hello), in that order of preference. */
        private val ALGORITHMS = listOf(COSEAlgorithmIdentifier.ES256, COSEAlgorithmIdentifier.EdDSA, COSEAlgorithmIdentifier.RS256)
        private val PARAMETERS = ALGORITHMS.map { PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, it) }

        /** A host browsers take as an RP ID: a name, never an IP address. */
        fun named(host: String): Boolean =
            host.isNotEmpty() && ':' !in host && !host.startsWith("[") && !Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(host)

        /** "AB:CD:…" (keytool's way), with or without colons, any case: the 32 bytes as "AB:CD:…", or null. */
        fun normalizeFingerprint(raw: String): String? {
            val hex = raw.trim().replace(":", "").replace(" ", "").uppercase()
            if (!Regex("[0-9A-F]{64}").matches(hex)) return null
            return hex.chunked(2).joinToString(":")
        }

        private fun hexBytes(fingerprint: String): ByteArray = fingerprint.split(':').map { it.toInt(16).toByte() }.toByteArray()

        fun cleanName(name: String): String? = name.filter { !it.isISOControl() }.trim().take(PasskeyText.MAX_NAME).ifBlank { null }

        /** Digital Asset Links for the app: it may use this site's passkeys (and saved sign-ins). */
        fun assetLinks(packageName: String, fingerprints: List<String>): String = buildJsonArray {
            addJsonObject {
                putJsonArray("relation") { add("delegate_permission/common.get_login_creds") }
                putJsonObject("target") {
                    put("namespace", "android_app")
                    put("package_name", packageName)
                    putJsonArray("sha256_cert_fingerprints") { fingerprints.forEach { add(it) } }
                }
            }
        }.toString()
    }
}

/**
 * `/.well-known/assetlinks.json`: the Android app (its package, and the SHA-256 of the certificate
 * it's signed with, from `SAMH_ANDROID_CERT_SHA256`) may use this site's passkeys. 404 until the
 * certificate is set: nothing is guessed.
 */
fun Route.assetLinksRoute(services: Services) {
    get("/.well-known/assetlinks.json") {
        val fingerprints = services.passkeys.androidFingerprints
        if (fingerprints.isEmpty()) throw ApiError.notFound("The app's signing certificate isn't set (SAMH_ANDROID_CERT_SHA256)")
        call.response.headers.append(io.ktor.http.HttpHeaders.CacheControl, "public, max-age=3600")
        call.respondText(PasskeyService.assetLinks(services.config.androidPackage, fingerprints), ContentType.Application.Json)
    }
}
