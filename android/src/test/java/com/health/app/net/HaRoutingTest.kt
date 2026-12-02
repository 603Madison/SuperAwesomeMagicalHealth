package com.health.app.net

import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.ErrorBody
import com.health.api.HaInfo
import com.health.api.HaRole
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Sample
import com.health.app.sync.Outbox
import com.health.app.sync.SyncManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** High availability, the phone's decisions (net/Ha.kt): where each request goes, the term, a 409 "standby", the outbox, the note. */
class HaRoutingTest {
    private val a = "https://a.example.com"
    private val b = "https://b.example.com"
    private val paired = HaMemory(home = a, servers = listOf(a, b), main = a, term = 3)

    @Test
    fun `addresses are compared as the network sees them`() {
        assertEquals("https://health.example.com", HaRouting.canonical("https://Health.Example.com:443/"))
        assertEquals("http://10.0.0.5:8080/health", HaRouting.canonical(" http://10.0.0.5:8080/health/ "))
        assertNull(HaRouting.canonical(""))
        assertNull(HaRouting.canonical("not a url"))
        assertEquals("health.example.com", HaRouting.host("https://health.example.com"))
        assertEquals("10.0.0.5:8080", HaRouting.host("http://10.0.0.5:8080"))
    }

    @Test
    fun `a request is matched to its server and moved whole`() {
        val known = listOf(a, b, "https://a.example.com/sub")
        assertEquals(a, HaRouting.serverOf("$a/api/me", known))
        assertEquals("https://a.example.com/sub", HaRouting.serverOf("https://a.example.com/sub/api/me", known))
        assertNull(HaRouting.serverOf("https://elsewhere.example.com/api/me", known))
        assertNull(HaRouting.serverOf("https://a.example.com.evil.example/api/me", known))
        assertEquals("$b/api/food/2026-12-02?x=1", HaRouting.rewrite("$a/api/food/2026-12-02?x=1", a, b))
    }

    @Test
    fun `not paired, everything goes where it was sent`() {
        val alone = HaMemory(home = a)
        assertEquals(HaRouting.Route(a, null), HaRouting.route(alone, a, a, "POST", "/api/ingest", null, 0))
        assertEquals(HaRouting.Route(a, null), HaRouting.route(alone, a, a, "GET", "/api/me", null, 0))
        assertNull(HaRouting.note(alone, a, null))
    }

    @Test
    fun `changes go to the main, reads too with the other as a fallback`() {
        val bMain = paired.copy(main = b)
        assertEquals(HaRouting.Route(b, null), HaRouting.route(bMain, a, a, "POST", "/api/ingest", null, 0))
        assertEquals(HaRouting.Route(b, null), HaRouting.route(bMain, a, a, "DELETE", "/api/food/entries/1", null, 0))
        assertEquals(HaRouting.Route(b, a), HaRouting.route(bMain, a, a, "GET", "/api/me", null, 0))
        // Signing in is taken by a standby too: it may fall back.
        assertEquals(HaRouting.Route(b, a), HaRouting.route(bMain, a, a, "POST", "/api/auth/orchestrator", null, 0))
        // A sign-in sent to the other server's address goes to the main all the same.
        assertEquals(HaRouting.Route(a, b), HaRouting.route(paired, a, b, "POST", "/api/auth/login", null, 0))
    }

    @Test
    fun `after the main didn't answer, reads go to the other for a while, then the main is tried again`() {
        val now = 1_000_000L
        assertEquals(HaRouting.Route(b, a), HaRouting.route(paired, a, a, "GET", "/api/me", now - 5_000, now))
        assertEquals(HaRouting.Route(a, b), HaRouting.route(paired, a, a, "GET", "/api/me", now - HaRouting.DOWN_MS, now))
        // Changes never go to the other: they wait.
        assertEquals(HaRouting.Route(a, null), HaRouting.route(paired, a, a, "POST", "/api/ingest", now - 5_000, now))
    }

    @Test
    fun `the highest term is kept, and a main at it is the main`() {
        val heard = HaRouting.heard(paired, b, "MAIN", 4)
        assertEquals(4, heard.term)
        assertEquals(b, heard.main)
        // An old main that hasn't heard yet doesn't take it back, or lower the term.
        val stale = HaRouting.heard(heard, a, "MAIN", 3)
        assertEquals(4, stale.term)
        assertEquals(b, stale.main)
        // A standby's term counts; its role doesn't move the main.
        assertEquals(heard.copy(term = 5), HaRouting.heard(heard, a, "STANDBY", 5))
        assertEquals(paired, HaRouting.heard(paired, a, null, null))
        // A server outside the pair never becomes the main.
        assertEquals(a, HaRouting.heard(paired, "https://c.example.com", "MAIN", 9).main)
    }

