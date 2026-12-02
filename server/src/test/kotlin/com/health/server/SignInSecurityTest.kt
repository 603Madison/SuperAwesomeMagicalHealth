package com.health.server

import com.health.api.Notices
import com.health.server.security.Base32
import com.health.server.security.Totp
import com.health.server.security.Transport
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/** Two-factor sign-in, the access history, sign-ins and automatic sign-out, and HTTPS only (security/). */
class SignInSecurityTest {
    /** A moment five seconds into a 30-second step, so codes don't change mid-test unless the clock is moved. */
    private val start = 1_800_000_000_000L + 5_000

    private fun code(secret: String, at: Long, steps: Long = 0) = Totp.code(Base32.decode(secret)!!, Totp.stepOf(at) + steps)

    private fun login(username: String = "maddie", password: String = "correct horse", app: Boolean = false) =
        """{"username":"$username","password":"$password","app":$app,"deviceName":"Pixel 8"}"""

    private suspend fun ApplicationTestBuilder.signedIn(username: String = "maddie", password: String = "correct horse"): HttpClient =
        browser().also { assertEquals(HttpStatusCode.OK, it.post("/api/auth/login") { json(login(username, password)) }.status) }

    /** Turns two-factor on for [client]'s account at [at]: the secret and the recovery codes. */
    private suspend fun enable(client: HttpClient, at: Long): Pair<String, List<String>> {
        val secret = client.postJson("/api/security/two-factor/setup", "{}").obj().str("secret")
        val confirmed = client.postJson("/api/security/two-factor/confirm", """{"code":"${code(secret, at)}"}""")
        assertEquals(HttpStatusCode.OK, confirmed.status)
        return secret to confirmed.obj()["codes"]!!.jsonArray.map { it.jsonPrimitive.content }
    }

    private suspend fun HttpClient.secondStep(username: String = "maddie", app: Boolean = false): String {
        val first = post("/api/auth/login") { json(login(username, app = app)) }
        assertEquals(HttpStatusCode.Unauthorized, first.status)
        return first.obj()["secondStep"]!!.jsonObject.str("token")
    }

    private suspend fun HttpClient.code(token: String, code: String): HttpResponse = post("/api/auth/login/code") { json("""{"token":"$token","code":"$code"}""") }

    private suspend fun HttpClient.history(days: Int = 30): List<JsonObject> =
        get("/api/security/history?days=$days").obj()["events"]!!.jsonArray.map { it.jsonObject }

    private fun List<JsonObject>.kinds() = map { it.str("kind") }

    @Test
    fun `authenticator codes are RFC 6238's, a step either side is taken, and a code works once`() {
        val secret = "12345678901234567890".toByteArray()
        // RFC 6238's SHA1 test values, to six digits.
        assertEquals("287082", Totp.code(secret, Totp.stepOf(59_000)))
        assertEquals("081804", Totp.code(secret, Totp.stepOf(1_111_111_109_000)))
        assertEquals("050471", Totp.code(secret, Totp.stepOf(1_111_111_111_000)))
        assertEquals("005924", Totp.code(secret, Totp.stepOf(1_234_567_890_000)))
        assertEquals("279037", Totp.code(secret, Totp.stepOf(2_000_000_000_000)))
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", Base32.encode(secret))
        assertArrayEquals(secret, Base32.decode("gezd gnbv gy3t qojq gezd gnbv gy3t qojq"))
        assertNull(Base32.decode("not base32!"))

        val now = 1_234_567_890_000L
        val step = Totp.stepOf(now)
        assertEquals(step - 1, Totp.verify(secret, Totp.code(secret, step - 1), now))
        assertEquals(step + 1, Totp.verify(secret, Totp.code(secret, step + 1), now))
        assertNull(Totp.verify(secret, Totp.code(secret, step - 2), now))
        assertNull(Totp.verify(secret, Totp.code(secret, step + 2), now))
        // Used once: never again, nor a code from before it.
        assertEquals(step, Totp.verify(secret, "005924", now))
        assertNull(Totp.verify(secret, "005924", now, lastStep = step))
        assertNull(Totp.verify(secret, Totp.code(secret, step - 1), now, lastStep = step))
        assertEquals(step + 1, Totp.verify(secret, Totp.code(secret, step + 1), now, lastStep = step))
        assertNull(Totp.verify(secret, "12345", now))
        assertNull(Totp.verify(secret, "abcdef", now))
        assertEquals(step, Totp.verify(secret, "005 924", now))

        assertEquals(
            "otpauth://totp/My%20Health:maddie?secret=ABC&issuer=My%20Health&algorithm=SHA1&digits=6&period=30",
            Totp.uri("My Health", "maddie", "ABC"),
        )
    }

