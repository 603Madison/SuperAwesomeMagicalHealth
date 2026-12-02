package com.health.server

import com.health.api.CheckIn
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.HaPairRequest
import com.health.api.HaRole
import com.health.api.HaSettingsChange
import com.health.api.HaState
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Photo
import com.health.api.Profile
import com.health.api.Role
import com.health.api.Sample
import com.health.api.SessionKind
import com.health.server.auth.SessionStore
import com.health.server.db.Database
import com.health.server.db.Schema
import com.health.server.ha.HaService
import com.health.server.ha.PeerCrypto
import com.health.server.ha.PeerResponse
import com.health.server.ha.PeerTransport
import com.health.server.ha.ReplTables
import com.health.server.keys.KeyCrypto
import com.health.server.keys.KeyRing
import com.health.server.keys.Keys
import com.health.server.keys.RecoveryKey
import com.health.server.util.Passwords
import com.health.server.util.Random
import com.health.server.util.SecretBox
import com.health.server.util.hex
import com.health.server.util.sha256
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO

/**
 * High availability (ha/): two servers in this process, each on its own port on this machine,
 * paired over loopback; the network between them is cut by hand, and the clock (shared, as two
 * servers on NTP would be) is moved on by hand.
 */
class HaTest {
    /** Both servers' clock: the real one, moved on by [offset]. */
    private class Clock {
        @Volatile var offset = 0L
        fun now() = System.currentTimeMillis() + offset
    }

