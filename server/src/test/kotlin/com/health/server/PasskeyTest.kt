package com.health.server

import com.health.api.Role
import com.health.server.security.Base32
import com.health.server.security.PasskeyService
import com.health.server.security.Totp
import com.health.server.util.base64Url
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/** Passkeys (security/Passkeys.kt): adding, signing in, the checks, throttling, history and two-factor. */
class PasskeyTest {
    private val start = 1_800_000_000_000L + 5_000

    private fun login(username: String = "maddie", password: String = "correct horse") =
        """{"username":"$username","password":"$password","deviceName":"Pixel 8"}"""

    private suspend fun ApplicationTestBuilder.signedIn(username: String = "maddie", password: String = "correct horse"): HttpClient =
        browser().also { assertEquals(HttpStatusCode.OK, it.post("/api/auth/login") { json(login(username, password)) }.status) }

    /** Confirms it's them with the password, then adds [auth]'s passkey. */
    private suspend fun HttpClient.addPasskey(auth: SoftAuthenticator, name: String = "Pixel 8", password: String = "correct horse"): HttpResponse {
        assertEquals(HttpStatusCode.OK, postJson("/api/security/passkeys/confirm", """{"password":"$password"}""").status)
        val options = postJson("/api/security/passkeys/options", "{}").obj()
        return postJson("/api/security/passkeys", """{"token":"${options.str("token")}","name":"$name","credential":${auth.create(options)}}""")
    }

    private suspend fun HttpClient.signInOptions(username: String? = null): JsonObject =
        post("/api/auth/passkey/options") { json(username?.let { """{"username":"$it"}""" } ?: "{}") }.also { assertEquals(HttpStatusCode.OK, it.status) }.obj()

    private suspend fun HttpClient.passkeySignIn(options: JsonObject, credential: String, app: Boolean = false): HttpResponse =
        post("/api/auth/passkey") { json("""{"token":"${options.str("token")}","credential":$credential,"app":$app,"deviceName":"Pixel 8"}""") }

    private suspend fun HttpClient.history(): List<JsonObject> = get("/api/security/history").obj()["events"]!!.jsonArray.map { it.jsonObject }

    @Test
    fun `a passkey is added after confirming, then signs in without a username or with one`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val maddie = signedIn()
            val auth = SoftAuthenticator()

            // Offered on the sign-in page, tied to this server's host.
            assertEquals("localhost", browser().get("/api/auth/config").obj().str("passkeyRpId"))
            val listed = maddie.get("/api/security/passkeys").obj()
            assertEquals("true", listed.str("available"))
            assertEquals("localhost", listed.str("rpId"))
            assertTrue(listed["passkeys"]!!.jsonArray.isEmpty())
            assertNull(listed["confirmedUntil"])

            // Not without confirming it's them first.
            val unconfirmed = maddie.postJson("/api/security/passkeys/options", "{}")
            assertEquals(HttpStatusCode.Forbidden, unconfirmed.status)
            assertEquals("confirm_first", unconfirmed.obj().str("code"))
            assertEquals(HttpStatusCode.BadRequest, maddie.postJson("/api/security/passkeys/confirm", """{"password":"wrong"}""").status)

            val added = maddie.addPasskey(auth, name = "My phone")
            assertEquals(HttpStatusCode.OK, added.status)
            val passkey = added.obj()
            assertEquals("My phone", passkey.str("name"))
            assertEquals(listOf("hybrid", "internal"), passkey["transports"]!!.jsonArray.map { it.jsonPrimitive.content })
            // Options ask for a discoverable passkey, checked on the device, and leave out the ones already added.
            maddie.postJson("/api/security/passkeys/confirm", """{"password":"correct horse"}""")
            val again = maddie.postJson("/api/security/passkeys/options", "{}").obj()["publicKey"]!!.jsonObject
            assertEquals("required", again["authenticatorSelection"]!!.jsonObject.str("residentKey"))
            assertEquals("required", again["authenticatorSelection"]!!.jsonObject.str("userVerification"))
            assertEquals(auth.credentialId.base64Url(), again["excludeCredentials"]!!.jsonArray.single().jsonObject.str("id"))
            assertEquals("none", again.str("attestation"))
            // The user handle is random, never the username.
            assertFalse("maddie" in again["user"]!!.jsonObject.str("id"))
            // Stored plainly: the public key, never a secret.
            val row = services.db.tx { one("SELECT * FROM passkeys") { it.string("credential_id") to it.long("sign_count") } }!!
            assertEquals(auth.credentialId.base64Url(), row.first)

