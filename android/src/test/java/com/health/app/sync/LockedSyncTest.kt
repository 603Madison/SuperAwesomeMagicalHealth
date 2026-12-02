package com.health.app.sync

import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.DoseLog
import com.health.api.DoseStatus
import com.health.api.IngestBatch
import com.health.api.IngestResult
import com.health.api.Metric
import com.health.api.OwnKeyText
import com.health.api.Sample
import com.health.app.net.LockedException
import com.health.app.net.ServerApi
import com.health.app.reminders.DoseOutbox
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

/**
 * A sign-in locked with the person's own key (423 "locked"): what the phone has waiting to be sent
 * (device batches, doses marked from a notification) keeps waiting, in order, and goes once the
 * sign-in is unlocked. Never dropped as if the server had refused it as wrong.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class LockedSyncTest {
    private val me = "aaaa1111"
    private val device = DeviceInfo(DeviceKind.COLMI_RING, "AA:BB", "R02")
    private fun batch(n: Int) = IngestBatch(device, samples = (0 until n).map { Sample(Metric.STEPS, it * 1000L, value = 1.0) })
    private val locked = LockedException(share = false, message = OwnKeyText.LOCKED)

    @Test
    fun `locked is never a refusal, it may pass, so it waits`() {
        assertTrue(SyncManager.isTemporary(locked))
        assertFalse(SyncManager.isRefused(locked))
        assertFalse(DoseOutbox.refused(locked))
        assertFalse(SyncManager.isRefused(LockedException(share = true, message = OwnKeyText.LOCKED_SHARE)))
    }

    @Test
    fun `batches wait in the outbox while locked, in order, and go once unlocked`() = runBlocking {
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile())
        outbox.add(me, batch(1))
        outbox.add(me, batch(2))
        var unlocked = false
        val sent = ArrayList<String>()
        val send: suspend (String) -> Unit = { if (!unlocked) throw locked else sent += it }
        assertEquals(0, outbox.flush(me, send, SyncManager::isTemporary))
        assertEquals(2, outbox.size(me))

        unlocked = true
        assertEquals(2, outbox.flush(me, send, SyncManager::isTemporary))
        assertEquals(0, outbox.size(me))
        assertTrue(sent[0].contains("\"start\":0") && !sent[0].contains("\"start\":1000"))
        assertTrue(sent[1].contains("\"start\":1000"))
    }

    @Test
    fun `a sync while locked queues what it collected, and the cursor still moves on`() = runBlocking {
        val store = SyncStore(RuntimeEnvironment.getApplication()).also { it.clear() }
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile())
        var unlocked = false
        val conduit = object : Conduit {
            override val id = "ring"
            override val title = "Ring"
            override suspend fun ready() = true
            override suspend fun collect(since: Long?) = Collected(listOf(batch(3)), 42)
        }
        val manager = SyncManager(
            listOf(conduit), store, outbox,
            upload = { if (!unlocked) throw locked else IngestResult("d", it.samples.size, 0, 0) },
            uploadJson = { if (!unlocked) throw locked else IngestResult("d", 3, 0, 0) },
            account = { me },
        )
        manager.sync()
        assertEquals(1, outbox.size(me))
        assertEquals(42L, store.cursor("ring"))

        unlocked = true
        manager.sync()
        assertEquals(0, outbox.size(me))
    }

    @Test
    fun `doses marked while locked wait, and go once unlocked`() = runBlocking {
        val doses = DoseOutbox(Files.createTempDirectory("doses").toFile())
        doses.add(me, DoseLog("m1", 1_000L, DoseStatus.TAKEN))
        doses.add(me, DoseLog("m1", 2_000L, DoseStatus.TAKEN))
        var unlocked = false
        val send: suspend (String) -> Unit = { if (!unlocked) throw locked }
        assertEquals(0, doses.flush(me, send))
        assertEquals(2, doses.size(me))
        unlocked = true
        assertEquals(2, doses.flush(me, send))
        assertEquals(0, doses.size(me))
    }

    @Test
    fun `the server's 423 is a typed lock, and tells the app this sign-in is locked`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            var lockedTold = 0
            val api = ServerApi(OkHttpClient(), { server.url("/").toString().trimEnd('/') }, { "t" }, onLocked = { lockedTold++ })
            server.enqueue(MockResponse().setResponseCode(423).setBody("""{"error":"${OwnKeyText.LOCKED}","code":"locked"}"""))
            try {
                api.medications()
                fail("A locked area isn't an empty list")
            } catch (e: LockedException) {
                assertFalse(e.share)
                assertEquals(OwnKeyText.LOCKED, e.message)
                assertEquals("locked", e.errorCode)
            }
            assertEquals(1, lockedTold)

            // A share's owner locked theirs: typed too, but this sign-in isn't the one locked.
            server.enqueue(MockResponse().setResponseCode(423).setBody("""{"error":"${OwnKeyText.LOCKED_SHARE}","code":"locked_share"}"""))
            try {
                api.medications()
                fail("A locked area isn't an empty list")
            } catch (e: LockedException) {
                assertTrue(e.share)
            }
            assertEquals(1, lockedTold)

            // Something else's 423 (a proxy's page) is only an error.
            server.enqueue(MockResponse().setResponseCode(423).setBody("<html>Locked</html>"))
            try {
                api.medications()
                fail()
            } catch (e: LockedException) {
                fail("Not the server's own lock")
            } catch (e: com.health.app.net.ServerException) {
                assertEquals(423, e.code)
            }
            assertEquals(1, lockedTold)
        } finally {
            server.shutdown()
        }
    }
}
