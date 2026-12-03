package com.health.app.sync

import com.health.api.MoodEntry
import com.health.api.TimelineKind
import com.health.api.Units
import com.health.api.WaterEntry
import com.health.app.data.Sealer
import com.health.app.net.HaRouter
import com.health.app.net.ServerApi
import com.health.app.ui.log.Queued
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * What's logged on the phone waits in order and goes in order, each with its own key, through the
 * HA router, as a phone would send it: offline, then online (an answer lost on the way, so the
 * same thing is sent again with the same key), then a standby (409) the router follows to the new
 * main or can't, then this sign-in locked with the person's own key (423).
 */
class LogOutboxTest {
    private val a = MockWebServer()
    private val b = MockWebServer()
    private lateinit var aUrl: String
    private lateinit var bUrl: String
    private lateinit var home: String
    private val zone = ZoneId.of("America/New_York")
    private var lockedCalls = 0

    private inner class Stand(var role: String, var term: Long = 3) {
        /** Each change taken: its path and its Idempotency-Key. */
        val taken = CopyOnWriteArrayList<Pair<String, String?>>()
        var locked = false
        var dropNext = false
        var mainNamed: (() -> String)? = null
    }

    private lateinit var standA: Stand
    private lateinit var standB: Stand
    private lateinit var router: HaRouter
    private lateinit var api: ServerApi

    private fun mainUrl() = if (standA.role == "MAIN") aUrl else bUrl

    private fun dispatcher(stand: Stand, self: () -> String, other: () -> String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
                .setHeader("X-SAMH-Role", stand.role).setHeader("X-SAMH-Term", stand.term.toString()).setBody(body)
            if (path == "/api/ha") {
                return json("""{"role":"${stand.role}","term":${stand.term},"main":"${mainUrl()}","servers":["${self()}","${other()}"],"readOnly":${stand.role != "MAIN"}}""")
            }
            if (request.method == "GET") return json("{}")
            if (stand.role != "MAIN") {
                val main = stand.mainNamed?.invoke() ?: mainUrl()
                return json("""{"error":"This is the standby server.","code":"standby","main":"$main","term":${stand.term}}""", 409)
            }
            if (stand.locked) return json("""{"error":"Locked with your own key","code":"locked"}""", 423)
            if (request.body.peek().readUtf8().contains("\"ml\":-1")) return json("""{"error":"Water is in millilitres"}""", 400)
            stand.taken += path to request.getHeader(ServerApi.IDEMPOTENCY_HEADER)
            if (stand.dropNext) {
                // Done on the server, but the answer never reaches the phone.
                stand.dropNext = false
                return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
            return json("{}")
        }
    }

    @Before
    fun start() {
        standA = Stand("MAIN")
        standB = Stand("STANDBY")
        a.dispatcher = dispatcher(standA, { aUrl }, { bUrl })
        b.dispatcher = dispatcher(standB, { bUrl }, { aUrl })
        a.start()
        b.start()
        aUrl = a.url("/").toString().trimEnd('/')
        bUrl = b.url("/").toString().trimEnd('/')
        // Offline to start: an address nothing answers at.
        val gone = MockWebServer().apply { start() }
        home = gone.url("/").toString().trimEnd('/')
        gone.shutdown()
        val quick = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
        router = HaRouter(home = { home }, ask = HaRouter.asker(quick))
        api = ServerApi(quick.newBuilder().addInterceptor(router.interceptor).build(), { home }, { "app-token" }, onLocked = { lockedCalls++ })
    }

    @After
    fun stop() {
        com.health.app.attempt { a.shutdown() }
        com.health.app.attempt { b.shutdown() }
    }

    private val outbox = LogOutbox(Files.createTempDirectory("logs").toFile())
    private val account = "acct1"
    private val dropped = mutableListOf<String>()

    private fun flush() = runBlocking {
        outbox.flush(account, { api.sendQueued(it.method, it.path, it.body, it.id) }, dropped = { item, _ -> dropped += item.title })
    }

    private fun water(ml: Int, at: Long) = Queued.water(WaterEntry("2026-11-20", ml, at = at), Units.METRIC, zone)
    private fun mood(at: Long) = Queued.mood(MoodEntry(at, 4), zone)

