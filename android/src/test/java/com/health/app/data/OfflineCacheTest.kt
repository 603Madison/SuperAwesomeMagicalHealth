package com.health.app.data

import com.health.app.net.ServerApi
import com.health.app.net.ServerException
import com.health.app.net.feed
import com.health.app.ui.components.OfflineText
import com.health.app.sync.QueuedLog
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * The phone's kept copies of Today, Body, Care and the medications: sealed on disk, only the
 * person's own and only the reads on the list, shown "as of" when the server can't be reached,
 * none while locked with the person's own key, and gone on signing out.
 */
class OfflineCacheTest {
    /** Seals by flipping bits (the real one is the keystore's AES-GCM): enough to tell it isn't plain. */
    private val sealer = object : Sealer {
        override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        override fun open(sealed: ByteArray) = seal(sealed)
    }
    private val dir = Files.createTempDirectory("offline").toFile()
    private var account: String? = "acct1"
    private var locked = false
    private var clock = 1_000L
    private val cache = OfflineCache(dir, sealer, account = { account }, allowed = { account != null && !locked }, clock = { clock })

    private val server = MockWebServer()

    init {
        java.util.Locale.setDefault(java.util.Locale.US)
    }

    @After
    fun stop() {
        com.health.app.attempt { server.shutdown() }
    }

    @Test
    fun `only the reads on the list are kept, and long spans aren't`() {
        val base = "https://health.example.com"
        assertEquals("/api/feed?date=2026-11-20", cache.keyOf("$base/api/feed?date=2026-11-20", base))
        assertEquals("/api/day/2026-11-20", cache.keyOf("$base/api/day/2026-11-20", base))
        assertEquals("/api/recent?hours=24", cache.keyOf("$base/api/recent?hours=24", base))
        assertEquals("/api/trends?days=7", cache.keyOf("$base/api/trends?days=7", base))
        assertEquals("/api/meds?all=true", cache.keyOf("$base/api/meds?all=true", base))
        assertNull(cache.keyOf("$base/api/trends?days=365", base))
        assertNull(cache.keyOf("$base/api/photos/albums", base))
        assertNull(cache.keyOf("$base/api/records", base))
        assertNull(cache.keyOf("$base/api/claims/summary", base))
        assertNull(cache.keyOf("$base/api/ai/chat", base))
        assertNull(cache.keyOf("https://elsewhere.example.com/api/feed", base))
    }

    @Test
    fun `kept sealed under its account, and gone with a sign-out or a lock`() {
        cache.save("/api/feed?date=2026-11-20", """{"date":"2026-11-20"}""")
        assertEquals("""{"date":"2026-11-20"}""", cache.load("/api/feed?date=2026-11-20")?.body)
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        assertEquals(1, files.size)
        assertFalse("Not plain on disk", String(files.single().readBytes()).contains("2026-11-20"))
        // Someone else signed in sees none of it.
        account = "acct2"
        assertNull(cache.load("/api/feed?date=2026-11-20"))
        account = "acct1"
        // Locked with the person's own key: nothing is shown or kept beyond what they can see now.
        locked = true
        assertNull(cache.load("/api/feed?date=2026-11-20"))
        cache.save("/api/day/2026-11-20", "{}")
        locked = false
        assertNull(cache.load("/api/day/2026-11-20"))
        cache.clear()
        assertNull(cache.load("/api/feed?date=2026-11-20"))
        assertFalse(dir.exists() && dir.walkTopDown().any { it.isFile })
    }

    @Test
    fun `nothing is kept where the phone can't seal it`() {
        val none = object : Sealer {
            override fun seal(plain: ByteArray): ByteArray? = null
            override fun open(sealed: ByteArray): ByteArray? = null
        }
        val d = Files.createTempDirectory("unsealed").toFile()
        val c = OfflineCache(d, none, account = { "acct1" }, allowed = { true })
        c.save("/api/feed", "{}")
        assertNull(c.load("/api/feed"))
        assertFalse(d.walkTopDown().any { it.isFile })
    }

    @Test
    fun `with no connection the app shows the kept copy, as of when it was kept, and never for a share`() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"date":"2026-11-20","items":[{"id":"meal:1","kind":"MEAL","at":5,"title":"Lunch"}]}"""))
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        val http = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
        val api = ServerApi(http, { base }, { "token" }, offline = cache)
        clock = 1_000L
        assertEquals("Lunch", api.feed("2026-11-20").items.single().title)
        assertNull(cache.asOf.value)
        server.shutdown()
        clock = 9_000L
        // The server's gone: the copy, and the pages say "as of" when it was kept.
        assertEquals("Lunch", api.feed("2026-11-20").items.single().title)
        assertEquals(1_000L, cache.asOf.value)
        // Another day was never kept: the usual "can't reach".
        try {
            api.feed("2026-11-19")
            fail("Nothing kept for that day")
        } catch (e: ServerException) {
            assertEquals(0, e.code)
        }
        // Viewing someone's share never uses the person's own copies.
        val viewing = ServerApi(http, { base }, { "token" }, viewAs = { "owner" }, offline = cache)
        try {
            viewing.feed("2026-11-20")
            fail("A share isn't kept")
        } catch (e: ServerException) {
            assertEquals(0, e.code)
        }
        cache.reached()
        assertNull(cache.asOf.value)
    }

    @Test
    fun `Today says offline as of when, and puts what's waiting in the day, marked`() {
        val zone = ZoneId.of("America/New_York")
        val today = LocalDate.of(2026, 11, 20)
        val at = today.atTime(14, 14).atZone(zone).toInstant().toEpochMilli()
        assertEquals("Offline · as of 2:14 PM", OfflineText.asOf(at, zone, today).replace('\u202f', ' '))
        assertTrue(OfflineText.asOf(at, zone, today.plusDays(1)).startsWith("Offline · as of Fri"))
        val items = listOf(
            TimelineItem("meal:1", TimelineKind.MEAL, at - 3_600_000, title = "Lunch"),
            TimelineItem("checkin", TimelineKind.CHECK_IN, today.atStartOfDay(zone).toInstant().toEpochMilli(), allDay = true, title = "Check-in"),
        )
        val waiting = listOf(
            QueuedLog(method = "POST", path = "/api/water", kind = TimelineKind.DRINK, title = "Water", detail = "250 ml", at = at, date = today.toString()),
            QueuedLog(method = "POST", path = "/api/mind/moods", kind = TimelineKind.MOOD, title = "Mood", at = at - 7_200_000, date = today.toString()),
            QueuedLog(method = "POST", path = "/api/water", kind = TimelineKind.DRINK, title = "Water", at = at, date = "2026-11-19"),
        )
        val day = OfflineText.withWaiting(items, waiting, today.toString())
        assertEquals(listOf("Water", "Lunch", "Mood", "Check-in"), day.map { it.title })
        assertEquals("250 ml · Waiting to send", day.first().detail)
        assertTrue(OfflineText.isWaiting(day.first()))
        assertFalse(OfflineText.isWaiting(day[1]))
        assertEquals(items, OfflineText.withWaiting(items, emptyList(), today.toString()))
    }
}
