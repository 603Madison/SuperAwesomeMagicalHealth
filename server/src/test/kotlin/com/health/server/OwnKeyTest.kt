package com.health.server

import com.health.api.AccessKind
import com.health.api.AiAuditEntry
import com.health.api.AiConsent
import com.health.api.Digest
import com.health.api.Medication
import com.health.api.Module
import com.health.api.OwnKeyState
import com.health.api.Photo
import com.health.api.Role
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.Supply
import com.health.api.SupplyKind
import com.health.api.User
import com.health.api.Webhook
import com.health.api.WebhookEvent
import com.health.server.auth.SessionStore
import com.health.server.keys.KeyCrypto
import com.health.server.keys.KeyLocked
import com.health.server.keys.KeyMigration
import com.health.server.keys.KeyRing
import com.health.server.keys.Keys
import com.health.server.keys.PersonalBox
import com.health.server.keys.RecoveryKey
import com.health.server.modules.EntryKind
import com.health.server.util.Random
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO

/**
 * Each person's own key (keys/): turning it on and off re-seals every sealed kind and loses
 * nothing (even stopped half-way), sign-ins with and without it, approving a new device, the
 * recovery key, revoked sign-ins, the key in memory for background work, shares, connector links,
 * admins, everyone else unchanged, and a backup's round trip.
 */
class OwnKeyTest {
    private fun services(clock: () -> Long = System::currentTimeMillis, config: ServerConfig? = null): Services =
        (if (config != null) testServices(config = config, clock = clock) else testServices(clock = clock)).also { cheap(it) }

    /** Quick Argon2id for tests, and re-sealing as it's asked (not launched). */
    private fun cheap(s: Services) {
        s.keys.argon2 = KeyCrypto.Argon2(memoryKiB = 256, iterations = 1, parallelism = 1)
        s.keys.inBackground = false
    }

    private fun HttpRequestBuilder.bearer(token: String) = header(HttpHeaders.Authorization, "Bearer $token")

    private suspend fun HttpClient.getAs(token: String, path: String, view: String? = null): HttpResponse =
        get(path) {
            bearer(token)
            view?.let { header("X-SAMH-View", it) }
        }

    private suspend fun HttpClient.postAs(token: String, path: String, body: String = "{}"): HttpResponse =
        post(path) {
            bearer(token)
            json(body)
        }

    private suspend fun ssoUser(s: Services, name: String): User =
        s.users.create(username = name, displayName = name.replaceFirstChar { it.uppercase() }, role = Role.USER, oidcIssuer = "https://id.example.org", oidcSubject = "sub-$name")

    /** A sign-in as a new device would get one through single sign-on (no key handed to it). */
    private suspend fun signIn(s: Services, user: User, kind: SessionKind = SessionKind.APP, name: String = "Phone"): String =
        s.sessions.create(user.id, kind, name, meta = SessionStore.Meta("203.0.113.7", SignInMethod.SSO))

