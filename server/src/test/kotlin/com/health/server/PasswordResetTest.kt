package com.health.server

import com.health.api.DataPath
import com.health.api.DigestPrefs
import com.health.server.platform.Mailer
import com.health.server.platform.SmtpSettings
import com.health.server.security.Base32
import com.health.server.security.PasswordResetService
import com.health.server.security.Totp
import com.health.server.util.hex
import com.health.server.util.sha256
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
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
import java.util.concurrent.atomic.AtomicLong

/** Password resets: an admin starts one, the person finishes it (security/PasswordResets.kt). */
class PasswordResetTest {
    /** Five seconds into a 30-second step, so codes don't change mid-test unless the clock is moved. */
    private val start = 1_800_000_000_000L + 5_000
    private val day = 86_400_000L

    private fun code(secret: String, at: Long) = Totp.code(Base32.decode(secret)!!, Totp.stepOf(at))

    private fun login(password: String = "correct horse", app: Boolean = false) = """{"username":"maddie","password":"$password","app":$app,"deviceName":"Pixel 8"}"""

    private suspend fun ApplicationTestBuilder.signedIn(password: String = "correct horse"): HttpClient =
        browser().also { assertEquals(HttpStatusCode.OK, it.post("/api/auth/login") { json(login(password)) }.status) }

    /** Turns two-factor on for [client]'s account: its secret and recovery codes. */
    private suspend fun enable(client: HttpClient, at: Long): Pair<String, List<String>> {
        val secret = client.postJson("/api/security/two-factor/setup", "{}").obj().str("secret")
        val confirmed = client.postJson("/api/security/two-factor/confirm", """{"code":"${code(secret, at)}"}""")
        assertEquals(HttpStatusCode.OK, confirmed.status)
        return secret to confirmed.obj()["codes"]!!.jsonArray.map { it.jsonPrimitive.content }
    }

    private suspend fun HttpClient.startReset(id: String, lost: Boolean = false): HttpResponse = postJson("/api/admin/users/$id/reset", """{"lostTwoFactor":$lost}""")

    private fun tokenOf(link: JsonObject): String = link.str("url").substringAfter("#")

    private suspend fun ApplicationTestBuilder.check(token: String): HttpResponse = createClient { }.post("/api/auth/reset/check") { json("""{"token":"$token"}""") }

    private suspend fun ApplicationTestBuilder.finish(token: String, password: String, code: String? = null): HttpResponse =
        createClient { }.post("/api/auth/reset") { json("""{"token":"$token","password":"$password"${code?.let { ",\"code\":\"$it\"" }.orEmpty()}}""") }

    private suspend fun HttpClient.history(): List<JsonObject> = get("/api/security/history?days=30").obj()["events"]!!.jsonArray.map { it.jsonObject }

    private suspend fun HttpClient.rightNow(): List<JsonObject> = get("/api/feed").obj()["now"]!!.jsonArray.map { it.jsonObject }.filter { it.str("kind") == "ACCOUNT" }

    private suspend fun HttpClient.resetOf(id: String): JsonObject? =
        get("/api/admin/users").json().jsonArray.map { it.jsonObject }.first { it.str("id") == id }["reset"]?.jsonObject

    @Test
    fun `an admin can't set a password or turn two-factor off`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val id = services.users.create("maddie", password = "correct horse").id
            val (secret, _) = enable(signedIn(), clock.get())
            val admin = adminBrowser()
            val refused = admin.postJson("/api/admin/users/$id/password", """{"password":"admins-choice-1","clearTwoFactor":true}""")
            assertEquals(HttpStatusCode.Gone, refused.status)
            assertTrue(refused.bodyAsText().contains("Start a password reset instead"))
            val user = services.users.byId(id)!!
            assertTrue(user.twoFactor)
            assertFalse(user.mustChangePassword)
            assertNull(user.twoFactorClearedByAdminAt)
            // The admin's password doesn't work; hers still asks for her code.
            assertEquals(HttpStatusCode.Unauthorized, browser().post("/api/auth/login") { json(login("admins-choice-1")) }.status)
            val first = browser().post("/api/auth/login") { json(login()) }
            assertEquals(HttpStatusCode.Unauthorized, first.status)
            assertNotNull(first.obj()["secondStep"])