    /** The network to the other server, which a test can cut. */
    private class Cuttable(private val inner: PeerTransport) : PeerTransport {
        @Volatile var down = false
        override suspend fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Long): PeerResponse {
            if (down) throw IOException("The network is down")
            return inner.send(method, url, headers, body, timeoutMs)
        }
    }

    private inner class Node(key: ByteArray) : AutoCloseable {
        val dir: File = Files.createTempDirectory("samh-ha").toFile()
        val services: Services
        val engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
        val url: String
        val net: Cuttable

        init {
            val config = ServerConfig(dataDir = dir, adminPassword = "break-glass-pw", outboundLoopback = true, allowHttp = true)
            val db = Database.inMemory()
            Schema.migrate(db)
            services = Services(config, db, SecretBox(key), passwords = Passwords(iterations = 1_000), clock = clock::now)
            runBlocking {
                services.settings.update { it.copy(webhooksPrivateNetworks = true) }
                services.bootstrap()
            }
            services.keys.argon2 = KeyCrypto.Argon2(memoryKiB = 256, iterations = 1, parallelism = 1)
            services.keys.inBackground = false
            services.platform.scheduler.webhooksInBackground = false
            engine = embeddedServer(Netty, port = 0, host = "127.0.0.1") { module(services) }.start(wait = false)
            url = "http://127.0.0.1:" + runBlocking { engine.engine.resolvedConnectors().first().port }
            net = Cuttable(services.ha.transport)
            services.ha.transport = net
            services.ha.pollWaitMs = 0
            services.ha.chunkBytes = 64 * 1024
        }

        val ha get() = services.ha

        /** Runs the background round until it settles (a standby: copied and caught up). */
        fun settle(rounds: Int = 50) = runBlocking {
            repeat(rounds) {
                ha.step()
                if (ha.role != HaRole.STANDBY || (ha.local.synced && !ha.local.needsCopy && ha.local.divergedAfter == null && ha.status().lagChanges == 0L)) return@runBlocking
            }
        }

        override fun close() {
            engine.stop(100, 1_000)
            services.close()
            dir.deleteRecursively()
        }
    }

    private val clock = Clock()
    private val key = Random.bytes(32)
    private val nodes = mutableListOf<Node>()
    private val http = OkHttpClient()

    private fun node(key: ByteArray = this.key) = Node(key).also { nodes += it }

    @After
    fun tearDown() {
        nodes.forEach { runCatching { it.close() } }
    }

    private fun pair(main: Node, standby: Node) = runBlocking {
        val code = main.ha.pairingCode("admin", main.url)
        standby.ha.pairAsStandby("admin", HaPairRequest(main.url, code.code, standby.url, confirm = true), standby.url)
        assertEquals(HaRole.MAIN, main.ha.role)
        assertEquals(HaRole.STANDBY, standby.ha.role)
        standby.settle()
        assertTrue(standby.ha.local.synced)
    }

    /** Each replicated table's rows, hashed: two servers in step have the same. */
    private fun fingerprint(s: Services): Map<String, String> = s.db.blockingTx {
        ReplTables.read(this).associate { t ->
            val where = t.filter(null)?.let { " WHERE $it" } ?: ""
            val rows = query("SELECT ${ReplTables.rowJson(ReplTables.q(t.name), t)} AS r FROM ${ReplTables.q(t.name)}$where ORDER BY ${t.pk.joinToString { ReplTables.q(it) }}") { it.string("r") }
            t.name to sha256(rows.joinToString("\n")).hex()
        }
    }

    private fun assertSame(a: Node, b: Node) {
        val fa = fingerprint(a.services)
        val fb = fingerprint(b.services)
        val differ = fa.keys.filter { fa[it] != fb[it] }
        assertTrue("Tables that differ: $differ", differ.isEmpty())
    }

    private fun count(s: Services, table: String) = s.db.blockingTx { long("SELECT COUNT(*) FROM $table") }

    private val ring = DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:01", "Ring")

    private fun Services.ingestSome(userId: String, from: Long, n: Int = 50) = runBlocking {
        ingest.ingest(userId, IngestBatch(ring, (0 until n).map { Sample(Metric.HEART_RATE, from + it * 60_000L, value = 60.0 + it % 20) }))
    }

    private fun jpeg(): ByteArray {
        val image = java.awt.image.BufferedImage(64, 48, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 64) for (y in 0 until 48) image.setRGB(x, y, (x * 4 shl 16) or (y * 5 shl 8))
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    private fun get(base: String, path: String, token: String? = null, term: Long? = null) = http.newCall(
        Request.Builder().url(base + path).apply {
            token?.let { header("Authorization", "Bearer $it") }
            term?.let { header("X-SAMH-Term", it.toString()) }
        }.build(),
    ).execute()

    private fun post(base: String, path: String, body: String, token: String? = null) = http.newCall(
        Request.Builder().url(base + path).post(body.toRequestBody("application/json".toMediaType())).apply {
            token?.let { header("Authorization", "Bearer $it") }
        }.build(),
    ).execute()

    private fun admin(s: Services) = runBlocking { s.users.byUsername("admin")!! }

    private fun put(base: String, path: String, body: String, token: String? = null) = http.newCall(
        Request.Builder().url(base + path).put(body.toRequestBody("application/json".toMediaType())).apply {
            token?.let { header("Authorization", "Bearer $it") }
        }.build(),
    ).execute()

    // ---- Pairing ----

    @Test
    fun `pairing needs the same key, the right code, and a confirmation`() = runBlocking {
        val main = node()
        val other = node(Random.bytes(32))
        val code = main.ha.pairingCode("admin", main.url)
        // Not confirmed: nothing happens.
        val unconfirmed = runCatching { other.ha.pairAsStandby("admin", HaPairRequest(main.url, code.code, other.url), other.url) }.exceptionOrNull() as ApiError
        assertEquals(400, unconfirmed.status.value)
        // A different secret.key: refused, with the steps, before anything is sent but the hello.
        val mismatch = runCatching { other.ha.pairAsStandby("admin", HaPairRequest(main.url, code.code, other.url, confirm = true), other.url) }.exceptionOrNull() as ApiError
        assertEquals("key_mismatch", mismatch.code)
        assertTrue(mismatch.message!!.contains("secret.key"))
        assertEquals(HaRole.ALONE, other.ha.role)
        assertEquals(HaRole.ALONE, main.ha.role)
        // The same key, a wrong code: refused; the right one works once.
        val standby = node()
        val wrong = runCatching { standby.ha.pairAsStandby("admin", HaPairRequest(main.url, "AAAAA-BBBBB", standby.url, confirm = true), standby.url) }.exceptionOrNull() as ApiError
        assertEquals("bad_code", wrong.code)
        standby.ha.pairAsStandby("admin", HaPairRequest(main.url, code.code.lowercase(), standby.url, confirm = true), standby.url)
        assertEquals(HaRole.STANDBY, standby.ha.role)
        assertEquals(HaRole.MAIN, main.ha.role)
        assertEquals(1L, main.ha.term)
        // The key itself never went over: only its id, which both show.
        assertEquals(main.ha.status().keyId, standby.ha.status().keyId)
        // Used once.
        val third = node()
        val again = runCatching { third.ha.pairAsStandby("admin", HaPairRequest(main.url, code.code, third.url, confirm = true), third.url) }.exceptionOrNull() as ApiError
        assertEquals("no_code", again.code)
        // Plain http is refused unless SAMH_ALLOW_HTTP (development) is on.
        val strict = Services(ServerConfig(dataDir = Files.createTempDirectory("samh-ha").toFile()), Database.inMemory().also(Schema::migrate), SecretBox(key), passwords = Passwords(1_000))
        val http = runCatching { strict.ha.pairAsStandby("admin", HaPairRequest("http://192.0.2.1", "x", "https://b.example", confirm = true), "") }.exceptionOrNull() as ApiError
        assertTrue(http.message!!.contains("https"))
        strict.close()
    }

    // ---- Copying ----

    @Test
    fun `a new standby gets a whole copy, then every change, sessions, wraps, sealed rows and photos included`() {
        val main = node()
        val standby = node()
        val s = main.services
        val user = runBlocking { s.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        val now = clock.now()
        runBlocking {
            s.profiles.put(user.id, Profile(timezone = "America/New_York"))
            s.checkIns.put(user.id, java.time.LocalDate.of(2026, 11, 30), CheckIn(date = "2026-11-30", mood = 4))
            s.userSettings.put(user.id, "test.secret", "sealed before pairing", String.serializer())
            s.photos.upload(user.id, jpeg(), Photo(album = "Progress", at = now - 3_600_000))
        }
        s.ingestSome(user.id, now - 10 * 3_600_000L)
        val token = runBlocking { s.sessions.create(user.id, SessionKind.APP, "Phone") }
        pair(main, standby)
        assertSame(main, standby)
        assertTrue(count(standby.services, "samples") >= 50)
        // Sealed rows are copied sealed, and open on the standby with the same key.
        assertEquals("sealed before pairing", runBlocking { standby.services.userSettings.get(user.id, "test.secret", String.serializer()) })
        // The photo's files came across as they are.
        val photoDir = File(main.dir, "photos").walkTopDown().filter { it.isFile }.toList()
        assertEquals(2, photoDir.size)
        photoDir.forEach { f -> assertArrayEquals(f.readBytes(), File(standby.dir, f.relativeTo(main.dir).path).readBytes()) }
        // The same sign-in works on the standby (for reading).
        assertEquals(200, get(standby.url, "/api/me", token).code)

        // Then each change, as it's made.
        runBlocking {
            s.profiles.put(user.id, Profile(timezone = "Europe/London"))
            s.checkIns.put(user.id, java.time.LocalDate.of(2026, 12, 1), CheckIn(date = "2026-12-01", mood = 2))
            s.userSettings.put(user.id, "test.secret", "changed after", String.serializer())
            s.photos.upload(user.id, jpeg(), Photo(album = "Progress", at = now - 60_000))
            s.sessions.create(user.id, SessionKind.WEB, "Browser")
            s.sessions.revokeToken(token)
        }
        s.ingestSome(user.id, now - 3 * 3_600_000L, n = 30)
        val other = runBlocking { s.users.create("alex", "Alex", Role.USER, "another-password-2") }
        standby.settle()
        assertSame(main, standby)
        // What it keeps in memory was refreshed: the profile, the sealed setting.
        assertEquals("Europe/London", runBlocking { standby.services.profiles.get(user.id).timezone })
        assertEquals("changed after", runBlocking { standby.services.userSettings.get(user.id, "test.secret", String.serializer()) })
        assertEquals(4, File(standby.dir, "photos").walkTopDown().count { it.isFile })
        assertEquals(401, get(standby.url, "/api/me", token).code)

        // A photo deleted, and an account deleted (its folder of photos with it).
        runBlocking {
            val photo = s.photos.list(user.id).first()
            s.photos.delete(user.id, photo.id!!)
            s.users.delete(other.id)
        }
        standby.settle()
        assertSame(main, standby)
        assertEquals(2, File(standby.dir, "photos").walkTopDown().count { it.isFile })
        // The status says so.
        val status = runBlocking { standby.ha.status() }
        assertEquals(HaState.IN_SYNC, status.state)
        assertEquals(0L, status.lagChanges)
    }

    @Test
    fun `passkeys are copied, and their counters as they go up`() {
        val main = node()
        val standby = node()
        val s = main.services
        val user = runBlocking { s.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        fun add(id: String) = runBlocking {
            s.db.tx {
                update(
                    "INSERT INTO passkeys (id, user_id, credential_id, user_handle, rp_id, public_key, name, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    id, user.id, "cred-$id", "handle", "health.example.com", "a2V5", "Phone $id", clock.now(),
                )
            }
        }
        add("one")
        pair(main, standby)
        assertEquals(1L, count(standby.services, "passkeys"))
        add("two")
        runBlocking { s.db.tx { update("UPDATE passkeys SET sign_count = 7, last_used_at = ? WHERE id = 'one'", clock.now()) } }
        standby.settle()
        assertSame(main, standby)
        assertEquals(7L, standby.services.db.blockingTx { long("SELECT sign_count FROM passkeys WHERE id = 'one'") })
        runBlocking { s.users.delete(user.id) }
        standby.settle()
        assertEquals(0L, count(standby.services, "passkeys"))
    }

    // ---- A standby refuses changes ----

    @Test
    fun `a standby answers reads and refuses changes with where the main is`() {
        val main = node()
        val standby = node()
        val user = runBlocking { main.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        val token = runBlocking { main.services.sessions.create(user.id, SessionKind.APP, "Phone") }
        pair(main, standby)
        val read = get(standby.url, "/api/me", token)
        assertEquals(200, read.code)
        assertEquals("STANDBY", read.header("X-SAMH-Role"))
        assertEquals("1", read.header("X-SAMH-Term"))
        val write = put(standby.url, "/api/checkins/2026-12-01", """{"date":"2026-12-01","mood":3}""", token)
        assertEquals(409, write.code)
        val body = Json.parseToJsonElement(write.body!!.string()).jsonObject
        assertEquals("standby", body["code"]!!.jsonPrimitive.content)
        assertEquals(main.url, body["main"]!!.jsonPrimitive.content)
        // The apps find both servers.
        val info = Json.parseToJsonElement(get(standby.url, "/api/ha").body!!.string()).jsonObject
        assertEquals("STANDBY", info["role"]!!.jsonPrimitive.content)
        assertEquals(listOf(standby.url, main.url), info["servers"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(main.url, info["main"]!!.jsonPrimitive.content)
        // The main takes it.
        assertEquals("MAIN", get(main.url, "/api/me", token).header("X-SAMH-Role"))
    }

    // ---- Failover ----

    @Test
    fun `the standby takes over after the wait, and the old main steps down when it's back`() {
        val main = node()
        val standby = node()
        val user = runBlocking { main.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        val token = runBlocking { main.services.sessions.create(user.id, SessionKind.APP, "Phone") }
        main.services.ingestSome(user.id, clock.now() - 5 * 3_600_000L)
        pair(main, standby)
        // The main goes quiet: nothing happens before the wait.
        main.net.down = true
        standby.net.down = true
        clock.offset += 9 * 60_000L
        standby.settle(1)
        assertEquals(HaRole.STANDBY, standby.ha.role)
        assertEquals(HaState.MAIN_AWAY, runBlocking { standby.ha.status() }.state)
        clock.offset += 2 * 60_000L
        standby.settle(1)
        assertEquals(HaRole.MAIN, standby.ha.role)
        assertEquals(2L, standby.ha.term)
        assertTrue(runBlocking { standby.ha.status() }.events.any { it.kind == com.health.api.HaEventKind.FAILOVER })
        // The phone's sign-in goes on, and changes are taken there now.
        val write = put(standby.url, "/api/checkins/2026-12-01", """{"date":"2026-12-01","mood":3}""", token)
        assertTrue(write.body!!.string(), write.code in 200..299)
        standby.services.ingestSome(user.id, clock.now() - 60 * 60_000L, n = 10)
        // The old main, still thinking it's the main, hears of the new term from a phone, but can't check yet: nothing changes.
        assertEquals(200, get(main.url, "/api/ha", term = 2).code)
        assertEquals(HaRole.MAIN, main.ha.role)
        // Back on the network: its heartbeat finds the newer main, and it steps down.
        main.net.down = false
        standby.net.down = false
        runBlocking { main.ha.heartbeat() }
        assertEquals(HaRole.STANDBY, main.ha.role)
        assertEquals(2L, main.ha.term)
        // It took nothing meanwhile, so it simply catches up (no fresh copy).
        assertNull(main.ha.local.divergedAfter)
        assertFalse(main.ha.local.needsCopy)
        main.settle()
        assertSame(main, standby)
        // And refuses changes now, pointing at the new main.
        val refused = put(main.url, "/api/checkins/2026-12-02", """{"date":"2026-12-02","mood":3}""", token)
        assertEquals(409, refused.code)
        assertTrue(refused.body!!.string().contains(standby.url))
    }

    @Test
    fun `an old main hears of the new one from a phone`() {
        val main = node()
        val standby = node()
        val user = runBlocking { main.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        val token = runBlocking { main.services.sessions.create(user.id, SessionKind.APP, "Phone") }
        pair(main, standby)
        main.net.down = true
        standby.net.down = true
        clock.offset += 11 * 60_000L
        standby.settle(1)
        assertEquals(HaRole.MAIN, standby.ha.role)
        main.net.down = false
        standby.net.down = false
        // A write that a phone that saw term 2 sends to the old main: checked with the other server, refused, and the old main steps down.
        val response = http.newCall(
            Request.Builder().url(main.url + "/api/checkins/2026-12-01").put("""{"date":"2026-12-01","mood":3}""".toRequestBody("application/json".toMediaType()))
                .header("Authorization", "Bearer $token").header("X-SAMH-Term", "2").build(),
        ).execute()
        assertEquals(409, response.code)
        assertEquals(HaRole.STANDBY, main.ha.role)
    }

    // ---- A partition with changes on both sides ----

    @Test
    fun `changes on both sides of a partition are merged, conflicts last writer wins and reported`() {
        val main = node()
        val standby = node()
        val m = main.services
        val user = runBlocking { m.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        val day1 = java.time.LocalDate.of(2026, 11, 28)
        val day2 = java.time.LocalDate.of(2026, 11, 29)
        runBlocking {
            m.profiles.put(user.id, Profile(timezone = "America/New_York"))
            m.checkIns.put(user.id, day1, CheckIn(date = day1.toString(), mood = 1))
            m.checkIns.put(user.id, day2, CheckIn(date = day2.toString(), mood = 1))
        }
        pair(main, standby)
        // Cut off. The old main goes on taking changes.
        main.net.down = true
        standby.net.down = true
        val start = clock.now()
        m.ingestSome(user.id, start - 2 * 3_600_000L, n = 20)
        val oldMainToken = runBlocking { m.sessions.create(user.id, SessionKind.APP, "Phone during the cut") }
        runBlocking { m.profiles.put(user.id, Profile(timezone = "Asia/Tokyo")) }
        Thread.sleep(5)
        // The standby takes over and takes changes too.
        clock.offset += 11 * 60_000L
        standby.settle(1)
        assertEquals(HaRole.MAIN, standby.ha.role)
        val n = standby.services
        // The profile: changed later on the new main (it wins). day1: changed later on the old main (it wins).
        runBlocking { n.profiles.put(user.id, Profile(timezone = "Europe/Paris")) }
        runBlocking { n.checkIns.put(user.id, day1, CheckIn(date = day1.toString(), mood = 2)) }
        Thread.sleep(5)
        runBlocking { m.checkIns.put(user.id, day1, CheckIn(date = day1.toString(), mood = 5)) }
        // day2: deleted on the old main only.
        m.db.blockingTx { update("DELETE FROM checkins WHERE user_id = ? AND date = ?", user.id, day2.toString()) }
        n.ingestSome(user.id, start - 30 * 60_000L, n = 5)
        // Back together.
        main.net.down = false
        standby.net.down = false
        runBlocking { main.ha.heartbeat() }
        assertEquals(HaRole.STANDBY, main.ha.role)
        assertNotNull(main.ha.local.divergedAfter)
        main.settle()
        val report = runBlocking { n.ha.status() }.reports.first()
        // Both changed the profile, day1's check-in, and the ring (each registered it, under its own id, at its first sync).
        assertEquals(setOf("profiles", "checkins", "devices"), report.items.map { it.table }.toSet())
        assertEquals(3, report.conflicts)
        // The old main's 20 readings and its sign-in went in; its readings now point at this server's ring.
        assertEquals(21, report.inserted)
        assertEquals(1, report.deleted)
        assertEquals(0, report.skipped)
        assertEquals(1L, n.db.blockingTx { long("SELECT COUNT(*) FROM devices WHERE user_id = ?", user.id) })
        val profileConflict = report.items.first { it.table == "profiles" }
        assertEquals("ours", profileConflict.kept)
        assertEquals("theirs", report.items.first { it.table == "checkins" }.kept)
        // No personal data in the report: tables and times only.
        assertFalse(Json.encodeToString(com.health.api.HaReconcileReport.serializer(), report).contains(user.id))
        assertEquals("Europe/Paris", runBlocking { n.profiles.get(user.id).timezone })
        assertEquals(5, runBlocking { n.checkIns.get(user.id, day1).mood })
        assertEquals(0L, n.db.blockingTx { long("SELECT COUNT(*) FROM checkins WHERE user_id = ? AND date = ?", user.id, day2.toString()) })
        // The readings both took are all there; the sign-in made on the old main works on the new one.
        assertEquals(20L + 5L + 50L * 0, n.db.blockingTx { long("SELECT COUNT(*) FROM samples WHERE user_id = ?", user.id) })
        assertEquals(200, get(standby.url, "/api/me", oldMainToken).code)
        // The old main took a fresh copy (and copies on from it): the two are the same again.
        main.settle()
        assertSame(main, standby)
    }

    // ---- By hand ----

    @Test
    fun `promote and make this the standby, by hand, either way`() {
        val main = node()
        val standby = node()
        val user = runBlocking { main.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        pair(main, standby)
        main.services.ingestSome(user.id, clock.now() - 3_600_000L, n = 10)
        // Promote on the standby: the main hands over (it copies the last changes first), nothing to merge or copy again.
        runBlocking { standby.ha.promote("admin", force = false) }
        assertEquals(HaRole.MAIN, standby.ha.role)
        assertEquals(HaRole.STANDBY, main.ha.role)
        assertEquals(2L, main.ha.term)
        assertNull(main.ha.local.divergedAfter)
        assertFalse(main.ha.local.needsCopy)
        assertEquals(10L, count(standby.services, "samples"))
        standby.services.ingestSome(user.id, clock.now() - 2 * 3_600_000L, n = 7)
        main.settle()
        assertSame(main, standby)
        // And back, from the main's side: "Make this the standby".
        runBlocking { standby.ha.makeStandby("admin") }
        assertEquals(HaRole.STANDBY, standby.ha.role)
        assertEquals(HaRole.MAIN, main.ha.role)
        assertEquals(3L, main.ha.term)
        main.services.ingestSome(user.id, clock.now() - 4 * 3_600_000L, n = 3)
        standby.settle()
        assertSame(main, standby)
        // Promoting without the main needs force.
        standby.net.down = true
        val refused = runCatching { runBlocking { standby.ha.promote("admin", force = false) } }.exceptionOrNull() as ApiError
        assertEquals("main_unreachable", refused.code)
        runBlocking { standby.ha.promote("admin", force = true) }
        assertEquals(HaRole.MAIN, standby.ha.role)
    }

    @Test
    fun `unpairing leaves two servers on their own, each with everything`() {
        val main = node()
        val standby = node()
        pair(main, standby)
        runBlocking { main.ha.unpair("admin") }
        assertEquals(HaRole.ALONE, main.ha.role)
        assertEquals(HaRole.ALONE, standby.ha.role)
        assertEquals(0, main.services.db.blockingTx { ReplTables.installed(this) })
        assertEquals(0L, count(main.services, "repl_log"))
        // Each takes changes now, and logs nothing.
        val user = runBlocking { standby.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        val token = runBlocking { standby.services.sessions.create(user.id, SessionKind.APP, "Phone") }
        assertTrue(put(standby.url, "/api/checkins/2026-12-01", """{"date":"2026-12-01","mood":3}""", token).code in 200..299)
        assertEquals(0L, count(standby.services, "repl_log"))
        assertNull(get(standby.url, "/api/me", token).header("X-SAMH-Role"))
    }

    @Test
    fun `a main's backup carries no pairing`() {
        val main = node()
        val standby = node()
        pair(main, standby)
        main.services.ingestSome(admin(main.services).id, clock.now() - 3_600_000L, n = 3)
        assertTrue(count(main.services, "repl_log") > 0)
        val prepared = runBlocking { main.services.backups.prepare("test") }
        try {
            com.health.server.db.DatabaseCipher.connectChecked(prepared.file.path, main.services.box.derive(com.health.server.db.ServerKeys.DATABASE_KEY_PURPOSE)).use { c ->
                c.createStatement().use { s ->
                    for (table in listOf("repl_log", "repl_state")) assertFalse(s.executeQuery("SELECT 1 FROM $table").use { it.next() })
                    assertFalse(s.executeQuery("SELECT 1 FROM sqlite_master WHERE type = 'trigger'").use { it.next() })
                    assertTrue(s.executeQuery("SELECT 1 FROM samples").use { it.next() })
                }
            }
        } finally {
            prepared.delete()
        }
    }

    // ---- Versions ----

    @Test
    fun `with different versions copying waits, and goes on once they match`() {
        val main = node()
        val standby = node()
        val user = runBlocking { main.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        pair(main, standby)
        standby.ha.schemaVersion = Schema.version + 1
        main.services.ingestSome(user.id, clock.now() - 3_600_000L, n = 5)
        standby.settle(2)
        assertEquals(0L, count(standby.services, "samples"))
        val status = runBlocking { standby.ha.status() }
        assertEquals(HaState.VERSION_MISMATCH, status.state)
        assertTrue(status.problem!!.contains("Update both"))
        // It still hears from the main, so it doesn't take over.
        clock.offset += 11 * 60_000L
        standby.settle(2)
        assertEquals(HaRole.STANDBY, standby.ha.role)
        standby.ha.schemaVersion = Schema.version
        standby.settle()
        assertEquals(5L, count(standby.services, "samples"))
        assertNull(standby.ha.local.problemCode)
    }

    // ---- The log ----

    @Test
    fun `the log is trimmed once copied, and a standby too far behind takes a whole copy again`() {
        val main = node()
        val standby = node()
        val user = runBlocking { main.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        pair(main, standby)
        runBlocking { main.ha.setSettings("admin", HaSettingsChange(autoFailover = false)) }
        main.services.ingestSome(user.id, clock.now() - 3_600_000L, n = 5)
        standby.settle()
        // What the standby has is trimmed at the main's next round.
        standby.settle(1)
        runBlocking { main.ha.step() }
        assertEquals(0L, count(main.services, "repl_log"))
        // The standby is away a long while; what it missed is trimmed.
        standby.net.down = true
        main.services.ingestSome(user.id, clock.now() - 2 * 3_600_000L, n = 5)
        clock.offset += 8 * 24 * 3_600_000L
        runBlocking { main.ha.step() }
        assertEquals(0L, count(main.services, "repl_log"))
        standby.net.down = false
        standby.settle()
        assertEquals(HaRole.STANDBY, standby.ha.role)
        assertTrue(runBlocking { standby.ha.status() }.events.count { it.kind == com.health.api.HaEventKind.COPIED } >= 2)
        assertSame(main, standby)
    }

    // ---- Scheduled jobs ----

    @Test
    fun `only the main runs scheduled jobs`() {
        val main = node()
        val standby = node()
        val user = runBlocking { main.services.users.create("sam", "Sam", Role.USER, "a-good-password-1") }
        pair(main, standby)
        val old = clock.now() - 30L * 86_400_000
        main.services.db.blockingTx { update("INSERT INTO reminders_sent (user_id, key, at) VALUES (?, 'old', ?)", user.id, old) }
        standby.settle()
        assertEquals(1L, count(standby.services, "reminders_sent"))
        assertEquals(0, runBlocking { standby.services.platform.scheduler.tick(clock.now()) })
        assertNotNull(standby.services.platform.scheduler.skippedAt)
        assertEquals(1L, count(standby.services, "reminders_sent"))
        assertFalse(standby.ha.runsJobs)
        runBlocking { main.services.platform.scheduler.tick(clock.now()) }
        assertEquals(0L, count(main.services, "reminders_sent"))
        assertNull(main.services.platform.scheduler.skippedAt)
        // The main's clearing reaches the standby as a change.
        standby.settle()
        assertEquals(0L, count(standby.services, "reminders_sent"))
    }

    // ---- Each person's own key ----

    @Test
    fun `a person's own key works on the standby after failover, with the same sign-in`() {
        val main = node()
        val standby = node()
        val m = main.services
        val user = runBlocking {
            m.users.create(username = "kai", displayName = "Kai", role = Role.USER, oidcIssuer = "https://id.example.org", oidcSubject = "sub-kai")
        }
        val token = runBlocking { m.sessions.create(user.id, SessionKind.APP, "Phone") }
        pair(main, standby)
        // Turned on through the main, with the phone's sign-in.
        val start = Json.parseToJsonElement(post(main.url, "/api/keys/start", "{}", token).body!!.string()).jsonObject
        val recovery = start["recoveryKey"]!!.jsonPrimitive.content
        val groups = start["confirmGroups"]!!.jsonArray.map { it.jsonPrimitive.int }
        val typed = groups.joinToString(",") { "\"${RecoveryKey.group(recovery, it)}\"" }
        val confirmed = post(main.url, "/api/keys/confirm", """{"setupId":"${start["setupId"]!!.jsonPrimitive.content}","groups":[$typed]}""", token)
        assertEquals(confirmed.body!!.string(), 200, confirmed.code)
        val dek = runBlocking { m.vault.unwrapSession(user.id, SessionStore.idOf(token), token) }!!
        runBlocking {
            withContext(Keys.element(KeyRing().also { it.put(user.id, dek) })) {
                m.userSettings.put(user.id, "test.secret", "under my own key", String.serializer())
            }
        }
        standby.settle()
        // The standby knows the key is on (never the server's key for this person), and the wrap opens with the same token.
        assertTrue(standby.services.vault.personal(user.id))
        // The main goes; the standby takes over.
        main.net.down = true
        standby.net.down = true
        clock.offset += 11 * 60_000L
        standby.settle(1)
        assertEquals(HaRole.MAIN, standby.ha.role)
        val keys = Json.parseToJsonElement(get(standby.url, "/api/keys", token).body!!.string()).jsonObject
        assertEquals("ON", keys["state"]!!.jsonPrimitive.content)
        assertEquals("true", keys["unlocked"]!!.jsonPrimitive.content)
        val there = runBlocking { standby.services.vault.unwrapSession(user.id, SessionStore.idOf(token), token) }!!
        assertArrayEquals(dek, there)
        val value = runBlocking {
            withContext(Keys.element(KeyRing().also { it.put(user.id, there) })) { standby.services.userSettings.get(user.id, "test.secret", String.serializer()) }
        }
        assertEquals("under my own key", value)
        // Without the key in hand (none kept in memory either): locked, never the server's key instead.
        standby.services.vault.forgetAll()
        assertNull(runBlocking { standby.services.userSettings.get(user.id, "test.secret", String.serializer()) })
        assertTrue(standby.services.db.blockingTx { one("SELECT data FROM user_settings WHERE user_id = ? AND key = 'test.secret'", user.id) { it.string("data") } }!!.startsWith("u1:"))
    }

    // ---- Signed requests ----

    @Test
    fun `requests between the servers are signed, and a replay or a bad signature is refused`() {
        val main = node()
        val standby = node()
        pair(main, standby)
        val pairKey = Base64.getDecoder().decode(standby.services.box.open(standby.ha.local.pairKey!!, "ha.pairKey"))
        val crypto = PeerCrypto(standby.services.box, pairKey)
        val path = "/api/replication/changes?after=${standby.ha.local.applied}&wait=0&schema=${Schema.version}"
        fun signed(nonce: String, time: Long = clock.now(), signature: String? = null, pairId: String = standby.ha.local.pairId!!) = http.newCall(
            Request.Builder().url(main.url + path)
                .header(PeerCrypto.PAIR, pairId).header(PeerCrypto.TIME, time.toString()).header(PeerCrypto.NONCE, nonce)
                .header(PeerCrypto.SIGNATURE, signature ?: crypto.sign("GET", path, time, nonce, ByteArray(0))).build(),
        ).execute()
        fun code(r: okhttp3.Response) = Json.parseToJsonElement(r.body!!.string()).jsonObject["code"]!!.jsonPrimitive.content
        val nonce = Random.token(18)
        val time = clock.now()
        val first = signed(nonce, time)
        assertEquals(200, first.code)
        // The answer is sealed: nothing readable on the wire.
        val sealed = first.body!!.bytes()
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains("MAIN"))
        assertTrue(String(crypto.open(sealed, PeerCrypto.answerAad(nonce))).contains("MAIN"))
        // The same request again: refused.
        assertEquals("replay", code(signed(nonce, time)))
        // A wrong signature, an old one, an unknown pairing: refused.
        assertEquals("bad_signature", code(signed(Random.token(18), signature = "AAAA")))
        assertEquals("clock", code(signed(Random.token(18), time = clock.now() - 10 * 60_000L)))
        assertEquals("unpaired", code(signed(Random.token(18), pairId = "someone-else")))
        // A key that's not the pair's.
        val stranger = PeerCrypto(standby.services.box, Random.bytes(32))
        val n2 = Random.token(18)
        val t2 = clock.now()
        assertEquals("bad_signature", code(signed(n2, t2, stranger.sign("GET", path, t2, n2, ByteArray(0)))))
        // Not signed at all.
        assertEquals(401, get(main.url, path).code)
    }

    // ---- What copying costs ----

    @Test
    fun `logging changes costs little on bulk ingest`() {
        fun timed(services: Services, userId: String): Long {
            val start = System.nanoTime()
            repeat(10) { b -> services.ingestSome(userId, clock.now() - (b + 1) * 2_000 * 60_000L, n = 2_000) }
            return (System.nanoTime() - start) / 1_000_000
        }
        // In memory, and as a server keeps it: an encrypted file on disk (SQLCipher, WAL).
        for (onDisk in listOf(false, true)) {
            val results = listOf(false, true).map { logged ->
                val dir = Files.createTempDirectory("samh-ha-bench").toFile()
                val db = if (onDisk) Database.encrypted(File(dir, "samh.db").path, Random.bytes(32)) else Database.inMemory()
                Schema.migrate(db)
                val s = Services(ServerConfig(dataDir = dir), db, SecretBox(key), passwords = Passwords(1_000), clock = clock::now)
                try {
                    val user = runBlocking { s.users.create("a", "A", Role.USER, "a-good-password-1") }
                    // Warmed up the same way first.
                    s.ingestSome(user.id, clock.now() - 400 * 86_400_000L, n = 2_000)
                    if (logged) s.db.blockingTx { ReplTables.install(this) }
                    val ms = timed(s, user.id)
                    if (logged) assertTrue(count(s, "repl_log") >= 20_000L)
                    ms
                } finally {
                    s.close()
                    dir.deleteRecursively()
                }
            }
            val (without, with) = results
            println(
                "HA ingest overhead (${if (onDisk) "encrypted file" else "in memory"}): 20,000 readings in 10 batches, " +
                    "$without ms without the change log, $with ms with it (${"%.2f".format(with.toDouble() / without.coerceAtLeast(1))}x)",
            )
            assertTrue("Logging changes made ingest ${with}ms vs ${without}ms", with < without * 4 + 500)
        }
    }
}