    @Test
    fun `offline, then online, then a standby, then locked, in order, each once by its key`() {
        // ---- Offline: everything is kept, in the order it was logged.
        val first = listOf(water(250, 1_000), mood(2_000), water(500, 3_000))
        first.forEach { outbox.add(account, it) }
        val offline = flush()
        assertEquals(0, offline.sent)
        assertEquals(LogOutbox.Stop.UNREACHABLE, offline.stopped)
        assertEquals(first.map { it.id }, outbox.items(account).map { it.id })
        assertEquals(first.map { it.id }, outbox.pending.value.map { it.id })

        // ---- Online (the server signed in to, alone). The first answer is lost on the way back:
        // it stays, and goes again with the same key (the server does it once: OfflineSendingTest).
        home = aUrl
        standA.dropNext = true
        var tries = 0
        while (outbox.size(account) > 0 && tries++ < 3) flush()
        assertEquals(0, outbox.size(account))
        val keys = standA.taken.map { it.second }
        assertEquals(first.map { it.id }, keys.distinct())
        assertTrue("The first went twice, with the same key", keys.count { it == first[0].id } >= 2)
        assertEquals(listOf("/api/water", "/api/mind/moods", "/api/water"), standA.taken.distinctBy { it.second }.map { it.first })
        assertTrue(outbox.pending.value.isEmpty())

        // ---- Paired, then the main fails over: A is a standby, B the main. A change sent to A is
        // refused (409) and the router sends it on to B, in order.
        assertTrue(router.refresh())
        standA.role = "STANDBY"
        standB.role = "MAIN"
        val second = listOf(mood(4_000), water(300, 5_000))
        second.forEach { outbox.add(account, it) }
        val failover = flush()
        assertEquals(2, failover.sent)
        assertEquals(second.map { it.id }, standB.taken.map { it.second })

        // A standby that names no main the router can reach: kept, in order, until there is one.
        standB.role = "STANDBY"
        standA.mainNamed = { aUrl }
        standB.mainNamed = { bUrl }
        val third = listOf(water(200, 6_000), mood(7_000))
        third.forEach { outbox.add(account, it) }
        val standby = flush()
        assertEquals(0, standby.sent)
        assertEquals(LogOutbox.Stop.STANDBY, standby.stopped)
        assertEquals(third.map { it.id }, outbox.items(account).map { it.id })

        // ---- B is the main again, but this sign-in is locked with the person's own key (423):
        // everything waits, the app is told, and nothing is dropped.
        standB.role = "MAIN"
        standB.mainNamed = null
        standA.mainNamed = null
        standB.locked = true
        val locked = flush()
        assertEquals(0, locked.sent)
        assertEquals(LogOutbox.Stop.LOCKED, locked.stopped)
        assertTrue(lockedCalls > 0)
        assertEquals(third.map { it.id }, outbox.items(account).map { it.id })

        // Unlocked: they go, in order, once each.
        standB.locked = false
        val unlocked = flush()
        assertEquals(2, unlocked.sent)
        assertEquals((second + third).map { it.id }, standB.taken.map { it.second })
        assertEquals(standB.taken.map { it.second }.distinct(), standB.taken.map { it.second })
        assertTrue(dropped.isEmpty())
    }

    @Test
    fun `one the server refuses as wrong is dropped, and the rest still go`() {
        home = aUrl
        val items = listOf(water(250, 1_000), water(-1, 2_000), mood(3_000))
        items.forEach { outbox.add(account, it) }
        val r = flush()
        assertEquals(2, r.sent)
        assertEquals(null, r.stopped)
        assertEquals(listOf("Water"), dropped)
        assertEquals(listOf(items[0].id, items[2].id), standA.taken.map { it.second })
    }

    @Test
    fun `each account's own, and kept sealed where the phone can seal`() {
        val sealer = object : Sealer {
            override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
            override fun open(sealed: ByteArray) = seal(sealed)
        }
        val dir = Files.createTempDirectory("sealed-logs").toFile()
        val sealed = LogOutbox(dir, sealer)
        val item = mood(1_000)
        sealed.add("acct1", item)
        sealed.add("acct2", water(250, 2_000))
        assertEquals(listOf(item.id), sealed.items("acct1").map { it.id })
        assertEquals(1, sealed.items("acct2").size)
        // Not plain on disk.
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        assertEquals(2, files.size)
        assertTrue(files.all { it.name.endsWith(".sealed") })
        assertFalse(files.any { it.readText().contains("/api/mind/moods") })
        sealed.clear("acct1")
        assertTrue(sealed.items("acct1").isEmpty())
        assertEquals(1, sealed.items("acct2").size)
    }

    @Test
    fun `keys are ones the server takes, and Today's rows say what each is`() {
        val w = water(250, 1_000)
        assertTrue(Regex("^[A-Za-z0-9_-]{16,100}$").matches(w.id))
        assertEquals(TimelineKind.DRINK, w.kind)
        assertEquals("250 ml", w.detail)
        assertEquals("2026-11-20", w.date)
        assertTrue(w.body!!.contains("\"at\":1000"))
        assertTrue(water(250, 1_000).id != w.id)
    }
}