            // Without a username: the device offers its passkeys for this server.
            clock.addAndGet(60_000)
            val web = browser()
            val options = web.signInOptions()
            assertNull(options["publicKey"]!!.jsonObject["allowCredentials"])
            assertEquals("required", options["publicKey"]!!.jsonObject.str("userVerification"))
            val signedIn = web.passkeySignIn(options, auth.get(options))
            assertEquals(HttpStatusCode.OK, signedIn.status)
            assertEquals("false", signedIn.obj().str("twoFactorSetupRequired"))
            assertEquals("maddie", web.get("/api/me").obj()["user"]!!.jsonObject.str("username"))
            // With a username: only that account's passkeys are asked for.
            val named = browser().signInOptions("maddie")
            assertEquals(auth.credentialId.base64Url(), named["publicKey"]!!.jsonObject["allowCredentials"]!!.jsonArray.single().jsonObject.str("id"))
            // The app gets a token.
            val app = browser()
            val appOptions = app.signInOptions("maddie")
            val token = app.passkeySignIn(appOptions, auth.get(appOptions), app = true).obj().str("token")
            assertEquals(HttpStatusCode.OK, createClient { }.get("/api/me") { bearerAuth(token) }.status)

            // The list says when it was last used; the history says how they signed in.
            val now = maddie.get("/api/security/passkeys").obj()["passkeys"]!!.jsonArray.single().jsonObject
            assertEquals(clock.get().toString(), now.str("lastUsedAt"))
            val history = maddie.history()
            assertTrue(history.any { it.str("kind") == "PASSKEY_ADDED" && it.str("what").contains("My phone") })
            val signIns = history.filter { it.str("kind") == "SIGN_IN" && it["method"]?.jsonPrimitive?.content == "PASSKEY" }.map { it.str("what") }
            assertEquals(listOf("Signed in on the app with a passkey (\"My phone\")", "Signed in on a browser with a passkey (\"My phone\")"), signIns)