    /** Turns the key on from [token]'s sign-in, typing back the groups asked for. Returns the recovery key. */
    private suspend fun HttpClient.turnOn(token: String): String {
        val start = postAs(token, "/api/keys/start")
        assertEquals(start.bodyAsText(), HttpStatusCode.OK, start.status)
        val setup = start.obj()
        val recovery = setup.str("recoveryKey")
        val groups = setup["confirmGroups"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertEquals(2, groups.size)
        // A wrong group is refused, and nothing is saved.
        val wrong = postAs(token, "/api/keys/confirm", """{"setupId":"${setup.str("setupId")}","groups":["ZZZZ","ZZZZ"]}""")
        assertEquals(HttpStatusCode.BadRequest, wrong.status)
        val typed = groups.joinToString(",") { "\"${RecoveryKey.group(recovery, it).lowercase()}\"" }
        val confirmed = postAs(token, "/api/keys/confirm", """{"setupId":"${setup.str("setupId")}","groups":[$typed]}""")
        assertEquals(confirmed.bodyAsText(), HttpStatusCode.OK, confirmed.status)
        return recovery
    }

    private suspend fun dekOf(s: Services, userId: String, token: String): ByteArray =
        s.vault.unwrapSession(userId, SessionStore.idOf(token), token) ?: error("No wrap for that sign-in")

    private suspend fun <T> withDek(userId: String, dek: ByteArray?, block: suspend () -> T): T {
        if (dek == null) return block()
        val ring = KeyRing().also { it.put(userId, dek) }
        return try {
            withContext(Keys.element(ring)) { block() }
        } finally {
            ring.wipe()
        }
    }

    private fun jpeg(): ByteArray {
        val img = java.awt.image.BufferedImage(64, 48, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 64) for (y in 0 until 48) img.setRGB(x, y, (x * 4 shl 16) or (y * 5 shl 8) or 80)
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpeg", it) }.toByteArray()
    }

    /** Something of every sealed kind for [userId], through the stores that keep them. */
    private suspend fun seed(s: Services, userId: String, token: String) {
        val now = s.clock()
        val today = s.profiles.days(userId).today(now)
        s.profiles.put(userId, s.profiles.get(userId).copy(modules = s.profiles.get(userId).modules + Module.MEDICATIONS))
        repeat(5) { i -> s.entries.put(userId, EntryKind.JOURNAL, null, today.minusDays(i.toLong()), now - i * 86_400_000L, "Entry $i", String.serializer()) }
        s.modules.meds.save(userId, Medication(name = "Estradiol", dose = "2 mg"))
        s.supplies.save(userId, Supply(name = "Pads", kind = SupplyKind.entries.first()))
        s.userSettings.put(userId, "food.shopping.test", "oat milk", String.serializer())
        s.userSettings.put(userId, "security.idle.test", "kept with the server's key", String.serializer())
        s.ai.store.saveConsent(userId, com.health.server.ai.AiStore.StoredConsent(AiConsent(acknowledged = true), "anthropic"))
        s.ai.store.audit(userId, AiAuditEntry(now, "chat", emptySet(), listOf("day"), "model"))
        val records = com.health.server.records.RecordStore(s.db, s.personal, s.clock)
        val connection = records.insert(
            userId, com.health.api.RecordProvider.EPIC,
            com.health.server.records.RecordStore.Access(organization = "Clinic", fhirBaseUrl = "https://fhir.example.org", tokenEndpoint = "https://fhir.example.org/token", accessToken = "secret-token", patient = "p1"),
        )
        s.db.tx {
            update(
                "INSERT INTO record_items (id, user_id, connection_id, source_key, kind, data, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                "item1", userId, connection.id, "Observation/1", "LAB", s.personal.seal(userId, """{"title":"A1c"}""", "record-item:$userId:item1"), now,
            )
            update(
                "INSERT INTO record_claims (id, user_id, connection_id, source_key, kind, data, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                "claim1", userId, connection.id, "EOB/1", "CLAIM", s.personal.seal(userId, """{"title":"Visit"}""", "record-claim:$userId:claim1"), now,
            )
            update(
                "INSERT INTO health_alerts (id, user_id, key, kind, level, start_at, created_at, updated_at, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "alert1", userId, "k1", com.health.api.AlertKind.entries.first().name, com.health.api.AlertLevel.WATCH.name, now, now, now, s.personal.seal(userId, """{"title":"High heart rate"}""", "alert:$userId:alert1"),
            )
            update(
                "INSERT INTO ai_insights (id, user_id, key, kind, created_at, updated_at, data) VALUES (?, ?, ?, ?, ?, ?, ?)",
                "insight1", userId, "ai:sleep:shorter nights", "TREND", now, now, s.personal.seal(userId, """{"title":"Shorter nights","body":"Down a little."}""", "ai_insight:$userId:insight1"),
            )
        }
        s.access.record(userId, AccessKind.OTHER, "Something happened")
        s.platform.digests.store(userId, Digest(today.minusDays(7).toString(), today.toString(), now, "Your week", emptyList()))
        s.platform.webhooks.create(userId, Webhook("Hook", "https://hooks.example.org/x", setOf(WebhookEvent.DOSE_DUE)))
        s.photos.upload(userId, jpeg(), Photo(album = "Transition", at = now))
    }

    private data class Snapshot(val values: Map<String, String>, val prefixes: Map<String, String>, val files: Map<String, ByteArray>)

    /** Every sealed value of [userId]'s, opened (with [dek] where it's under their key), and each photo file's picture. */
    private suspend fun snapshot(s: Services, userId: String, dek: ByteArray?): Snapshot = withDek(userId, dek) {
        val values = mutableMapOf<String, String>()
        val prefixes = mutableMapOf<String, String>()
        for (spec in KeyMigration.SPECS) {
            val rows = s.db.tx {
                query("SELECT ${spec.keys.joinToString()}, ${spec.column} AS v FROM ${spec.table} WHERE user_id = ? AND ${spec.column} IS NOT NULL${spec.extra}", userId) { r ->
                    spec.keys.map { r.string(it) } to r.string("v")
                }
            }
            assertTrue("Nothing seeded in ${spec.table}", rows.isNotEmpty())
            rows.forEach { (keys, value) ->
                val id = "${spec.table}|${keys.joinToString("|")}"
                values[id] = s.personal.open(userId, value, spec.context(userId, keys))
                prefixes[id] = value.take(3)
            }
        }
        val files = mutableMapOf<String, ByteArray>()
        s.db.tx { query("SELECT id, file, thumb FROM photos WHERE user_id = ?", userId) { Triple(it.string("id"), it.string("file"), it.string("thumb")) } }.forEach { (id, file, thumb) ->
            files["$id|image"] = s.personal.openBytes(userId, File(s.photos.folderOf(userId), file).readBytes(), "photo:$userId:$id:image")
            files["$id|thumb"] = s.personal.openBytes(userId, File(s.photos.folderOf(userId), thumb).readBytes(), "photo:$userId:$id:thumb")
        }
        Snapshot(values, prefixes, files)
    }

    /** Every value as it was, and as many rows (the access history only grows: turning it on or off is in it). */
    private fun assertSame(before: Snapshot, after: Snapshot) {
        fun counted(keys: Set<String>) = keys.filterNot { it.startsWith("access_events|") || it.startsWith("sessions|") }.toSet()
        assertEquals("Row counts", counted(before.values.keys), counted(after.values.keys))
        assertTrue("Rows kept", after.values.keys.containsAll(before.values.keys))
        before.values.forEach { (id, plain) -> assertEquals("Value of $id", plain, after.values[id]) }
        assertEquals(before.files.keys, after.files.keys)
        before.files.forEach { (id, bytes) -> assertArrayEquals("Photo $id", bytes, after.files[id]) }
    }

    private fun filePrefixes(s: Services, userId: String): List<Boolean> =
        s.photos.folderOf(userId).listFiles().orEmpty().filter { it.name.endsWith(".sealed") }.map { PersonalBox.isPersonalBytes(it.readBytes()) }

    // ---- The building blocks ----

    @Test
    fun `the recovery key reads back however it's typed, and sealing to a key opens only with it`() {
        val (formatted, secret) = RecoveryKey.generate()
        assertEquals(8, formatted.split('-').size)
        assertTrue(formatted.split('-').all { it.length == 4 })
        assertArrayEquals(secret, RecoveryKey.parse(formatted))
        assertArrayEquals(secret, RecoveryKey.parse(formatted.lowercase().replace("-", " ").replace('0', 'o').replace('1', 'l')))
        assertNull(RecoveryKey.parse("too short"))

        val pair = KeyCrypto.newKeyPair()
        val sealed = KeyCrypto.sealTo(pair.public.encoded, "hello".toByteArray(), "row:1")
        assertEquals("hello", String(KeyCrypto.openWith(pair.private, pair.public.encoded, sealed, "row:1")))
        assertThrows(Exception::class.java) { KeyCrypto.openWith(pair.private, pair.public.encoded, sealed, "row:2") }
        val other = KeyCrypto.newKeyPair()
        assertThrows(Exception::class.java) { KeyCrypto.openWith(other.private, other.public.encoded, sealed, "row:1") }

        val key = KeyCrypto.newDek()
        val box = KeyCrypto.seal(key, "x".toByteArray(), "a")
        assertThrows(Exception::class.java) { KeyCrypto.open(KeyCrypto.newDek(), box, "a") }
        assertEquals(32, KeyCrypto.argon2id(secret, Random.bytes(16), KeyCrypto.Argon2(256, 1, 1)).size)
    }

    // ---- Everyone else ----

    @Test
    fun `everyone without their own key is sealed with the server's key exactly as before`() = serverTest(services()) { s ->
        val local = s.users.create("lou", password = "a-long-password-1")
        val token = signIn(s, local, SessionKind.APP)
        seed(s, local.id, token)
        val snap = snapshot(s, local.id, null)
        assertTrue(snap.prefixes.values.all { it == "v1:" })
        assertTrue(filePrefixes(s, local.id).none { it })
        // The server's own key opens them, as ever.
        val med = s.db.tx { one("SELECT id, data FROM medications WHERE user_id = ?", local.id) { it.string("id") to it.string("data") } }!!
        assertTrue(s.box.open(med.second, "medication:${local.id}:${med.first}").contains("Estradiol"))
        val me = client.getAs(token, "/api/me").obj()
        assertEquals("OFF", me.str("ownKey"))
        assertFalse(me["locked"]!!.jsonPrimitive.boolean)
        // A password account can't turn it on.
        val status = client.getAs(token, "/api/keys").obj()
        assertFalse(status["available"]!!.jsonPrimitive.boolean)
        assertEquals(HttpStatusCode.Forbidden, client.postAs(token, "/api/keys/start").status)
        assertEquals(HttpStatusCode.OK, client.getAs(token, "/api/meds").status)
        assertEquals(0L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps") })
    }

    @Test
    fun `the break-glass admin can't turn it on`() = serverTest(services()) { s ->
        val admin = s.users.breakGlass()!!
        val token = signIn(s, admin, SessionKind.WEB)
        assertFalse(client.getAs(token, "/api/keys").obj()["available"]!!.jsonPrimitive.boolean)
        assertEquals(HttpStatusCode.Forbidden, client.postAs(token, "/api/keys/start").status)
    }

    // ---- Turning it on and off ----

    @Test
    fun `turning it on re-seals every sealed kind, and turning it off brings each back`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val token = signIn(s, sam)
        seed(s, sam.id, token)
        val before = snapshot(s, sam.id, null)
        assertTrue(before.prefixes.values.all { it == "v1:" })

        assertTrue(client.getAs(token, "/api/keys").obj()["available"]!!.jsonPrimitive.boolean)
        client.turnOn(token)
        assertEquals(OwnKeyState.ON, s.vault.state(sam.id))
        val dek = dekOf(s, sam.id, token)
        val on = snapshot(s, sam.id, dek)
        assertSame(before, on)
        // Every value is under their key, but the server-only settings.
        on.prefixes.forEach { (id, prefix) -> assertEquals(id, "u1:", prefix) }
        val serverSetting = s.db.tx { one("SELECT data FROM user_settings WHERE user_id = ? AND key = 'security.idle.test'", sam.id) { it.string("data") } }!!
        assertTrue(serverSetting.startsWith("v1:"))
        assertTrue(filePrefixes(s, sam.id).isNotEmpty() && filePrefixes(s, sam.id).all { it })
        // The server's key opens none of it, and nothing is opened without their key in hand.
        val med = s.db.tx { one("SELECT id, data FROM medications WHERE user_id = ?", sam.id) { it.string("id") to it.string("data") } }!!
        assertThrows(Exception::class.java) { s.box.open(med.second, "medication:${sam.id}:${med.first}") }
        assertThrows(KeyLocked::class.java) { s.personal.open(sam.id, med.second, "medication:${sam.id}:${med.first}") }
        assertThrows(KeyLocked::class.java) { s.personal.seal(sam.id, "x", "medication:${sam.id}:new") }
        // The access history says so.
        val history = client.getAs(token, "/api/security/history").bodyAsText()
        assertTrue(history, history.contains("OWN_KEY_ON"))
        assertEquals(HttpStatusCode.OK, client.getAs(token, "/api/meds").status)
        assertTrue(client.getAs(token, "/api/meds").bodyAsText().contains("Estradiol"))
        assertEquals(1, before.files.size / 2)
        // Written while the key wasn't in hand (a new sign-in's details, the history): sealed to their public key.
        signIn(s, sam, SessionKind.WEB, "Locked one")
        s.access.record(sam.id, AccessKind.OTHER, "Noted while locked")
        assertTrue(s.db.tx { long("SELECT COUNT(*) FROM access_events WHERE user_id = ? AND data LIKE 'p1:%'", sam.id) } >= 1)
        assertTrue(s.db.tx { long("SELECT COUNT(*) FROM sessions WHERE user_id = ? AND meta LIKE 'p1:%'", sam.id) } >= 1)
        assertTrue(client.getAs(token, "/api/security/history").bodyAsText().contains("Noted while locked"))

        // Turning it off: back under the server's key, the same values, the key and its wraps gone.
        val off = client.postAs(token, "/api/keys/off")
        assertEquals(off.bodyAsText(), HttpStatusCode.OK, off.status)
        assertEquals(OwnKeyState.OFF, s.vault.state(sam.id))
        val after = snapshot(s, sam.id, null)
        assertSame(before, after)
        assertTrue(after.prefixes.values.all { it == "v1:" })
        assertTrue(filePrefixes(s, sam.id).none { it })
        assertEquals(0L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE user_id = ?", sam.id) })
        assertEquals(0L, s.db.tx { long("SELECT COUNT(*) FROM user_keys") })
        assertNull(s.vault.cached(sam.id))
    }

    @Test
    fun `stopped half-way it goes on where it was, and nothing is lost`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val token = signIn(s, sam)
        seed(s, sam.id, token)
        val before = snapshot(s, sam.id, null)
        s.keys.migration.batchSize = 2
        s.keys.migration.failAfterBatches = 2
        client.turnOn(token)
        // Stopped as a crash would: turning on, part re-sealed, all of it readable with the key.
        assertEquals(OwnKeyState.TURNING_ON, s.vault.state(sam.id))
        val dek = dekOf(s, sam.id, token)
        val half = snapshot(s, sam.id, dek)
        assertSame(before, half)
        assertTrue(half.prefixes.values.any { it == "u1:" } && half.prefixes.values.any { it == "v1:" })
        val progress = client.getAs(token, "/api/keys").obj()["progress"]!!.jsonObject
        assertTrue(progress["done"]!!.jsonPrimitive.int in 1 until progress["total"]!!.jsonPrimitive.int)
        // A locked sign-in can't read the part still under the server's key either.
        assertThrows(KeyLocked::class.java) {
            val v1 = s.db.blockingTx { one("SELECT id, data FROM entries WHERE user_id = ? AND data LIKE 'v1:%'", sam.id) { it.string("id") to it.string("data") } }!!
            s.personal.open(sam.id, v1.second, "entry:${sam.id}:${v1.first}")
        }
        // Again, as at the next check-in, to the end.
        s.keys.migration.failAfterBatches = null
        s.keys.migrateNow(sam.id)
        assertEquals(OwnKeyState.ON, s.vault.state(sam.id))
        val on = snapshot(s, sam.id, dek)
        assertSame(before, on)
        assertTrue(on.prefixes.values.all { it == "u1:" })

        // And turning off, stopped half-way too.
        s.keys.migration.failAfterBatches = 3
        client.postAs(token, "/api/keys/off")
        assertEquals(OwnKeyState.TURNING_OFF, s.vault.state(sam.id))
        assertSame(before, snapshot(s, sam.id, dek))
        s.keys.migration.failAfterBatches = null
        s.keys.migrateNow(sam.id)
        assertEquals(OwnKeyState.OFF, s.vault.state(sam.id))
        assertSame(before, snapshot(s, sam.id, null))
    }

    // ---- Sign-ins with and without it ----

    @Test
    fun `a new sign-in is locked until a signed-in device approves it`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val phone = signIn(s, sam)
        seed(s, sam.id, phone)
        client.turnOn(phone)
        // A new browser through single sign-on: the key isn't handed to it.
        val laptop = signIn(s, sam, SessionKind.WEB, "Firefox on Linux")
        val meds = client.getAs(laptop, "/api/meds")
        assertEquals(HttpStatusCode.Locked, meds.status)
        assertEquals("locked", meds.obj().str("code"))
        // What isn't sealed works.
        assertEquals(HttpStatusCode.OK, client.getAs(laptop, "/api/day/today").status)
        val feed = client.getAs(laptop, "/api/feed")
        assertEquals(HttpStatusCode.OK, feed.status)
        assertTrue(feed.obj()["locked"]!!.jsonPrimitive.boolean)
        val me = client.getAs(laptop, "/api/me").obj()
        assertTrue(me["locked"]!!.jsonPrimitive.boolean)
        assertEquals("ON", me.str("ownKey"))
        assertEquals(HttpStatusCode.Locked, client.getAs(laptop, "/api/security/history").status)
        assertEquals(HttpStatusCode.Locked, client.getAs(laptop, "/api/export.zip").status)
        // Writing something sealed is refused too, and nothing is overwritten.
        assertEquals(HttpStatusCode.Locked, client.postAs(laptop, "/api/meds", """{"name":"Other"}""").status)

        // The phone sees it waiting, in its status and on Today.
        val status = client.getAs(phone, "/api/keys").obj()
        val waiting = status["devices"]!!.jsonArray.single().jsonObject
        assertEquals("Firefox on Linux", waiting.str("device"))
        assertEquals("203.0.113.7", waiting.str("ip"))
        val now = client.getAs(phone, "/api/feed").obj()["now"]!!.jsonArray.map { it.jsonObject }
        assertTrue(now.any { it.str("id") == "key-request:${waiting.str("id")}" })
        // The laptop can't approve itself.
        assertEquals(HttpStatusCode.Locked, client.postAs(laptop, "/api/keys/devices/${waiting.str("id")}/approve").status)
        val approved = client.postAs(phone, "/api/keys/devices/${waiting.str("id")}/approve")
        assertEquals(approved.bodyAsText(), HttpStatusCode.OK, approved.status)
        assertTrue(client.getAs(laptop, "/api/meds").bodyAsText().contains("Estradiol"))
        assertFalse(client.getAs(laptop, "/api/me").obj()["locked"]!!.jsonPrimitive.boolean)
        assertTrue(client.getAs(phone, "/api/keys").obj()["devices"]!!.jsonArray.isEmpty())
        assertTrue(client.getAs(phone, "/api/security/history").bodyAsText().contains("DEVICE_APPROVED"))

        // "Not me": another waiting sign-in is turned away and signed out.
        val stranger = signIn(s, sam, SessionKind.WEB, "Chrome on Windows")
        assertEquals(HttpStatusCode.Locked, client.getAs(stranger, "/api/meds").status)
        val id = client.getAs(phone, "/api/keys").obj()["devices"]!!.jsonArray.single().jsonObject.str("id")
        assertEquals(HttpStatusCode.OK, client.delete("/api/keys/devices/$id") { bearer(phone) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.getAs(stranger, "/api/meds").status)
    }

    @Test
    fun `a locked sign-in gets everything that isn't sealed, "Locked" for what is, and never an error`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val phone = signIn(s, sam)
        seed(s, sam.id, phone)
        s.profiles.put(sam.id, s.profiles.get(sam.id).copy(modules = Module.entries.toSet()))
        client.turnOn(phone)
        val laptop = signIn(s, sam, SessionKind.WEB, "Firefox on Linux")
        val open = listOf(
            "/api/me", "/api/keys", "/api/security", "/api/profile", "/api/day/today", "/api/feed", "/api/trends", "/api/recent", "/api/devices",
            "/api/fields", "/api/layout", "/api/privacy", "/api/conditions/catalog", "/api/workouts", "/api/sleep", "/api/food/today",
            "/api/reminders/upcoming", "/api/shares", "/api/me/sessions",
        )
        val sealed = listOf("/api/meds", "/api/security/history", "/api/photos", "/api/supplies", "/api/export.zip", "/api/report.pdf", "/api/digest/latest")
        val rest = listOf(
            "/api/alerts", "/api/appointments", "/api/claims", "/api/conditions", "/api/continence", "/api/cycle", "/api/cycle/settings", "/api/drinks",
            "/api/foods", "/api/habits", "/api/hormones", "/api/labs", "/api/mealie", "/api/measurements", "/api/meditations", "/api/mind", "/api/neuro",
            "/api/records", "/api/shopping", "/api/symptoms", "/api/transition", "/api/vitals", "/api/water/today", "/api/webhooks", "/api/series?metric=STEPS",
            "/api/ai/consent", "/api/neuro/energy", "/api/transition/voice", "/api/mind/moods", "/api/cycle/today", "/api/continence/today",
            "/api/hormones/today", "/api/appointments/upcoming", "/api/symptoms/patterns", "/api/photos/albums", "/api/records/items",
        )
        for (path in open) {
            val answer = client.getAs(laptop, path)
            assertEquals("$path: ${answer.bodyAsText().take(200)}", HttpStatusCode.OK, answer.status)
        }
        for (path in sealed) {
            val answer = client.getAs(laptop, path)
            assertEquals("$path: ${answer.bodyAsText().take(200)}", HttpStatusCode.Locked, answer.status)
        }
        for (path in rest) {
            val answer = client.getAs(laptop, path)
            assertTrue("$path: ${answer.status} ${answer.bodyAsText().take(200)}", answer.status.value < 500)
            assertFalse("$path leaked", answer.bodyAsText().contains("Estradiol") || answer.bodyAsText().contains("oat milk") || answer.bodyAsText().contains("Entry 1"))
        }
        // And all of it, unlocked, as usual.
        for (path in open + sealed + rest) {
            val answer = client.getAs(phone, path)
            assertTrue("$path unlocked: ${answer.status} ${answer.bodyAsText().take(200)}", answer.status.value < 500 && answer.status != HttpStatusCode.Locked)
        }
    }

    @Test
    fun `the recovery key unlocks a sign-in, and a wrong one doesn't`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val phone = signIn(s, sam)
        seed(s, sam.id, phone)
        val recovery = client.turnOn(phone)
        val laptop = signIn(s, sam, SessionKind.WEB, "Firefox on Linux")
        assertEquals(HttpStatusCode.Locked, client.getAs(laptop, "/api/meds").status)
        val wrong = RecoveryKey.generate().first
        assertEquals(HttpStatusCode.BadRequest, client.postAs(laptop, "/api/keys/unlock", """{"recoveryKey":"$wrong"}""").status)
        assertEquals(HttpStatusCode.Locked, client.getAs(laptop, "/api/meds").status)
        val unlocked = client.postAs(laptop, "/api/keys/unlock", """{"recoveryKey":"${recovery.lowercase().replace('-', ' ')}"}""")
        assertEquals(unlocked.bodyAsText(), HttpStatusCode.OK, unlocked.status)
        assertTrue(unlocked.obj()["unlocked"]!!.jsonPrimitive.boolean)
        assertTrue(client.getAs(laptop, "/api/meds").bodyAsText().contains("Estradiol"))
        val history = client.getAs(laptop, "/api/security/history").bodyAsText()
        assertTrue(history.contains("RECOVERY_KEY_USED"))
        // A new recovery key: the old one stops working.
        val fresh = client.turnOn(laptop)
        val other = signIn(s, sam, SessionKind.WEB, "Safari on macOS")
        assertEquals(HttpStatusCode.BadRequest, client.postAs(other, "/api/keys/unlock", """{"recoveryKey":"$recovery"}""").status)
        assertEquals(HttpStatusCode.OK, client.postAs(other, "/api/keys/unlock", """{"recoveryKey":"$fresh"}""").status)
    }

    @Test
    fun `a revoked sign-in's wrap goes with it, and the key leaves memory`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val phone = signIn(s, sam)
        client.turnOn(phone)
        val tablet = signIn(s, sam, SessionKind.APP, "Tablet")
        val id = client.getAs(phone, "/api/keys").obj()["devices"]!!.jsonArray.single().jsonObject.str("id")
        client.postAs(phone, "/api/keys/devices/$id/approve")
        assertEquals(1L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE session_id = ?", SessionStore.idOf(tablet)) })
        assertNotNull(s.vault.cached(sam.id))
        assertEquals(HttpStatusCode.OK, client.delete("/api/me/sessions/${SessionStore.idOf(tablet)}") { bearer(phone) }.status)
        assertEquals(0L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE session_id = ?", SessionStore.idOf(tablet)) })
        assertNull(s.vault.cached(sam.id))
        assertEquals(HttpStatusCode.Unauthorized, client.getAs(tablet, "/api/meds").status)
        // Signing out does the same for its own.
        client.post("/api/auth/logout") { bearer(phone) }
        assertEquals(0L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE kind = 'SESSION' AND user_id = ?", sam.id) })
        assertNull(s.vault.cached(sam.id))
        // The recovery wrap stays.
        assertEquals(1L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE kind = 'RECOVERY' AND user_id = ?", sam.id) })
    }

    @Test
    fun `signed in before it was on, a device gets the key the next time it's used while the key is in hand`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val phone = signIn(s, sam)
        val laptop = signIn(s, sam, SessionKind.WEB, "Firefox on Linux")
        seed(s, sam.id, phone)
        client.turnOn(phone)
        assertTrue(client.getAs(laptop, "/api/meds").bodyAsText().contains("Estradiol"))
        assertEquals(1L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE session_id = ?", SessionStore.idOf(laptop)) })
        // Not a new one, though.
        val fresh = signIn(s, sam, SessionKind.WEB, "Chrome on Windows")
        assertEquals(HttpStatusCode.Locked, client.getAs(fresh, "/api/meds").status)
    }

    // ---- Background work ----

    @Test
    fun `background work runs only while a device has checked in lately, and waits otherwise`() {
        var now = 1_800_000_000_000L
        val s = services(clock = { now })
        serverTest(s) {
            val sam = ssoUser(s, "sam")
            val phone = signIn(s, sam)
            seed(s, sam.id, phone)
            client.turnOn(phone)
            assertNotNull(s.vault.cached(sam.id))
            assertEquals(1, s.keys.background(sam.id, "Test") { s.modules.meds.list(sam.id, true).size })
            // A day and a bit with no request: the key has left memory.
            now += 25L * 3_600_000
            s.keys.tick()
            assertNull(s.vault.cached(sam.id))
            assertNull(s.keys.background(sam.id, "Test") { s.modules.meds.list(sam.id, true).size })
            // The scheduler's round for them waits too, without failing anyone else's.
            s.platform.scheduler.tick(now)
            val waiting = client.getAs(phone, "/api/keys")
            // That request was a check-in: the key is back, and what waited ran (or can now).
            assertNotNull(s.vault.cached(sam.id))
            assertTrue(waiting.obj()["waiting"]!!.jsonArray.map { it.jsonPrimitive.content }.containsAll(listOf("Test", "Reminders and the weekly digest")))
            assertEquals(1, s.keys.background(sam.id, "Test") { s.modules.meds.list(sam.id, true).size })
            s.platform.scheduler.tick(now)
            val after = client.getAs(phone, "/api/keys").obj()["waiting"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertFalse(after.contains("Test"))
            assertFalse(after.contains("Reminders and the weekly digest"))
            // Never with the server's key instead: without the key in hand nothing opens.
            now += 25L * 3_600_000
            s.keys.tick()
            assertThrows(KeyLocked::class.java) { runBlocking { s.modules.meds.list(sam.id, true) } }
        }
    }

    // ---- Shares ----

    @Test
    fun `a viewer sees the owner's sealed parts only with a key of their own`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val alex = ssoUser(s, "alex")
        val jo = ssoUser(s, "jo")
        val samPhone = signIn(s, sam)
        val alexPhone = signIn(s, alex)
        val joPhone = signIn(s, jo)
        seed(s, sam.id, samPhone)
        client.turnOn(samPhone)
        client.turnOn(joPhone)
        // Alex has no key: the share says so, and the sealed parts say "Locked" to Alex.
        val toAlex = client.postAs(samPhone, "/api/shares", """{"username":"alex","modules":["MEDICATIONS","ACTIVITY"]}""").obj()
        assertFalse(toAlex["sealedShared"]!!.jsonPrimitive.boolean)
        assertTrue(toAlex["ownerKey"]!!.jsonPrimitive.boolean)
        assertNotNull(toAlex["keyNote"])
        val locked = client.getAs(alexPhone, "/api/meds", view = sam.id)
        assertEquals(HttpStatusCode.Locked, locked.status)
        assertEquals("locked_share", locked.obj().str("code"))
        assertEquals(HttpStatusCode.OK, client.getAs(alexPhone, "/api/day/today", view = sam.id).status)
        // Jo has a key: Sam's is sealed to it, and Jo sees the medications.
        val toJo = client.postAs(samPhone, "/api/shares", """{"username":"jo","modules":["MEDICATIONS"]}""").obj()
        assertTrue(toJo["sealedShared"]!!.jsonPrimitive.boolean)
        assertTrue(toJo["viewerKey"]!!.jsonPrimitive.boolean)
        assertTrue(client.getAs(joPhone, "/api/meds", view = sam.id).bodyAsText().contains("Estradiol"))
        // Stopping the share takes its wrap with it.
        assertEquals(1L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE share_id = ?", toJo.str("id")) })
        client.delete("/api/shares/${toJo.str("id")}") { bearer(samPhone) }
        assertEquals(0L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE share_id = ?", toJo.str("id")) })
        assertEquals(HttpStatusCode.Forbidden, client.getAs(joPhone, "/api/meds", view = sam.id).status)

        // Alex turns a key on: at Sam's next check-in, Sam's key is sealed to it.
        client.turnOn(alexPhone)
        s.vault.forget(sam.id)
        client.getAs(samPhone, "/api/me")
        assertTrue(client.getAs(alexPhone, "/api/meds", view = sam.id).bodyAsText().contains("Estradiol"))
    }

    @Test
    fun `an owner without their own key shares as before, whatever the viewer has`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val jo = ssoUser(s, "jo")
        val samPhone = signIn(s, sam)
        val joPhone = signIn(s, jo)
        seed(s, sam.id, samPhone)
        client.turnOn(joPhone)
        val share = client.postAs(samPhone, "/api/shares", """{"username":"jo","modules":["MEDICATIONS"]}""").obj()
        assertTrue(share["sealedShared"]!!.jsonPrimitive.boolean)
        assertTrue(client.getAs(joPhone, "/api/meds", view = sam.id).bodyAsText().contains("Estradiol"))
    }

    // ---- Connector links and keys ----

    @Test
    fun `a connector link made with the key in hand gets it, and one without is locked`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val phone = signIn(s, sam)
        seed(s, sam.id, phone)
        val before = s.sessions.create(sam.id, SessionKind.MCP, "Old link", setOf(Module.MEDICATIONS))
        client.turnOn(phone)
        val made = client.postAs(phone, "/api/me/connectors", """{"modules":["MEDICATIONS"]}""").obj()
        val link = made.str("token")
        assertEquals(1L, s.db.tx { long("SELECT COUNT(*) FROM key_wraps WHERE session_id = ?", SessionStore.idOf(link)) })
        assertTrue(client.getAs(phone, "/api/security/history").bodyAsText().contains("KEY_WRAPPED"))
        suspend fun call(token: String): String = client.post("/mcp/$token") {
            json("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"medications","arguments":{}}}""")
        }.bodyAsText()
        assertTrue(call(link).contains("Estradiol"))
        // The link from before: carried over (the key's in memory now).
        assertTrue(call(before).contains("Estradiol"))
        // A link nobody gave the key: locked, and waiting to be approved.
        val stray = s.sessions.create(sam.id, SessionKind.MCP, "Stray", setOf(Module.MEDICATIONS))
        val answer = call(stray)
        assertFalse(answer.contains("Estradiol"))
        assertTrue(answer, answer.contains("Locked"))
        val waiting = client.getAs(phone, "/api/keys").obj()["devices"]!!.jsonArray.map { it.jsonObject.str("device") }
        assertTrue(waiting.contains("Stray"))
    }

    @Test
    fun `the app approved from an unlocked browser gets the key`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val browser = signIn(s, sam, SessionKind.WEB, "Firefox on Linux")
        seed(s, sam.id, browser)
        client.turnOn(browser)
        val verifier = Random.token(32)
        val challenge = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val code = client.postAs(browser, "/api/auth/app/code", """{"challenge":"$challenge"}""")
        // Bearer sign-ins can't hand the app a code: only a browser's cookie can.
        if (code.status == HttpStatusCode.Forbidden) {
            val ring = KeyRing().also { it.put(sam.id, dekOf(s, sam.id, browser)) }
            val handed = withContext(Keys.element(ring)) { s.pending.issueAppCode(sam.id, challenge).also { s.keys.holdForAppCode(it, sam.id) } }
            ring.wipe()
            val app = client.post("/api/auth/app/token") { json("""{"code":"$handed","verifier":"$verifier","deviceName":"Pixel"}""") }.obj().str("token")
            assertTrue(client.getAs(app, "/api/meds").bodyAsText().contains("Estradiol"))
        } else {
            val app = client.post("/api/auth/app/token") { json("""{"code":"${code.obj().str("code")}","verifier":"$verifier","deviceName":"Pixel"}""") }.obj().str("token")
            assertTrue(client.getAs(app, "/api/meds").bodyAsText().contains("Estradiol"))
        }
    }