    @Test
    fun `a 409 standby moves the main to the one it names, within the pair`() {
        val (next, retry) = HaRouting.standby(paired, a, ErrorBody("This is the standby server", "standby", main = "$b/", term = 4))
        assertEquals(b, retry)
        assertEquals(b, next.main)
        assertEquals(4, next.term)
        // Not a standby's refusal: nothing moves.
        assertEquals(paired to null, HaRouting.standby(paired, a, ErrorBody("Conflict", "version")))
        // An address outside the pair isn't followed (the term still counts).
        val (outside, none) = HaRouting.standby(paired, a, ErrorBody("x", "standby", main = "https://evil.example.com", term = 4))
        assertNull(none)
        assertEquals(a, outside.main)
        assertEquals(4, outside.term)
        // Handing over names itself: nothing to send again.
        assertNull(HaRouting.standby(paired, a, ErrorBody("x", "standby", main = a)).second)
    }

    @Test
    fun `api ha teaches both addresses, by the address this phone uses`() {
        val learned = HaRouting.learn(HaMemory(), a, a, HaInfo(HaRole.MAIN, 3, main = a, servers = listOf(a, b)))
        assertEquals(paired, learned)
        // The server calls itself by another name than the one signed in to.
        val lan = "http://192.168.1.5:8080"
        val viaLan = HaRouting.learn(HaMemory(), lan, lan, HaInfo(HaRole.MAIN, 3, main = a, servers = listOf(a, b)))
        assertEquals(listOf(lan, b), viaLan.servers)
        assertEquals(lan, viaLan.main)
        // Later the other server says the main moved to it: the alias still holds.
        val moved = HaRouting.learn(viaLan, lan, b, HaInfo(HaRole.MAIN, 4, main = b, servers = listOf(b, a)))
        assertEquals(listOf(b, lan), moved.servers)
        assertEquals(b, moved.main)
        assertEquals(4, moved.term)
        // An old main's word, at a lower term, doesn't move it back.
        val old = HaRouting.learn(moved, lan, lan, HaInfo(HaRole.MAIN, 3, main = a, servers = listOf(a, b)))
        assertEquals(b, old.main)
        assertEquals(4, old.term)
        // Unpaired: just the server signed in to.
        assertEquals(HaMemory(home = a), HaRouting.learn(paired, a, a, HaInfo()))
    }

    @Test
    fun `what's known is kept for the pair, and forgotten for another server`() {
        assertEquals(paired, HaRouting.forHome(paired, b))
        assertEquals(HaMemory(home = "https://c.example.com"), HaRouting.forHome(paired, "https://c.example.com"))
        assertEquals(HaMemory(), HaRouting.forHome(paired, null))
        assertEquals(listOf(a, b), HaRouting.servers(paired, a))
        assertEquals(listOf(b, a), HaRouting.servers(paired, b))
    }

    @Test
    fun `You's note says what's true, or nothing`() {
        assertNull(HaRouting.note(paired, a, null))
        val moved = HaRouting.note(paired.copy(main = b), a, null)!!
        assertEquals("Using your other server", moved.title)
        assertTrue(moved.text.startsWith("b.example.com is your main server now"))
        val reading = HaRouting.note(paired, a, b)!!
        assertTrue(reading.text.contains("isn't answering"))
        assertTrue(reading.text.contains("b.example.com"))
    }

    private val device = DeviceInfo(DeviceKind.COLMI_RING, "AA:BB", "R02")
    private fun batch(n: Int) = IngestBatch(device, samples = (0 until n).map { Sample(Metric.STEPS, it * 1000L, value = 1.0) })

    @Test
    fun `a 409 standby that can't be followed keeps the outbox waiting, in order`() = runBlocking {
        val standby = ServerException(409, "This is the standby server", fromServer = true, errorCode = "standby")
        assertTrue(SyncManager.isTemporary(standby))
        assertFalse(SyncManager.isRefused(standby))
        val me = "aaaa1111"
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile())
        (1..3).forEach { outbox.add(me, batch(it)) }
        var onMain = false
        val sent = ArrayList<Int>()
        val send: suspend (String) -> Unit = { json -> if (!onMain) throw standby else sent += Regex("\"start\":").findAll(json).count() }
        assertEquals(0, outbox.flush(me, send, SyncManager::isTemporary))
        assertEquals(3, outbox.size(me))
        onMain = true
        assertEquals(3, outbox.flush(me, send, SyncManager::isTemporary))
        assertEquals(listOf(1, 2, 3), sent)
    }
}