            // Starting a reset changes nothing by itself, and only admins can.
            val link = admin.startReset(id, lost = true).obj()
            assertEquals(HttpStatusCode.Forbidden, signedInWithCode(secret, clock).startReset(id).status)
            assertTrue(services.users.byId(id)!!.twoFactor)
            assertEquals(HttpStatusCode.Unauthorized, browser().post("/api/auth/login") { json(login()) }.status)
            // The admin only ever sees where it stands, never the link again.
            val listed = admin.get("/api/admin/users").bodyAsText()
            assertFalse(listed.contains(tokenOf(link)))
            assertEquals("STARTED", admin.resetOf(id)!!.str("state"))
        }
    }

    /** Maddie signed in with her code (a step on from the last one used). */
    private suspend fun ApplicationTestBuilder.signedInWithCode(secret: String, clock: AtomicLong): HttpClient {
        clock.addAndGet(30_000)
        val client = browser()
        val token = client.post("/api/auth/login") { json(login()) }.obj()["secondStep"]!!.jsonObject.str("token")
        assertEquals(HttpStatusCode.OK, client.post("/api/auth/login/code") { json("""{"token":"$token","code":"${code(secret, clock.get())}"}""") }.status)
        return client
    }

    @Test
    fun `a reset link is random, kept only as a hash, works once, and a new one replaces the old`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val id = services.users.create("maddie", password = "correct horse").id
            val admin = adminBrowser()
            val started = admin.startReset(id)
            assertEquals(HttpStatusCode.OK, started.status)
            val link = started.obj()
            assertTrue(link.str("url").startsWith("http://localhost/reset#"))
            assertEquals(start + day, link.str("expiresAt").toLong())
            assertEquals("false", link.str("emailed"))
            val first = tokenOf(link)
            // 256 bits, base64url without padding.
            assertEquals(43, first.length)

            // A second reset replaces the first: its link stops working.
            val second = tokenOf(admin.startReset(id).obj())
            assertTrue(first != second)
            assertEquals(HttpStatusCode.Gone, check(first).status)

            // Only a hash is kept: the token is in no column of the table.
            val rows = services.db.tx {
                query("SELECT * FROM password_resets") { row ->
                    listOf("user_id", "token_hash", "lost_two_factor", "emailed", "created_at", "expires_at", "completed_at").map { row.stringOrNull(it).orEmpty() }
                }
            }
            assertEquals(1, rows.size)
            assertTrue(rows.single().none { it.contains(second) || it.contains(first) })
            assertEquals(sha256("samh-reset:$second").hex(), PasswordResetService.hash(second))
            assertTrue(PasswordResetService.hash(second) in rows.single())

            val checked = check(second)
            assertEquals(HttpStatusCode.OK, checked.status)
            assertEquals("maddie", checked.obj().str("username"))
            assertEquals("false", checked.obj().str("needsCode"))

            // The new password follows the usual rules, and a refusal doesn't use the link up.
            assertEquals(HttpStatusCode.BadRequest, finish(second, "short").status)
            assertEquals(HttpStatusCode.OK, finish(second, "maddies-new-1").status)
            // Once only.
            assertEquals(HttpStatusCode.Gone, finish(second, "someone-elses-2").status)
            assertEquals(HttpStatusCode.Gone, check(second).status)
            assertEquals(HttpStatusCode.Unauthorized, browser().post("/api/auth/login") { json(login("someone-elses-2")) }.status)
            assertEquals(HttpStatusCode.OK, browser().post("/api/auth/login") { json(login("maddies-new-1")) }.status)
            val status = admin.resetOf(id)!!
            assertEquals("COMPLETED", status.str("state"))
            assertNotNull(status["completedAt"])
            // Junk tokens are simply gone.
            assertEquals(HttpStatusCode.Gone, check("not-a-token").status)
            assertEquals(HttpStatusCode.Gone, finish("", "maddies-new-1").status)
        }
    }

    @Test
    fun `a reset link runs out after a day`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val id = services.users.create("maddie", password = "correct horse").id
            val admin = adminBrowser()
            val token = tokenOf(admin.startReset(id).obj())
            clock.addAndGet(day - 1)
            assertEquals(HttpStatusCode.OK, check(token).status)
            clock.addAndGet(1)
            assertEquals(HttpStatusCode.Gone, check(token).status)
            assertEquals(HttpStatusCode.Gone, finish(token, "maddies-new-1").status)
            assertEquals("EXPIRED", admin.resetOf(id)!!.str("state"))
            assertEquals(HttpStatusCode.OK, browser().post("/api/auth/login") { json(login()) }.status)
        }
    }

    @Test
    fun `two-factor is still asked for unless they've lost it`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val id = services.users.create("maddie", password = "correct horse").id
            val (secret, recovery) = enable(signedIn(), clock.get())
            val admin = adminBrowser()

            // An admin holding the link still can't get in without her second factor.
            val token = tokenOf(admin.startReset(id).obj())
            val checked = check(token).obj()
            assertEquals("true", checked.str("needsCode"))
            assertEquals("false", checked.str("lostTwoFactor"))
            assertEquals(HttpStatusCode.BadRequest, finish(token, "admins-choice-1").status)
            assertEquals(HttpStatusCode.BadRequest, finish(token, "admins-choice-1", "000000").status)
            assertEquals(HttpStatusCode.OK, check(token).status)
            clock.addAndGet(30_000)
            assertEquals(HttpStatusCode.OK, finish(token, "maddies-new-1", code(secret, clock.get())).status)
            assertTrue(services.users.byId(id)!!.twoFactor)
            assertEquals(HttpStatusCode.Unauthorized, browser().post("/api/auth/login") { json(login("maddies-new-1")) }.status)

            // A recovery code does as well, and the history says one was used.
            val again = tokenOf(admin.startReset(id).obj())
            assertEquals(HttpStatusCode.OK, finish(again, "maddies-new-2", recovery.first()).status)
            assertTrue(services.users.byId(id)!!.twoFactor)

            // Lost: no code asked; it's turned off, and set up again before anything else.
            val lost = tokenOf(admin.startReset(id, lost = true).obj())
            val lostCheck = check(lost).obj()
            assertEquals("false", lostCheck.str("needsCode"))
            assertEquals("true", lostCheck.str("lostTwoFactor"))
            val done = finish(lost, "maddies-new-3")
            assertEquals(HttpStatusCode.OK, done.status)
            assertEquals("true", done.obj().str("twoFactorSetupNext"))
            val user = services.users.byId(id)!!
            assertFalse(user.twoFactor)
            assertTrue(user.twoFactorSetupDue)
            // Turned off by her own reset, not by an admin.
            assertNull(user.twoFactorClearedByAdminAt)

            val maddie = browser()
            val signIn = maddie.post("/api/auth/login") { json(login("maddies-new-3")) }
            assertEquals(HttpStatusCode.OK, signIn.status)
            assertEquals("true", signIn.obj().str("twoFactorSetupRequired"))
            val refused = maddie.get("/api/day/today")
            assertEquals(HttpStatusCode.Forbidden, refused.status)
            assertTrue(refused.bodyAsText().contains("Set up two-factor sign-in again first"))
            assertEquals("true", maddie.get("/api/me").obj().str("twoFactorSetupRequired"))
            clock.addAndGet(30_000)
            enable(maddie, clock.get())
            assertEquals(HttpStatusCode.OK, maddie.get("/api/day/today").status)
            assertFalse(services.users.byId(id)!!.twoFactorSetupDue)
            val history = maddie.history().map { it.str("what") }
            assertTrue(history.any { it.contains("using a recovery code") })
            assertTrue(history.any { it.contains("two-factor sign-in turned off to set up again") })
        }
    }

    @Test
    fun `finishing signs out everywhere, and the history and notices say so`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val id = services.users.create("maddie", password = "correct horse").id
            val maddie = signedIn()
            val app = createClient { }.post("/api/auth/login") { json(login(app = true)) }.obj().str("token")
            val admin = adminBrowser()
            val token = tokenOf(admin.startReset(id).obj())

            // Told at once: her history, Today's Right now, and Security.
            val started = maddie.history().first { it.str("what").startsWith("An admin started a password reset") }
            assertEquals("PASSWORD_CHANGED", started.str("kind"))
            assertEquals("true", started.str("attention"))
            val now = maddie.rightNow()
            assertEquals(listOf(PasswordResetService.STARTED_TITLE), now.map { it.str("title") })
            assertEquals("security.open", now.single()["action"]!!.jsonObject.str("action"))
            assertNotNull(maddie.get("/api/security").obj()["resetPending"])
            // Nothing of hers in the admin's own history.
            assertTrue(admin.history().none { it.str("what").contains("reset") })

            assertEquals(HttpStatusCode.OK, finish(token, "maddies-new-1").status)
            // Every sign-in is signed out, the app's too.
            assertEquals(HttpStatusCode.Unauthorized, maddie.get("/api/me").status)
            assertEquals(HttpStatusCode.Unauthorized, createClient { }.get("/api/me") { bearerAuth(app) }.status)

            // Her next sign-in says so.
            val back = signedIn("maddies-new-1")
            val me = back.get("/api/me").obj()["user"]!!.jsonObject
            assertEquals(start.toString(), me.str("passwordResetAt"))
            assertEquals("false", me.str("mustChangePassword"))
            assertEquals(start.toString(), back.get("/api/security").obj().str("passwordResetAt"))
            assertNull(back.get("/api/security").obj()["resetPending"])
            val done = back.rightNow().single()
            assertTrue(done.str("title").startsWith("Your password was reset on "))
            val history = back.history().first { it.str("what").startsWith("Your password was reset with the link an admin started") }
            assertEquals("true", history.str("attention"))
            assertTrue(history.str("what").contains("signed you out everywhere"))

            // Today stops saying so after a week; Security keeps it.
            // (Browsers signed in a week ago have signed out by themselves by then.)
            clock.addAndGet(8 * day)
            assertTrue(signedIn("maddies-new-1").rightNow().isEmpty())
            assertEquals("COMPLETED", adminBrowser().resetOf(id)!!.str("state"))
        }
    }

    @Test
    fun `the link is emailed where mail is set up, and never to an account that can't use it`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val sent = mutableListOf<Pair<String, String>>()
            services.platform.mailer = Mailer { to, _, text, _ -> sent += to to text }
            services.settings.update { it.copy(smtp = SmtpSettings(enabled = true, host = "smtp.example.com", from = "health@example.com")) }
            val id = services.users.create("maddie", password = "correct horse").id
            val admin = adminBrowser()

            // No address given: shown to the admin only.
            assertEquals("false", admin.startReset(id).obj().str("emailed"))
            assertTrue(sent.isEmpty())

            services.profiles.put(id, services.profiles.get(id).copy(digest = DigestPrefs(email = "maddie@example.com")))
            val link = admin.startReset(id).obj()
            assertEquals("true", link.str("emailed"))
            assertEquals("maddie@example.com", sent.single().first)
            assertTrue(sent.single().second.contains(link.str("url")))
            assertEquals("true", admin.resetOf(id)!!.str("emailed"))
            assertTrue(signedIn().history().any { it.str("what").startsWith("An admin started") && it.str("what").contains("emailed to you") })

            // Email paused in Where your data goes: not emailed.
            services.privacy.set(id, DataPath.EMAIL, true)
            assertEquals("false", admin.startReset(id).obj().str("emailed"))
            assertEquals(1, sent.size)

            // Single sign-on accounts reset their password there; an account that's off is turned on first.
            val sso = services.users.create("sam", oidcIssuer = "https://auth.example.com", oidcSubject = "s-1").id
            val refused = admin.startReset(sso)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertTrue(refused.bodyAsText().contains("single sign-on"))
            admin.patchJson("/api/admin/users/$id", """{"disabled":true}""")
            assertEquals(HttpStatusCode.BadRequest, admin.startReset(id).status)
            assertEquals(HttpStatusCode.NotFound, admin.startReset("nobody").status)
        }
    }

    @Test
    fun `a new account comes with a set-up link, never a password from the admin`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val sent = mutableListOf<Pair<String, String>>()
            services.platform.mailer = Mailer { to, subject, text, _ -> sent += to to "$subject\n$text" }
            val admin = adminBrowser()
            // Asked of sign-ins from now on (the admin's own was made before).
            services.settings.update { it.copy(smtp = SmtpSettings(enabled = true, host = "smtp.example.com", from = "health@example.com"), requireTwoFactor = true) }

            assertEquals(HttpStatusCode.BadRequest, admin.postJson("/api/admin/users", """{"username":"maddie","email":"not an address"}""").status)
            val made = admin.postJson("/api/admin/users", """{"username":"maddie","displayName":"Maddie","email":"maddie@example.com"}""")
            assertEquals(HttpStatusCode.OK, made.status)
            val link = made.obj()
            assertEquals("SET_UP", link.str("purpose"))
            assertEquals(start + 3 * day, link.str("expiresAt").toLong())
            assertEquals("true", link.str("emailed"))
            assertTrue(link.str("url").startsWith("http://localhost/reset#"))
            assertEquals("maddie@example.com", sent.single().first)
            assertTrue(sent.single().second.startsWith("Choose your password for "))
            assertTrue(sent.single().second.contains(link.str("url")))
            val id = link["user"]!!.jsonObject.str("id")
            val user = services.users.byId(id)!!
            assertFalse(user.hasPassword)
            assertFalse(user.mustChangePassword)
            assertNull(user.passwordSetByAdminAt)
            // The address was for the email only: nothing of theirs keeps it.
            assertNull(services.profiles.get(id).digest.email)
            val status = admin.resetOf(id)!!
            assertEquals("SET_UP", status.str("purpose"))
            assertEquals("STARTED", status.str("state"))

            val token = tokenOf(link)
            clock.addAndGet(3 * day - 1)
            val checked = check(token).obj()
            assertEquals("SET_UP", checked.str("purpose"))
            assertEquals("false", checked.str("needsCode"))
            val done = finish(token, "maddies-own-1")
            assertEquals(HttpStatusCode.OK, done.status)
            assertEquals("SET_UP", done.obj().str("purpose"))
            assertEquals(HttpStatusCode.Gone, finish(token, "someone-elses-2").status)
            val after = services.users.byId(id)!!
            assertTrue(after.hasPassword)
            assertFalse(after.mustChangePassword)
            // Choosing a first password isn't a reset: nothing says it was reset.
            assertNull(after.passwordResetAt)

            // The first sign-in follows the server's two-factor rule, as any other.
            val maddie = browser()
            val signIn = maddie.post("/api/auth/login") { json(login("maddies-own-1")) }
            assertEquals(HttpStatusCode.OK, signIn.status)
            assertEquals("true", signIn.obj().str("twoFactorSetupRequired"))
            assertEquals(HttpStatusCode.Forbidden, maddie.get("/api/day/today").status)
            enable(maddie, clock.get())
            assertTrue(maddie.history().any { it.str("what") == "You chose your password with the set-up link" })
            assertTrue(maddie.rightNow().isEmpty())
            assertEquals("COMPLETED", admin.resetOf(id)!!.str("state"))
        }
    }

    @Test
    fun `a set-up link runs out after three days, and the admin can make another`() {
        val clock = AtomicLong(start)
        serverTest(testServices(clock = clock::get)) { services ->
            val admin = adminBrowser()
            val link = admin.postJson("/api/admin/users", """{"username":"maddie"}""").obj()
            assertEquals("false", link.str("emailed"))
            val id = link["user"]!!.jsonObject.str("id")
            clock.addAndGet(3 * day)
            assertEquals(HttpStatusCode.Gone, check(tokenOf(link)).status)
            val fresh = adminBrowser()
            assertEquals("EXPIRED", fresh.resetOf(id)!!.str("state"))
            // "Start a password reset" on an account that never chose one makes a new set-up link.
            val again = fresh.startReset(id).obj()
            assertEquals("SET_UP", again.str("purpose"))
            assertEquals(HttpStatusCode.OK, finish(tokenOf(again), "maddies-own-1").status)
            assertEquals(HttpStatusCode.OK, browser().post("/api/auth/login") { json(login("maddies-own-1")) }.status)
            assertTrue(services.users.byId(id)!!.hasPassword)
        }
    }
}