    // ---- Admins ----

    @Test
    fun `an admin sees only that it's on, and can't read any of it`() = serverTest(services()) { s ->
        val sam = ssoUser(s, "sam")
        val phone = signIn(s, sam)
        seed(s, sam.id, phone)
        client.turnOn(phone)
        val admin = adminBrowser()
        val people = admin.get("/api/admin/users").bodyAsText()
        assertTrue(people, Regex("\"username\":\"sam\"[^}]*\"ownKey\":true").containsMatchIn(people))
        // No route reads someone else's data, and viewing without a share is refused.
        assertEquals(HttpStatusCode.Forbidden, admin.get("/api/meds") { header("X-SAMH-View", sam.id) }.status)
        // An admin's own request has only their own keys: Sam's sealed data stays shut.
        val adminToken = signIn(s, s.users.breakGlass()!!, SessionKind.WEB)
        assertFalse(client.getAs(adminToken, "/api/meds").bodyAsText().contains("Estradiol"))
        // Even with the database and the server's key: every value of Sam's is under Sam's key.
        val rows = s.db.tx { query("SELECT id, data FROM entries WHERE user_id = ?", sam.id) { it.string("id") to it.string("data") } }
        rows.forEach { (id, data) ->
            assertTrue(data.startsWith("u1:"))
            assertThrows(Exception::class.java) { s.box.open(data, "entry:${sam.id}:$id") }
            assertThrows(KeyLocked::class.java) { s.personal.open(sam.id, data, "entry:${sam.id}:$id") }
        }
        assertFalse(s.users.byId(sam.id)!!.hasPassword)
    }

