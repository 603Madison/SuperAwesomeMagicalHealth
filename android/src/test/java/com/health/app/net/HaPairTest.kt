package com.health.app.net

import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Sample
import com.health.app.sync.Outbox
import com.health.app.sync.SyncManager
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Two stand-in servers, paired: the app's requests through [HaRouter] as a phone would send them.
 * The term goes back on every request, a change refused by a standby goes to the main (the
 * outbox's order kept), reads carry on from the other server while the main doesn't answer (and
 * changes wait), and the own-key lock and the orchestrator's sign-in work as before.
 */
class HaPairTest {
    private val a = MockWebServer()
    private val b = MockWebServer()
    private lateinit var aUrl: String
    private lateinit var bUrl: String

    /** What each server is now: role, term, and the main it names. */
    private inner class Stand(var role: String, var term: Long) {
        val seen = CopyOnWriteArrayList<RecordedRequest>()
        val ingested = CopyOnWriteArrayList<String>()
        var locked = false
        var unauthorized = false
    }

    private lateinit var standA: Stand
    private lateinit var standB: Stand
    private var now = 1_000_000L
    private var token: String? = "app-token"
    private var signedOut = 0
    private var lockedCalls = 0
    private lateinit var router: HaRouter
    private lateinit var api: ServerApi

    private fun mainUrl() = if (standA.role == "MAIN") aUrl else bUrl

    private fun dispatcher(stand: Stand, self: () -> String, other: () -> String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            stand.seen += request
            val path = request.path.orEmpty()
            fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
                .setHeader("X-SAMH-Role", stand.role).setHeader("X-SAMH-Term", stand.term.toString()).setBody(body)
            if (path == "/api/ha") {
                return json("""{"role":"${stand.role}","term":${stand.term},"main":"${mainUrl()}","servers":["${self()}","${other()}"],"readOnly":${stand.role != "MAIN"}}""")
            }
            if (stand.unauthorized) return json("""{"error":"Sign in first"}""", 401)
            val write = request.method != "GET"
            val signIn = path.startsWith("/api/auth/")
            if (write && !signIn && stand.role != "MAIN") {
                return json("""{"error":"This is the standby server: it shows everything, but changes are made on the main.","code":"standby","main":"${mainUrl()}","term":${stand.term}}""", 409)
            }
            if (stand.locked && path.startsWith("/api/meds")) return json("""{"error":"Locked with your own key","code":"locked"}""", 423)
            return when {
                path == "/api/ingest" -> {
                    stand.ingested += request.body.readUtf8()
                    json("""{"deviceId":"d1","samples":1,"sleep":0,"workouts":0}""")
                }
                path == "/api/devices" -> json("[]")
                path == "/api/meds" -> json("[]")
                path == "/api/auth/orchestrator" -> json("""{"user":{"id":"u1","username":"maddie","displayName":"Maddie","role":"USER","createdAt":1},"token":"t0k3n"}""")
                else -> json("{}")
            }
        }
    }

    @Before
    fun start() {
        standA = Stand("MAIN", 3)
        standB = Stand("STANDBY", 3)
        a.dispatcher = dispatcher(standA, { aUrl }, { bUrl })
        b.dispatcher = dispatcher(standB, { bUrl }, { aUrl })
        a.start()
        b.start()
        aUrl = a.url("/").toString().trimEnd('/')
        bUrl = b.url("/").toString().trimEnd('/')
        val quick = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
        router = HaRouter(home = { aUrl }, ask = HaRouter.asker(quick), clock = { now })
        val http = quick.newBuilder().addInterceptor(router.interceptor).build()
        api = ServerApi(http, { aUrl }, { token }, onSignedOut = { signedOut++ }, onLocked = { lockedCalls++ })
    }

    @After
    fun stop() {
        attemptShutdown(a)
        attemptShutdown(b)
    }

    private fun attemptShutdown(server: MockWebServer) {
        com.health.app.attempt { server.shutdown() }
    }

    private val device = DeviceInfo(DeviceKind.COLMI_RING, "AA:BB", "R02")
    private fun batch(n: Int) = IngestBatch(device, samples = (0 until n).map { Sample(Metric.STEPS, it * 1000L, value = 1.0) })

    @Test
    fun `both addresses are learned, and the highest term goes back on every request`() = runBlocking {
        assertTrue(router.refresh())
        assertEquals(listOf(aUrl, bUrl), router.memory().servers)
        assertEquals(aUrl, router.main())
        api.devices()
        assertEquals("3", standA.seen.last().getHeader("X-SAMH-Term"))
        // An answer at a higher term raises it; a lower one never lowers it.
        standA.term = 5
        api.devices()
        api.devices()
        assertEquals("5", standA.seen.last().getHeader("X-SAMH-Term"))
        standA.term = 2
        api.devices()
        api.devices()
        assertEquals("5", standA.seen.last().getHeader("X-SAMH-Term"))
        assertEquals(5, router.memory().term)
    }

    @Test
    fun `after a failover, a change sent to the old main goes to the new one, and the outbox keeps its order`() = runBlocking {
        assertTrue(router.refresh())
        // B took over: A is the standby now.
        standA.role = "STANDBY"
        standB.role = "MAIN"
        standB.term = 4
        val me = "aaaa1111"
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile())
        (1..3).forEach { outbox.add(me, batch(it)) }
        assertEquals(3, outbox.flush(me, { api.ingestJson(it) }, SyncManager::isTemporary))
        assertEquals(0, outbox.size(me))
        // A refused the first one; B took all three, in order, with the new term.
        assertEquals(1, standA.seen.count { it.path == "/api/ingest" })
        assertEquals(0, standA.ingested.size)
        assertEquals(listOf(1, 2, 3), standB.ingested.map { Regex("\"start\":").findAll(it).count() })
        assertEquals("4", standB.seen.last { it.path == "/api/ingest" }.getHeader("X-SAMH-Term"))
        assertEquals(bUrl, router.main())
        assertTrue(router.note.value!!.text.contains("is your main server now"))
        // Reads follow the main too.
        api.devices()
        assertEquals("/api/devices", standB.seen.last().path)
    }

    @Test
    fun `while the main doesn't answer, reads come from the other server and changes wait`() = runBlocking {
        assertTrue(router.refresh())
        a.shutdown()
        // A read: from B, with a note on You.
        assertEquals(emptyList<com.health.api.Device>(), api.devices())
        assertEquals("/api/devices", standB.seen.last().path)
        val note = router.note.value!!
        assertTrue(note.text.contains("isn't answering"))
        // The other server's 401 while reading from it doesn't sign the app out.
        standB.unauthorized = true
        try {
            api.devices()
            fail("Expected a 401")
        } catch (e: ServerException) {
            assertEquals(401, e.code)
        }
        assertEquals(0, signedOut)
        standB.unauthorized = false
        // A change: not to the standby; it fails as "can't reach", so the outbox keeps it.
        val me = "aaaa1111"
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile())
        outbox.add(me, batch(1))
        assertEquals(0, outbox.flush(me, { api.ingestJson(it) }, SyncManager::isTemporary))
        assertEquals(1, outbox.size(me))
        assertEquals(0, standB.seen.count { it.path == "/api/ingest" })
        // B was asked where the main is (it still says A).
        assertTrue(standB.seen.any { it.path == "/api/ha" })
    }

    @Test
    fun `when the other server took over, a change is sent there after asking it`() = runBlocking {
        assertTrue(router.refresh())
        a.shutdown()
        standA.role = "STANDBY"
        standB.role = "MAIN"
        standB.term = 4
        val result = api.ingestJson(com.health.api.ApiJson.encodeToString(IngestBatch.serializer(), batch(2)))
        assertEquals(1, result.samples)
        assertEquals(1, standB.ingested.size)
        assertEquals(bUrl, router.main())
        assertEquals(4, router.memory().term)
    }

    @Test
    fun `the own key's lock is unchanged, on either server`() = runBlocking {
        assertTrue(router.refresh())
        standA.locked = true
        try {
            api.medications()
            fail("Expected locked")
        } catch (e: LockedException) {
            assertTrue(!e.share)
        }
        assertEquals(1, lockedCalls)
        assertEquals(0, signedOut)
        // Still locked from the other server while the main doesn't answer.
        standB.locked = true
        a.shutdown()
        try {
            api.medications()
            fail("Expected locked")
        } catch (e: LockedException) {
            assertEquals(423, e.code)
        }
        assertEquals(2, lockedCalls)
    }

    @Test
    fun `an orchestrator sign-in for a known server goes to the other when the main doesn't answer`() = runBlocking {
        assertTrue(router.refresh())
        token = null
        a.shutdown()
        val signedIn = api.orchestratorSignIn(aUrl, "ticket", "Pixel 9")
        assertEquals("t0k3n", signedIn.token)
        assertEquals("/api/auth/orchestrator", standB.seen.last().path)
        assertNull(standB.seen.last().getHeader("Authorization"))
    }

    @Test
    fun `a server that isn't paired is left alone`() = runBlocking {
        val alone = MockWebServer()
        alone.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"role":"ALONE","term":0,"servers":[]}"""))
        alone.start()
        try {
            val url = alone.url("/").toString().trimEnd('/')
            val r = HaRouter(home = { url }, ask = HaRouter.asker(OkHttpClient()), clock = { now })
            assertTrue(r.refresh())
            assertEquals(emptyList<String>(), r.memory().servers)
            assertNull(r.note.value)
        } finally {
            alone.shutdown()
        }
    }
}