    @Test
    fun `with two-factor on, a right password alone signs nobody in`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val maddie = signedIn()
            val setup = maddie.postJson("/api/security/two-factor/setup", "{}").obj()
            val secret = setup.str("secret")
            assertTrue(setup.str("otpauthUri").startsWith("otpauth://totp/SuperAwesomeMagicalHealth:maddie?secret=$secret&"))
            assertEquals("SHA1", setup.str("algorithm"))
            // Nothing changes until a first code confirms it.
            assertEquals(HttpStatusCode.BadRequest, maddie.postJson("/api/security/two-factor/confirm", """{"code":"${code(secret, clock.get(), 3)}"}""").status)
            assertFalse(services.users.byUsername("maddie")!!.twoFactor)
            val confirmed = maddie.postJson("/api/security/two-factor/confirm", """{"code":"${code(secret, clock.get())}"}""").obj()
            val codes = confirmed["codes"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(10, codes.toSet().size)
            assertTrue(codes.all { it.matches(Regex("[a-z2-9]{5}-[a-z2-9]{5}")) })
            assertEquals("true", confirmed["status"]!!.jsonObject["enabled"]!!.jsonPrimitive.content)
            assertTrue(services.users.byUsername("maddie")!!.twoFactor)
            assertEquals(HttpStatusCode.Conflict, maddie.postJson("/api/security/two-factor/setup", "{}").status)

            // The secret is never sent again, admins included, nor kept in the clear.
            assertFalse(secret in maddie.get("/api/security/two-factor").bodyAsText())
            val listed = adminBrowser().get("/api/admin/users").bodyAsText()
            assertFalse(secret in listed)
            assertTrue(listed.contains("\"twoFactor\":true"))
            val stored = services.db.tx { query("SELECT data FROM user_settings") { it.string("data") } }.joinToString()
            assertFalse(secret in stored)
            assertFalse(codes.any { it in stored || it.replace("-", "") in stored })

            clock.addAndGet(30_000)
            val other = browser()
            val first = other.post("/api/auth/login") { json(login()) }
            assertEquals(HttpStatusCode.Unauthorized, first.status)
            assertTrue(first.obj().str("error").contains("6-digit code"))
            assertTrue(first.headers.getAll(HttpHeaders.SetCookie).orEmpty().none { it.startsWith("samh_session=") })
            assertEquals(HttpStatusCode.Unauthorized, other.get("/api/me").status)
            val token = first.obj()["secondStep"]!!.jsonObject.str("token")

            assertEquals(HttpStatusCode.BadRequest, other.code(token, code(secret, clock.get(), 3)).status)
            val right = code(secret, clock.get())
            val done = other.code(token, right)
            assertEquals(HttpStatusCode.OK, done.status)
            assertTrue(done.headers.getAll(HttpHeaders.SetCookie)!!.any { it.startsWith("samh_session=") && "HttpOnly" in it && "SameSite=Strict" in it })
            assertEquals(HttpStatusCode.OK, other.get("/api/me").status)
            // The token is used up, and the same code doesn't sign in again (one seen over a shoulder).
            assertEquals(HttpStatusCode.Unauthorized, browser().code(token, right).status)
            assertEquals(HttpStatusCode.BadRequest, browser().let { it.code(it.secondStep(), right) }.status)

            val history = maddie.history()
            val signIn = history.first { it.str("kind") == "SIGN_IN" && it["method"]?.jsonPrimitive?.content == "TWO_FACTOR" }
            assertEquals("Signed in on a browser with a password and a code", signIn.str("what"))
            assertTrue("TWO_FACTOR_ON" in history.kinds())
            assertEquals("2", history.first { it.str("kind") == "SIGN_IN_FAILED" }.str("count"))
        }
    }

    @Test
    fun `the phone app does the second step with its own token, no browser needed`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val (secret, _) = enable(signedIn(), clock.get())
            clock.addAndGet(30_000)
            val app = createClient { }
            val first = app.post("/api/auth/login") { header(HttpHeaders.UserAgent, "okhttp/4.12.0"); json(login(app = true)) }
            assertEquals(HttpStatusCode.Unauthorized, first.status)
            val step = first.obj()["secondStep"]!!.jsonObject
            assertEquals(listOf("TOTP", "RECOVERY_CODE"), step["methods"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertTrue(step.str("expiresAt").toLong() == clock.get() + 5 * 60_000)
            val done = app.post("/api/auth/login/code") { header(HttpHeaders.UserAgent, "okhttp/4.12.0"); json("""{"token":"${step.str("token")}","code":"${code(secret, clock.get())}"}""") }
            assertEquals(HttpStatusCode.OK, done.status)
            val token = done.obj().str("token")
            assertEquals(HttpStatusCode.OK, app.get("/api/me") { bearerAuth(token) }.status)

            val sessions = app.get("/api/security/sessions") { bearerAuth(token) }.json().jsonArray.map { it.jsonObject }
            val mine = sessions.first { it.str("current") == "true" }
            assertEquals("APP", mine.str("kind"))
            assertEquals("Pixel 8", mine.str("device"))
            assertEquals("TWO_FACTOR", mine.str("method"))
            assertNotNull(mine["signedInFrom"])
            val signIn = app.get("/api/security/history") { bearerAuth(token) }.obj()["events"]!!.jsonArray.map { it.jsonObject }.first { it.str("kind") == "SIGN_IN" && it.str("method") == "TWO_FACTOR" }
            assertEquals("The Android app", signIn.str("device"))
            assertEquals("Pixel 8", signIn.str("session"))
        }
    }

    @Test
    fun `recovery codes work once each and can be made again`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val maddie = signedIn()
            val (secret, codes) = enable(maddie, clock.get())

            // Typed any way: capitals, no hyphen.
            val other = browser()
            assertEquals(HttpStatusCode.OK, other.code(other.secondStep(), codes[0].uppercase().replace("-", "")).status)
            assertEquals(HttpStatusCode.BadRequest, browser().let { it.code(it.secondStep(), codes[0]) }.status)
            assertEquals("9", maddie.get("/api/security/two-factor").obj().str("recoveryCodesLeft"))
            val used = maddie.history().first { it.str("kind") == "RECOVERY_CODE_USED" }
            assertEquals("A recovery code was used to sign in (9 left)", used.str("what"))
            assertEquals("true", used.str("attention"))

            // New ones need a code; the old ones stop working.
            assertEquals(HttpStatusCode.BadRequest, maddie.postJson("/api/security/two-factor/recovery-codes", """{"code":"${code(secret, clock.get(), 3)}"}""").status)
            clock.addAndGet(30_000)
            val fresh = maddie.postJson("/api/security/two-factor/recovery-codes", """{"code":"${code(secret, clock.get())}"}""").obj()
            assertEquals(10, fresh["codes"]!!.jsonArray.size)
            assertEquals("10", fresh["status"]!!.jsonObject.str("recoveryCodesLeft"))
            assertEquals(HttpStatusCode.BadRequest, browser().let { it.code(it.secondStep(), codes[1]) }.status)
            val newOne = fresh["codes"]!!.jsonArray[0].jsonPrimitive.content
            assertEquals(HttpStatusCode.OK, browser().let { it.code(it.secondStep(), newOne) }.status)
            assertTrue("RECOVERY_CODES_MADE" in maddie.history().kinds())
        }
    }

    @Test
    fun `wrong codes are throttled, and a second step takes only a few`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val (secret, _) = enable(signedIn(), clock.get())
            val wrong = code(secret, clock.get(), 4)
            val client = browser()
            val token = client.secondStep()
            repeat(5) { assertEquals(HttpStatusCode.BadRequest, client.code(token, wrong).status) }
            // That token is gone: the password is needed again.
            assertEquals(HttpStatusCode.Unauthorized, client.code(token, code(secret, clock.get())).status)
            // And from here, codes for this account wait a while, even the right one.
            val again = client.secondStep()
            val limited = client.code(again, code(secret, clock.get()))
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            assertTrue(limited.bodyAsText().contains("Too many wrong codes"))
            clock.addAndGet(16 * 60_000)
            val later = client.secondStep()
            assertEquals(HttpStatusCode.OK, client.code(later, code(secret, clock.get())).status)
        }
    }

    @Test
    fun `turning two-factor off needs the password and a code`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val maddie = signedIn()
            val (secret, _) = enable(maddie, clock.get())
            clock.addAndGet(30_000)
            val now = code(secret, clock.get())
            assertEquals(HttpStatusCode.BadRequest, maddie.postJson("/api/security/two-factor/off", """{"password":"nope-nope","code":"$now"}""").status)
            assertEquals(HttpStatusCode.BadRequest, maddie.postJson("/api/security/two-factor/off", """{"password":"correct horse","code":"${code(secret, clock.get(), 3)}"}""").status)
            assertTrue(services.users.byUsername("maddie")!!.twoFactor)
            val off = maddie.postJson("/api/security/two-factor/off", """{"password":"correct horse","code":"$now"}""")
            assertEquals(HttpStatusCode.OK, off.status)
            assertEquals("false", off.obj().str("enabled"))
            assertFalse(services.users.byUsername("maddie")!!.twoFactor)
            assertEquals(HttpStatusCode.OK, browser().post("/api/auth/login") { json(login()) }.status)
            val event = maddie.history().first { it.str("kind") == "TWO_FACTOR_OFF" }
            assertEquals("true", event.str("attention"))
        }
    }

    @Test
    fun `an admin's password reset can turn two-factor off, and the person is told`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val id = services.users.create("maddie", password = "correct horse").id
            enable(signedIn(), clock.get())
            val admin = adminBrowser()
            // Without asking, a reset leaves it on.
            assertEquals(HttpStatusCode.OK, admin.postJson("/api/admin/users/$id/password", """{"password":"temporary-1"}""").status)
            assertTrue(services.users.byId(id)!!.twoFactor)
            val reset = admin.postJson("/api/admin/users/$id/password", """{"password":"temporary-2","clearTwoFactor":true}""")
            assertEquals(HttpStatusCode.OK, reset.status)
            val user = services.users.byId(id)!!
            assertFalse(user.twoFactor)
            assertNotNull(user.twoFactorClearedByAdminAt)
            assertTrue(user.mustChangePassword)

            // Straight in with the temporary password (no code), told on /api/me, and in their history.
            val maddie = browser()
            val signedIn = maddie.post("/api/auth/login") { json(login(password = "temporary-2")) }
            assertEquals(HttpStatusCode.OK, signedIn.status)
            assertNotNull(maddie.get("/api/me").obj()["user"]!!.jsonObject["twoFactorClearedByAdminAt"])
            assertEquals(HttpStatusCode.OK, maddie.postJson("/api/me/password", """{"current":"temporary-2","new":"maddies-own-2"}""").status)
            val history = maddie.history()
            val told = history.first { it.str("what").contains("turned your two-factor sign-in off") }
            assertEquals("PASSWORD_CHANGED", told.str("kind"))
            assertEquals("true", told.str("attention"))
            assertTrue(history.any { it.str("what").startsWith("You changed your password") })

            // An admin reads only their own history: nothing of hers, and no way to ask for it.
            assertTrue(admin.history().none { it.str("what").contains("two-factor") || it.str("kind") == "TWO_FACTOR_ON" })
            assertEquals(HttpStatusCode.NotFound, admin.get("/api/admin/users/$id/history").status)
            assertEquals(HttpStatusCode.Forbidden, admin.get("/api/security/history") { header("X-SAMH-View", id) }.status)
        }
    }

    @Test
    fun `when the server asks for two-factor, a new sign-in sets it up before anything else`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val before = signedIn()
            val appToken = createClient { }.post("/api/auth/login") { json(login(app = true)) }.obj().str("token")
            services.settings.update { it.copy(requireTwoFactor = true) }
            // Sign-ins from before keep working (the phone app syncing in the background, say).
            assertEquals(HttpStatusCode.OK, before.get("/api/day/today").status)
            assertEquals(HttpStatusCode.OK, createClient { }.get("/api/day/today") { bearerAuth(appToken) }.status)

            val maddie = browser()
            val login = maddie.post("/api/auth/login") { json(login()) }
            assertEquals("true", login.obj().str("twoFactorSetupRequired"))
            val refused = maddie.get("/api/day/today")
            assertEquals(HttpStatusCode.Forbidden, refused.status)
            assertTrue(refused.bodyAsText().contains("Set up two-factor sign-in first"))
            // Nor can the browser hand the phone app a full sign-in that skips the setup.
            val challenge = "a".repeat(43)
            val appCode = maddie.postJson("/api/auth/app/code", """{"challenge":"$challenge"}""")
            assertEquals(HttpStatusCode.Forbidden, appCode.status)
            assertTrue(appCode.bodyAsText().contains("Set up two-factor sign-in first"))
            assertEquals("true", maddie.get("/api/me").obj().str("twoFactorSetupRequired"))
            assertEquals("true", maddie.get("/api/security/two-factor").obj().str("required"))
            val (secret, _) = enable(maddie, clock.get())
            assertEquals(HttpStatusCode.OK, maddie.get("/api/day/today").status)
            assertEquals("false", maddie.get("/api/me").obj().str("twoFactorSetupRequired"))

            // Turned off again while it's asked for: this sign-in sets it up again first.
            clock.addAndGet(30_000)
            assertEquals(HttpStatusCode.OK, maddie.postJson("/api/security/two-factor/off", """{"password":"correct horse","code":"${code(secret, clock.get())}"}""").status)
            assertEquals(HttpStatusCode.Forbidden, maddie.get("/api/day/today").status)
            // Single sign-on and the orchestrator have their own sign-in: never asked (startSession's PASSWORD_METHODS).
            assertFalse(com.health.api.SignInMethod.SSO in com.health.server.security.SecurityService.PASSWORD_METHODS)
        }
    }

    @Test
    fun `the access history is the person's own, and says what happened plainly`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val ownerId = services.users.create("maddie", password = "correct horse").id
            services.users.create("sam", "Sam", password = "sams-password")
            val firefox = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
            repeat(2) { browser().post("/api/auth/login") { json(login(password = "nope-nope")) } }
            val owner = browser()
            owner.post("/api/auth/login") { header(HttpHeaders.UserAgent, firefox); json(login()) }

            // Sam looks at what's shared a few times: one entry today, by name, without Sam's address.
            assertEquals(HttpStatusCode.OK, owner.postJson("/api/shares", """{"username":"sam","modules":["ACTIVITY"]}""").status)
            val sam = signedIn("sam", "sams-password")
            repeat(3) { assertEquals(HttpStatusCode.OK, sam.get("/api/day/today") { header("X-SAMH-View", ownerId) }.status) }
            // An AI connector link, used twice: one entry.
            val url = owner.postJson("/api/me/connectors", "{}").obj().str("url").substringAfter("localhost")
            val ai = createClient { }
            repeat(2) { ai.post(url) { json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""") } }
            assertEquals(HttpStatusCode.OK, owner.get("/api/export.zip").status)
            assertEquals(HttpStatusCode.OK, owner.putJson("/api/privacy/WEATHER", """{"paused":true}""").status)
            assertEquals(HttpStatusCode.OK, owner.putJson("/api/privacy/WEATHER", """{"paused":false}""").status)

            val history = owner.history()
            val failed = history.single { it.str("kind") == "SIGN_IN_FAILED" }
            assertEquals("A wrong password", failed.str("what"))
            assertEquals("2", failed.str("count"))
            assertEquals("true", failed.str("attention"))
            val signIn = history.first { it.str("kind") == "SIGN_IN" }
            assertEquals("PASSWORD", signIn.str("method"))
            assertEquals("Firefox on Windows", signIn.str("device"))
            assertNotNull(signIn["ip"])
            assertNotNull(signIn["sessionId"])
            val shared = history.single { it.str("kind") == "SHARE_VIEWED" }
            assertEquals("Sam looked at what you share with them", shared.str("what"))
            assertNull(shared["ip"])
            assertEquals(1, history.count { it.str("kind") == "CONNECTOR_USED" })
            assertTrue(history.any { it.str("kind") == "KEY_MADE" && it.str("what").contains("AI connector link") })
            assertTrue(history.any { it.str("kind") == "EXPORT" })
            val paths = history.filter { it.str("kind") == "DATA_PATH_CHANGED" }
            assertEquals(2, paths.size)
            assertEquals("true", paths.first().str("attention")) // the resume, newest first

            // Sam's own history has none of that; through a share it can't be read at all.
            val samsOwn = sam.history()
            assertTrue(samsOwn.none { it.str("kind") == "SHARE_VIEWED" || it.str("kind") == "SIGN_IN_FAILED" })
            assertEquals(HttpStatusCode.Forbidden, sam.get("/api/security/history") { header("X-SAMH-View", ownerId) }.status)
            assertEquals(HttpStatusCode.Forbidden, sam.get("/api/security/sessions") { header("X-SAMH-View", ownerId) }.status)
            // Never offered to AI: no connector tool reads it.
            val tools = ai.post(url) { json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""") }.bodyAsText()
            assertFalse(tools.contains("history", ignoreCase = true) && tools.contains("access", ignoreCase = true))

            // A day at a time, kept 400 days.
            clock.addAndGet(3 * 86_400_000L)
            assertTrue(owner.history(days = 1).none { it.str("kind") == "SHARE_VIEWED" })
            assertTrue(owner.history(days = 7).any { it.str("kind") == "SHARE_VIEWED" })
            clock.addAndGet(398 * 86_400_000L)
            services.access.trim()
            assertEquals(0L, services.db.tx { long("SELECT COUNT(*) FROM access_events WHERE user_id = ? AND at < ?", ownerId, clock.get() - 400 * 86_400_000L) })
            assertTrue(services.access.list(ownerId, 400).none { it.kind.name == "SHARE_VIEWED" })
        }
    }

    @Test
    fun `was this you - sign-ins listed, one signed out, or every other one`() = serverTest { services ->
        services.users.create("maddie", password = "correct horse")
        val here = signedIn()
        val there = signedIn()
        val app = createClient { }
        val appToken = app.post("/api/auth/login") { json(login(app = true)) }.obj().str("token")
        val uploadKey = here.postJson("/api/devices/upload-keys", """{"name":"Phone shortcut"}""").obj().str("token")

        val listed = here.get("/api/security/sessions").json().jsonArray.map { it.jsonObject }
        assertEquals(3, listed.size) // browsers and the app, not keys
        assertEquals(1, listed.count { it.str("current") == "true" })
        assertTrue(listed.all { it.str("method") == "PASSWORD" })
        val thereId = listed.first { it.str("current") == "false" && it.str("kind") == "WEB" }.str("id")

        assertEquals(HttpStatusCode.OK, here.delete("/api/security/sessions/$thereId") { csrf() }.status)
        assertEquals(HttpStatusCode.Unauthorized, there.get("/api/me").status)
        assertEquals(HttpStatusCode.NotFound, here.delete("/api/security/sessions/$thereId") { csrf() }.status)

        val others = here.post("/api/security/sessions/sign-out-others") { csrf() }
        assertEquals("1", others.obj().str("count"))
        assertEquals(HttpStatusCode.Unauthorized, app.get("/api/me") { bearerAuth(appToken) }.status)
        assertEquals(HttpStatusCode.OK, here.get("/api/me").status)
        // Keys stay: they're not sign-ins.
        assertTrue(services.sessions.resolve(uploadKey) != null)
        val history = here.history()
        assertTrue(history.any { it.str("what") == "You signed out everywhere else (1 sign-in)" })
        assertTrue(history.any { it.str("kind") == "SIGN_OUT" && it.str("what").startsWith("You signed out ") })
        assertTrue(history.any { it.str("kind") == "KEY_MADE" && it.str("what") == "You made the upload key \"Phone shortcut\"" })

        val again = signedIn()
        again.post("/api/auth/logout") { csrf() }
        assertEquals(1, here.history().count { it.str("what") == "You signed out" })
    }

    @Test
    fun `medical records brought up to date in the background are noted, once a day each`() = serverTest { services ->
        val id = services.users.create("maddie", password = "correct horse").id
        val now = services.clock()
        services.db.tx {
            update(
                "INSERT INTO record_connections (id, user_id, provider, lasting, created_at, last_sync_at, data) VALUES ('c1', ?, 'EPIC', 1, ?, ?, 'x')",
                id, now - 1000, now - 500,
            )
        }
        services.security.noteRecordSyncs(now - 3_600_000, now)
        services.security.noteRecordSyncs(now - 3_600_000, now)
        val events = services.access.list(id, 1)
        assertEquals(1, events.count { it.kind == com.health.api.AccessKind.RECORDS_SYNCED })
        assertEquals("Medical records from Epic were brought up to date", events.first().what)
    }

    @Test
    fun `browsers sign out by themselves after the person's chosen time, within the admin's maximum`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            val browser = signedIn()
            val defaults = browser.get("/api/security/idle").obj()
            assertEquals("WEEK_1", defaults.str("choice"))
            assertEquals("10080", defaults.str("effectiveMinutes"))
            val app = createClient { }
            val appToken = app.post("/api/auth/login") { json(login(app = true)) }.obj().str("token")

            val set = browser.putJson("/api/security/idle", """{"choice":"MINUTES_15"}""").obj()
            assertEquals("15", set.str("effectiveMinutes"))
            clock.addAndGet(10 * 60_000)
            assertEquals(HttpStatusCode.OK, browser.get("/api/me").status) // used: counts from now
            clock.addAndGet(14 * 60_000)
            assertEquals(HttpStatusCode.OK, browser.get("/api/me").status)
            clock.addAndGet(16 * 60_000)
            assertEquals(HttpStatusCode.Unauthorized, browser.get("/api/me").status)
            // The app keeps its sign-in (it syncs in the background) and locks itself instead.
            assertEquals(HttpStatusCode.OK, app.get("/api/security/idle") { bearerAuth(appToken) }.status)
            assertEquals("15", app.get("/api/security/idle") { bearerAuth(appToken) }.obj().str("effectiveMinutes"))
            val told = app.get("/api/security/history") { bearerAuth(appToken) }.obj()["events"]!!.jsonArray.map { it.jsonObject }
            assertTrue(told.any { it.str("what") == "Signed out after 15 minutes of not being used" })

            // Off: only the longest a browser ever stays (30 days unused).
            val again = signedIn()
            assertEquals(null, again.putJson("/api/security/idle", """{"choice":"OFF"}""").obj()["effectiveMinutes"])
            // The admin's maximum is shorter: it applies, also to browsers already signed in.
            services.settings.update { it.copy(maxIdleSignOut = com.health.api.IdleSignOut.HOUR_1) }
            services.security.applyIdleToAll()
            val capped = again.get("/api/security/idle").obj()
            assertEquals("60", capped.str("effectiveMinutes"))
            assertEquals(listOf("MINUTES_15", "HOUR_1"), capped["choices"]!!.jsonArray.map { it.jsonPrimitive.content })
            clock.addAndGet(61 * 60_000)
            assertEquals(HttpStatusCode.Unauthorized, again.get("/api/me").status)
        }
    }

    @Test
    fun `the first-run notice shows once per person, whichever app they're on`() = serverTest { services ->
        services.users.create("maddie", password = "correct horse")
        val web = signedIn()
        assertEquals("true", web.get("/api/me").obj().str("showDisclaimer"))
        val overview = web.get("/api/security").obj()
        assertEquals(Notices.DISCLAIMER, overview["disclaimer"]!!.jsonObject.str("text"))
        assertEquals("Got it", overview["disclaimer"]!!.jsonObject.str("button"))
        assertTrue(Notices.DISCLAIMER.startsWith("This app isn't covered by HIPAA and isn't HIPAA compliant."))
        val seen = web.post("/api/security/disclaimer") { csrf() }.obj()
        assertEquals("false", seen.str("show"))
        assertNotNull(seen["acknowledgedAt"])
        // On the phone too, it's been seen.
        val token = createClient { }.post("/api/auth/login") { json(login(app = true)) }.obj().str("token")
        assertEquals("false", createClient { }.get("/api/me") { bearerAuth(token) }.obj().str("showDisclaimer"))
    }

    // ---- HTTPS only ----

    /** A server as people run it; [mode]: `SAMH_HTTPS_ONLY` (null: the default, warn). */
    private fun productionConfig(trustProxy: Boolean = false, allowHttp: Boolean = false, mode: String? = "on") = ServerConfig(
        dataDir = Files.createTempDirectory("samh-https").toFile(), adminPassword = "break-glass-pw", outboundLoopback = true,
        trustProxy = trustProxy, allowHttp = allowHttp, overrides = mode?.let { mapOf("SAMH_HTTPS_ONLY" to it) }.orEmpty(),
    )

    private val adminLogin = """{"username":"admin","password":"break-glass-pw"}"""

    @Test
    fun `by default plain HTTP is still answered, but noted for the admin and marked in the history`() = serverTest(testServices(productionConfig(trustProxy = true, mode = null))) { services ->
        assertEquals(com.health.api.HttpsOnly.WARN, services.settings.get().httpsOnly)
        val client = createClient { followRedirects = false }
        // Plain HTTP through the proxy (or a proxy not trusted, the upgrade case): answered as before, with no HSTS.
        assertEquals(HttpStatusCode.OK, client.get("/api/auth/config") { header("X-Forwarded-For", "203.0.113.9") }.status)
        services.users.create("maddie", password = "correct horse")
        val app = client.post("/api/auth/login") { header("X-Forwarded-For", "203.0.113.9"); json(login(app = true)) }
        assertEquals(HttpStatusCode.OK, app.status)
        assertNull(app.headers["Strict-Transport-Security"])
        val token = app.obj().str("token")
        // The phone's background sync keeps working.
        assertEquals(HttpStatusCode.OK, client.get("/api/day/today") { bearerAuth(token); header("X-Forwarded-For", "203.0.113.9") }.status)
        val signIn = client.get("/api/security/history") { bearerAuth(token) }.obj()["events"]!!.jsonArray.map { it.jsonObject }.first { it.str("kind") == "SIGN_IN" }
        assertEquals("Signed in on the app with a password, over plain HTTP (not encrypted)", signIn.str("what"))
        assertEquals("true", signIn.str("attention"))

        // Admin › Server says so: the last time, and from outside.
        val admin = adminBrowser()
        val plain = admin.get("/api/admin/settings").obj()["plainHttp"]!!.jsonObject
        assertNotNull(plain["lastAt"])
        assertEquals("false", plain.str("fromHomeNetwork"))
        assertEquals("false", plain.str("readyToTurnOn"))
        client.get("/api/auth/config") { header("X-Forwarded-For", "192.168.1.20") }
        assertEquals("true", admin.get("/api/admin/settings").obj()["plainHttp"]!!.jsonObject.str("fromHomeNetwork"))
        // Sign-ins from this machine itself (an SSH tunnel, development) aren't marked.
        assertTrue(admin.history().first { it.str("kind") == "SIGN_IN" }["attention"]?.jsonPrimitive?.content != "true")
    }

    @Test
    fun `off answers plain HTTP without a redirect`() = serverTest(testServices(productionConfig(mode = "off"))) { services ->
        assertEquals(com.health.api.HttpsOnly.OFF, services.settings.get().httpsOnly)
        val client = createClient { followRedirects = false }
        assertEquals(HttpStatusCode.OK, client.get("/api/auth/config") { header("X-Forwarded-For", "203.0.113.9") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/api/auth/login") { header("X-Forwarded-For", "203.0.113.9"); json(adminLogin) }.status)
        assertTrue(Transport.modeOf("ON") == com.health.api.HttpsOnly.ON && Transport.modeOf("warn") == com.health.api.HttpsOnly.WARN && Transport.modeOf("nonsense") == null)
    }

    @Test
    fun `HTTPS only can only be turned on from a page that reached the server over HTTPS`() {
        val clock = AtomicLong(start)
        serverTest(testServices(productionConfig(mode = null), clock = clock::get)) { services ->
            suspend fun HttpClient.turnOn(base: String): HttpResponse {
                val settings = get("$base/api/admin/settings").obj()["settings"]!!.jsonObject
                val on = JsonObject(settings + ("httpsOnly" to kotlinx.serialization.json.JsonPrimitive("ON")))
                return putJson("$base/api/admin/settings", JsonObject(mapOf("settings" to on)).toString())
            }
            // Over plain HTTP (here, this machine itself): it would lock the admin out.
            val plain = adminBrowser().turnOn("")
            assertEquals(HttpStatusCode.Conflict, plain.status)
            assertEquals(Transport.WOULD_LOCK_OUT, plain.obj().str("error"))
            assertEquals(com.health.api.HttpsOnly.WARN, services.settings.get().httpsOnly)

            // "Ready to turn on": a day watched with no plain HTTP.
            val https = createClient { install(HttpCookies) }
            assertEquals(HttpStatusCode.OK, https.post("https://localhost/api/auth/login") { json(adminLogin) }.status)
            assertEquals("false", https.get("https://localhost/api/admin/settings").obj()["plainHttp"]!!.jsonObject.str("readyToTurnOn"))
            clock.addAndGet(25 * 3_600_000L)
            assertEquals("true", https.get("https://localhost/api/admin/settings").obj()["plainHttp"]!!.jsonObject.str("readyToTurnOn"))

            val turned = https.turnOn("https://localhost")
            assertEquals(HttpStatusCode.OK, turned.status)
            assertEquals(com.health.api.HttpsOnly.ON, services.settings.get().httpsOnly)
            assertEquals("max-age=31536000", turned.headers["Strict-Transport-Security"])
            val cookie = https.post("https://localhost/api/auth/login") { json(adminLogin) }.headers.getAll(HttpHeaders.SetCookie)!!.first { it.startsWith("samh_session=") }
            assertTrue("Secure" in cookie)
            // Now plain HTTP from outside is turned away.
            assertEquals(HttpStatusCode.Forbidden, createClient { }.post("/api/auth/login") { header("X-Forwarded-For", "203.0.113.9"); json(adminLogin) }.status)
        }
    }

    @Test
    fun `with HTTPS only on, plain HTTP is sent to HTTPS for pages, and refused for anything else`() = serverTest(testServices(productionConfig())) { services ->
        val client = createClient { followRedirects = false }
        // Through a proxy that isn't trusted: it isn't this machine, and nothing says it's HTTPS.
        val page = client.get("/today?x=1") { header("X-Forwarded-For", "203.0.113.9") }
        assertEquals(HttpStatusCode.MovedPermanently, page.status)
        assertEquals("https://localhost/today?x=1", page.headers[HttpHeaders.Location])
        val login = client.post("/api/auth/login") { header("X-Forwarded-For", "203.0.113.9"); json(adminLogin) }
        assertEquals(HttpStatusCode.Forbidden, login.status)
        assertTrue(login.bodyAsText().contains("only takes HTTPS"))
        assertTrue(login.headers.getAll(HttpHeaders.SetCookie).orEmpty().isEmpty())
        // Health checks still answer; this machine itself (no proxy) still works.
        assertEquals(HttpStatusCode.OK, client.get("/api/health") { header("X-Forwarded-For", "203.0.113.9") }.status)
        val local = client.post("/api/auth/login") { json(adminLogin) }
        assertEquals(HttpStatusCode.OK, local.status)
        assertNull(local.headers["Strict-Transport-Security"])

        // With an https public address, pages go there.
        services.settings.update { it.copy(publicUrl = "https://health.example.com") }
        val moved = client.get("/food") { header("X-Forwarded-For", "203.0.113.9") }
        assertEquals("https://health.example.com/food", moved.headers[HttpHeaders.Location])
        // Reached at that address (a TLS proxy not told to trust): HTTPS, so HSTS.
        services.settings.update { it.copy(publicUrl = "https://localhost") }
        val proxied = client.get("/api/auth/config") { header("X-Forwarded-For", "203.0.113.9") }
        assertEquals(HttpStatusCode.OK, proxied.status)
        assertEquals("max-age=31536000", proxied.headers["Strict-Transport-Security"])
        // HTTPS to the server itself.
        services.settings.update { it.copy(publicUrl = "") }
        val direct = client.get("https://localhost/api/auth/config") { header("X-Forwarded-For", "203.0.113.9") }
        assertEquals(HttpStatusCode.OK, direct.status)
        assertEquals("max-age=31536000", direct.headers["Strict-Transport-Security"])
    }

    @Test
    fun `behind a trusted proxy its X-Forwarded-Proto decides, with HSTS and secure cookies`() = serverTest(testServices(productionConfig(trustProxy = true))) { services ->
        val client = createClient { followRedirects = false }
        val https = client.post("/api/auth/login") { header("X-Forwarded-For", "198.51.100.7"); header("X-Forwarded-Proto", "https"); json(adminLogin) }
        assertEquals(HttpStatusCode.OK, https.status)
        assertEquals("max-age=31536000", https.headers["Strict-Transport-Security"])
        val cookie = https.headers.getAll(HttpHeaders.SetCookie)!!.first { it.startsWith("samh_session=") }
        assertTrue("Secure" in cookie && "HttpOnly" in cookie && "SameSite=Strict" in cookie)
        val plain = client.post("/api/auth/login") { header("X-Forwarded-For", "198.51.100.7"); header("X-Forwarded-Proto", "http"); json(adminLogin) }
        assertEquals(HttpStatusCode.Forbidden, plain.status)

        // The admin's opt-in for home networks, and only for them.
        services.settings.update { it.copy(plainHttpOnHomeNetwork = true) }
        assertEquals(HttpStatusCode.OK, client.post("/api/auth/login") { header("X-Forwarded-For", "192.168.1.20"); header("X-Forwarded-Proto", "http"); json(adminLogin) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/auth/login") { header("X-Forwarded-For", "203.0.113.5"); header("X-Forwarded-Proto", "http"); json(adminLogin) }.status)
    }

    @Test
    fun `the development flag takes plain HTTP from anywhere, and only when it's set`() {
        assertFalse(ServerConfig.fromEnvironment(emptyMap()).allowHttp)
        assertTrue(ServerConfig.fromEnvironment(mapOf("SAMH_ALLOW_HTTP" to "true")).allowHttp)
        assertTrue("SAMH_HTTP_ON_HOME_NETWORK" in ServerConfig.OVERRIDES && "SAMH_HTTPS_ONLY" in ServerConfig.OVERRIDES)
        serverTest(testServices(productionConfig(allowHttp = true))) {
            val client = createClient { followRedirects = false }
            assertEquals(HttpStatusCode.OK, client.post("/api/auth/login") { header("X-Forwarded-For", "203.0.113.9"); json(adminLogin) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/auth/config") { header("X-Forwarded-For", "203.0.113.9") }.status)
        }
        // From the environment, the home-network opt-in is applied at start.
        val config = productionConfig().copy(overrides = mapOf("SAMH_HTTP_ON_HOME_NETWORK" to "true"))
        val services = testServices(config)
        runBlocking { services.bootstrap() }
        assertTrue(runBlocking { services.settings.get() }.plainHttpOnHomeNetwork)
    }

    @Test
    fun `what counts as a home network or this machine`() {
        listOf("10.0.0.5", "172.16.0.1", "172.31.255.1", "192.168.1.20", "100.100.1.2", "169.254.3.4", "127.0.0.1", "::1", "fd12:3456::1", "fe80::1", "::ffff:192.168.0.9")
            .forEach { assertTrue(it, Transport.isHomeNetwork(it)) }
        listOf("8.8.8.8", "172.32.0.1", "100.128.0.1", "203.0.113.9", "2001:db8::1", "health.example.com", "")
            .forEach { assertFalse(it, Transport.isHomeNetwork(it)) }
        assertTrue(Transport.isLoopback("localhost"))
        assertFalse(Transport.isLoopback("10.0.0.1"))
        assertEquals("https://health.local/x", Transport.redirectTarget("", "health.local:8090", "/x"))
        assertEquals("https://h.example.com/x?y=1", Transport.redirectTarget("https://h.example.com/", "other", "/x?y=1"))
        assertEquals("https://other/x", Transport.redirectTarget("http://h.example.com", "other", "/x"))
        assertEquals(Transport.Verdict.OK, Transport.decide(false, HttpMethod.Post, "/api/x", false, true, false, false))
        assertEquals(Transport.Verdict.REFUSE, Transport.decide(false, HttpMethod.Post, "/api/x", false, false, false, true))
        assertEquals(Transport.Verdict.OK, Transport.decide(false, HttpMethod.Post, "/api/x", false, false, true, true))
        assertEquals(Transport.Verdict.REDIRECT, Transport.decide(false, HttpMethod.Head, "/", false, false, false, false))
    }

    @Test
    fun `an app that knows nothing of two-factor gets words it can show`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            services.users.create("maddie", password = "correct horse")
            enable(signedIn(), clock.get())
            // The old app reads "error" from any answer that isn't a success.
            val old = createClient { install(HttpCookies) }.post("/api/auth/login") { json(login(app = true)) }
            assertEquals(HttpStatusCode.Unauthorized, old.status)
            assertTrue(old.obj().str("error").contains("update it"))
        }
    }
}