    // ---- Backups ----

    @Test
    fun `a backup keeps it as it is, and restored it opens with the sign-ins and the recovery key`() {
        val dir = Files.createTempDirectory("samh-own-key").toFile()
        val config = ServerConfig(dataDir = dir, adminPassword = "break-glass-pw", outboundLoopback = true)
        var phone = ""
        var recovery = ""
        var samId = ""
        var before: Snapshot? = null
        val zip = File(Files.createTempDirectory("samh-own-key-zip").toFile(), "backup.zip")
        Services.open(config, serving = true).use { s ->
            cheap(s)
            serverTest(s) {
                val sam = ssoUser(s, "sam")
                samId = sam.id
                phone = signIn(s, sam)
                seed(s, sam.id, phone)
                before = snapshot(s, sam.id, null)
                recovery = client.turnOn(phone)
                val prepared = s.backups.prepare("test")
                try {
                    zip.outputStream().use { prepared.writeTo(it) }
                } finally {
                    prepared.delete()
                }
            }
        }
        // Restored into a folder with only the server's key.
        val restoreDir = Files.createTempDirectory("samh-own-key-restore").toFile()
        File(dir, "secret.key").copyTo(File(restoreDir, "secret.key"))
        val restoreConfig = config.copy(dataDir = restoreDir)
        com.health.server.db.Backups.restore(restoreConfig, zip)
        Services.open(restoreConfig, serving = true).use { s ->
            cheap(s)
            assertEquals(OwnKeyState.ON, s.vault.state(samId))
            serverTest(s) {
                // The phone's sign-in still opens it.
                assertTrue(client.getAs(phone, "/api/meds").bodyAsText().contains("Estradiol"))
                assertSame(before!!, snapshot(s, samId, dekOf(s, samId, phone)))
                // So does the recovery key, on a new sign-in.
                val laptop = signIn(s, s.users.byId(samId)!!, SessionKind.WEB, "Firefox on Linux")
                assertEquals(HttpStatusCode.Locked, client.getAs(laptop, "/api/meds").status)
                assertEquals(HttpStatusCode.OK, client.postAs(laptop, "/api/keys/unlock", """{"recoveryKey":"$recovery"}""").status)
                assertTrue(client.getAs(laptop, "/api/meds").bodyAsText().contains("Estradiol"))
            }
        }
    }
}