            // Renamed, then removed (the last one too); the password still signs in.
            assertEquals("Phone", maddie.patchJson("/api/security/passkeys/${passkey.str("id")}", """{"name":"  Phone "}""").obj().str("name"))
            val removed = maddie.delete("/api/security/passkeys/${passkey.str("id")}") { csrf() }
            assertEquals(HttpStatusCode.OK, removed.status)
            assertTrue(removed.obj()["passkeys"]!!.jsonArray.isEmpty())
            assertTrue(maddie.history().toString(), maddie.history().any { it.str("kind") == "PASSKEY_REMOVED" && it.str("attention") == "true" })
            val gone = browser().signInOptions()
            assertEquals(HttpStatusCode.Unauthorized, browser().passkeySignIn(gone, auth.get(gone)).status)
            signedIn()
        }
    }

    @Test
    fun `a passkey confirms it's them, and with two-factor on a password needs its code too`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val maddie = signedIn()
            val secret = maddie.postJson("/api/security/two-factor/setup", "{}").obj().str("secret")
            val code = { Totp.code(Base32.decode(secret)!!, Totp.stepOf(clock.get())) }
            assertEquals(HttpStatusCode.OK, maddie.postJson("/api/security/two-factor/confirm", """{"code":"${code()}"}""").status)
            assertEquals("true", maddie.get("/api/security/passkeys").obj().str("confirmNeedsCode"))
            // The password alone isn't enough to confirm.
            val noCode = maddie.postJson("/api/security/passkeys/confirm", """{"password":"correct horse"}""")
            assertEquals(HttpStatusCode.BadRequest, noCode.status)
            assertEquals("code_needed", noCode.obj().str("code"))
            clock.addAndGet(30_000)
            assertEquals(HttpStatusCode.OK, maddie.postJson("/api/security/passkeys/confirm", """{"password":"correct horse","code":"${code()}"}""").status)
            val auth = SoftAuthenticator()
            val options = maddie.postJson("/api/security/passkeys/options", "{}").obj()
            assertEquals(HttpStatusCode.OK, maddie.postJson("/api/security/passkeys", """{"token":"${options.str("token")}","credential":${auth.create(options)}}""").status)

            // A passkey sign-in takes the place of the password and the code.
            val web = browser()
            val signIn = web.signInOptions()
            assertEquals(HttpStatusCode.OK, web.passkeySignIn(signIn, auth.get(signIn)).status)

            // A passkey confirms it's them for the next one, noted in the history.
            clock.addAndGet(11 * 60_000)
            assertNull(web.get("/api/security/passkeys").obj()["confirmedUntil"])
            val confirm = web.postJson("/api/security/passkeys/confirm/options", "{}").obj()
            assertEquals(auth.credentialId.base64Url(), confirm["publicKey"]!!.jsonObject["allowCredentials"]!!.jsonArray.single().jsonObject.str("id"))
            val confirmed = web.postJson("/api/security/passkeys/confirm", """{"token":"${confirm.str("token")}","credential":${auth.get(confirm)}}""")
            assertEquals(HttpStatusCode.OK, confirmed.status)
            assertNotNull(web.get("/api/security/passkeys").obj()["confirmedUntil"])
            assertTrue(web.history().any { it.str("kind") == "PASSKEY_USED" })
            // Recovery stays as it was: the password and a code.
            val other = browser()
            val first = other.post("/api/auth/login") { json(login()) }
            assertEquals(HttpStatusCode.Unauthorized, first.status)
            val token = first.obj()["secondStep"]!!.jsonObject.str("token")
            clock.addAndGet(30_000)
            assertEquals(HttpStatusCode.OK, other.post("/api/auth/login/code") { json("""{"token":"$token","code":"${code()}"}""") }.status)
        }
    }

    @Test
    fun `answers are checked - the counter, replays, another site and another origin`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val auth = SoftAuthenticator()
            assertEquals(HttpStatusCode.OK, signedIn().addPasskey(auth).status)
            val web = browser()

            // Counter 1, then 2: fine.
            repeat(2) {
                val options = web.signInOptions()
                assertEquals(HttpStatusCode.OK, web.passkeySignIn(options, auth.get(options)).status)
            }
            assertEquals(2L, services.db.tx { one("SELECT sign_count FROM passkeys") { it.long("sign_count") } })
            // The same counter again: maybe a copied key. Refused, and in the history.
            val cloned = web.signInOptions()
            auth.nextCounter = 2
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(cloned, auth.get(cloned)).status)
            assertTrue(signedIn().history().any { it.str("kind") == "SIGN_IN_FAILED" && it.str("what").contains("counter went backwards") && it.str("attention") == "true" })

            // A replayed answer: its token is used up, and a new token's challenge is another.
            val options = web.signInOptions()
            val answer = auth.get(options)
            assertEquals(HttpStatusCode.OK, web.passkeySignIn(options, answer).status)
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(options, answer).status)
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(web.signInOptions(), answer).status)

            // Signed for another site (RP ID), or from another site's page (origin): refused.
            auth.rpId = "evil.example"
            val wrongRp = web.signInOptions()
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(wrongRp, auth.get(wrongRp)).status)
            auth.rpId = "localhost"
            auth.origin = "https://evil.example"
            val wrongOrigin = web.signInOptions()
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(wrongOrigin, auth.get(wrongOrigin)).status)
            auth.origin = "http://localhost"
            // The device must check it's the person.
            auth.verifiesUser = false
            val unverified = web.signInOptions()
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(unverified, auth.get(unverified)).status)
            auth.verifiesUser = true
            // A passkey made on another site isn't added either.
            val other = SoftAuthenticator(origin = "https://evil.example")
            val maddie = signedIn()
            assertEquals(HttpStatusCode.BadRequest, maddie.addPasskey(other).status)
            // An unknown passkey signs nobody in.
            val stranger = web.signInOptions()
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(stranger, SoftAuthenticator().get(stranger)).status)
            // The challenge lasts five minutes.
            val late = web.signInOptions()
            clock.addAndGet(PasskeyService.TTL_MS + 1)
            assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(late, auth.get(late)).status)
        }
    }

    @Test
    fun `passkeys that don't work are slowed down like wrong passwords`() {
        serverTest { services ->
            services.users.create("maddie", password = "correct horse")
            val auth = SoftAuthenticator()
            assertEquals(HttpStatusCode.OK, signedIn().addPasskey(auth).status)
            val web = browser()
            auth.rpId = "evil.example"
            repeat(10) {
                val options = web.signInOptions()
                assertEquals(HttpStatusCode.Unauthorized, web.passkeySignIn(options, auth.get(options)).status)
            }
            auth.rpId = "localhost"
            val options = web.signInOptions()
            assertEquals(HttpStatusCode.TooManyRequests, web.passkeySignIn(options, auth.get(options)).status)
            // The password from this address is slowed down too (the same count, as with wrong passwords).
            assertEquals(HttpStatusCode.TooManyRequests, browser().post("/api/auth/login") { json(login()) }.status)
            // One entry a day for the address, counted.
            val maddie = services.users.byUsername("maddie")!!
            val failed = services.access.list(maddie.id, 30).filter { it.kind == com.health.api.AccessKind.SIGN_IN_FAILED && it.what == "A passkey that didn't work" }
            assertEquals(1, failed.size)
            assertEquals(10, failed.single().count)
        }
    }

    @Test
    fun `where two-factor is required, a passkey satisfies it`() {
        serverTest { services ->
            services.users.create("maddie", password = "correct horse")
            services.settings.update { it.copy(requireTwoFactor = true) }
            val maddie = browser()
            val first = maddie.post("/api/auth/login") { json(login()) }
            assertEquals("true", first.obj().str("twoFactorSetupRequired"))
            assertEquals(HttpStatusCode.Forbidden, maddie.get("/api/security/history").status)
            // Adding a passkey (after the password) is a way to set it up.
            val auth = SoftAuthenticator()
            assertEquals(HttpStatusCode.OK, maddie.addPasskey(auth).status)
            assertEquals(HttpStatusCode.OK, maddie.get("/api/security/history").status)

            // From now on the password alone isn't enough: the passkey is the second factor.
            val other = browser()
            val password = other.post("/api/auth/login") { json(login()) }
            assertEquals(HttpStatusCode.Unauthorized, password.status)
            assertEquals("passkey_needed", password.obj().str("code"))
            val options = other.signInOptions()
            val signedIn = other.passkeySignIn(options, auth.get(options))
            assertEquals("false", signedIn.obj().str("twoFactorSetupRequired"))
            assertEquals(HttpStatusCode.OK, other.get("/api/security/history").status)
        }
    }

    @Test
    fun `single sign-on accounts sign in at their provider`() {
        serverTest { services ->
            val sso = services.users.create("sam", oidcIssuer = "https://auth.example.com", oidcSubject = "s-1")
            val token = services.sessions.create(sso.id, com.health.api.SessionKind.APP, "Phone")
            val client = createClient { }
            val listed = client.get("/api/security/passkeys") { bearerAuth(token) }.obj()
            assertEquals("false", listed.str("available"))
            assertEquals(com.health.api.PasskeyText.SSO, listed.str("why"))
            assertEquals(HttpStatusCode.BadRequest, client.post("/api/security/passkeys/options") { bearerAuth(token) }.status)
            assertEquals(Role.USER, services.users.byId(sso.id)!!.role)
        }
    }

    @Test
    fun `the app's certificate is served for Android, and the app's origin is taken`() {
        val fingerprint = "ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89"
        // Nothing is guessed: no certificate, no file.
        serverTest { assertEquals(HttpStatusCode.NotFound, browser().get("/.well-known/assetlinks.json").status) }
        val config = ServerConfig(
            dataDir = Files.createTempDirectory("samh-test").toFile(), adminPassword = "break-glass-pw", outboundLoopback = true,
            androidCertSha256 = listOf(fingerprint, "not a fingerprint"),
        )
        serverTest(testServices(config = config)) { services ->
            val response = browser().get("/.well-known/assetlinks.json")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
            val link = response.json().jsonArray.single().jsonObject
            assertEquals("delegate_permission/common.get_login_creds", link["relation"]!!.jsonArray.single().jsonPrimitive.content)
            val target = link["target"]!!.jsonObject
            assertEquals("app.superawesomemagical.health", target.str("package_name"))
            assertEquals(fingerprint.uppercase(), target["sha256_cert_fingerprints"]!!.jsonArray.single().jsonPrimitive.content)

            // The app's answers come from "android:apk-key-hash:<the certificate's hash>".
            services.users.create("maddie", password = "correct horse")
            val web = SoftAuthenticator()
            assertEquals(HttpStatusCode.OK, signedIn().addPasskey(web).status)
            val bytes = fingerprint.split(':').map { it.toInt(16).toByte() }.toByteArray()
            web.origin = "android:apk-key-hash:" + bytes.base64Url()
            val phone = browser()
            val options = phone.signInOptions()
            assertEquals(HttpStatusCode.OK, phone.passkeySignIn(options, web.get(options), app = true).status)
            // Another app's isn't.
            web.origin = "android:apk-key-hash:" + ByteArray(32).base64Url()
            val other = phone.signInOptions()
            assertEquals(HttpStatusCode.Unauthorized, phone.passkeySignIn(other, web.get(other), app = true).status)
        }
    }

    @Test
    fun `names and hosts`() {
        assertTrue(PasskeyService.named("health.example.com"))
        assertTrue(PasskeyService.named("localhost"))
        assertFalse(PasskeyService.named("192.168.1.20"))
        assertFalse(PasskeyService.named("::1"))
        assertEquals(null, PasskeyService.normalizeFingerprint("AB:CD"))
        assertEquals("AB:" + "00:".repeat(30) + "CD", PasskeyService.normalizeFingerprint("ab" + "00".repeat(30) + "cd"))
        assertEquals("Phone", PasskeyService.cleanName(" Phone\n"))
        assertNull(PasskeyService.cleanName("   "))
        assertEquals(60, PasskeyService.cleanName("x".repeat(100))!!.length)
    }
}
