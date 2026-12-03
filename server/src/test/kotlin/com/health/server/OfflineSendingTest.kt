package com.health.server

import com.health.api.ApiJson
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Sample
import com.health.server.platform.Idempotency
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * What the phone's offline outbox leans on: a change sent again with the same Idempotency-Key is
 * done once, and device data may come gzipped (as on a satellite link), unpacked with a cap.
 */
class OfflineSendingTest {
    private val date = "2026-11-20"

    private suspend fun ApplicationTestBuilder.appToken(): String =
        createClient { }.post("/api/auth/login") { json("""{"username":"admin","password":"break-glass-pw","app":true,"deviceName":"Pixel"}""") }.obj().str("token")

    private suspend fun ApplicationTestBuilder.water(token: String, key: String?, ml: Int = 250) = createClient { }.post("/api/water") {
        bearerAuth(token)
        key?.let { header(Idempotency.HEADER, it) }
        json("""{"date":"$date","ml":$ml}""")
    }

    private suspend fun ApplicationTestBuilder.waterCount(token: String): Int =
        createClient { }.get("/api/food/$date") { bearerAuth(token) }.obj()["water"]!!.jsonArray.size

    @Test
    fun `a change sent again with the same key is done once, and answered as done`() = serverTest { services ->
        val token = appToken()
        val key = "a1b2c3d4e5f6a7b8c9d0e1f2"
        val first = water(token, key)
        assertEquals(HttpStatusCode.OK, first.status)
        assertNull(first.headers[Idempotency.REPLAYED])
        // The answer was lost (a timeout, the link dropped): the outbox sends it again, twice.
        repeat(2) {
            val again = water(token, key)
            assertEquals(HttpStatusCode.OK, again.status)
            assertEquals("true", again.headers[Idempotency.REPLAYED])
        }
        assertEquals(1, waterCount(token))
        // Another key is another change; no key is as ever.
        water(token, "f".repeat(20))
        water(token, null)
        water(token, null)
        assertEquals(4, waterCount(token))
        // Only the key is kept, never what was sent.
        val columns = services.db.tx { query("PRAGMA table_info(idempotency_keys)") { it.string("name") } }
        assertEquals(listOf("user_id", "key", "state", "created_at"), columns)
    }

    @Test
    fun `a failed change lets its key go, and a bad key is refused`() = serverTest {
        val token = appToken()
        val key = "retry-after-a-failure-1"
        // Refused as wrong (a negative amount): the key isn't kept, so the fixed change can use it.
        val wrong = water(token, key, ml = -5)
        assertTrue(wrong.status.value in 400..499)
        assertEquals(HttpStatusCode.OK, water(token, key).status)
        assertEquals(1, waterCount(token))
        assertEquals(HttpStatusCode.BadRequest, water(token, "short").status)
        assertEquals(HttpStatusCode.BadRequest, water(token, "has spaces in it, not allowed").status)
    }

    @Test
    fun `one still being done is answered 409 in progress, and a stale one can be done again`() = serverTest { services ->
        val token = appToken()
        val admin = runBlocking { services.users.byUsername("admin")!! }
        val key = "being-done-elsewhere-01"
        val now = services.clock()
        assertEquals(Idempotency.Claim.Start, runBlocking { Idempotency.claim(services, admin.id, key, now) })
        val busy = water(token, key)
        assertEquals(HttpStatusCode.Conflict, busy.status)
        assertEquals(Idempotency.IN_PROGRESS, busy.obj().str("code"))
        assertEquals(0, waterCount(token))
        // Cut short (the server stopped mid-way): after a while it's done again.
        assertEquals(Idempotency.Claim.Start, runBlocking { Idempotency.claim(services, admin.id, key, now + Idempotency.STALE_MS) })
        runBlocking { Idempotency.finish(services, admin.id, key, 200) }
        assertEquals(Idempotency.Claim.Done(200), runBlocking { Idempotency.claim(services, admin.id, key, now + Idempotency.STALE_MS + 1) })
        // Kept a week.
        runBlocking { Idempotency.trim(services, now + Idempotency.KEEP_MS + Idempotency.STALE_MS + 1) }
        assertEquals(Idempotency.Claim.Start, runBlocking { Idempotency.claim(services, admin.id, key, now + Idempotency.KEEP_MS + Idempotency.STALE_MS + 2) })
    }

    private fun gzip(text: String): ByteArray = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()

    @Test
    fun `device data may come gzipped, and the server says it takes it`() = serverTest {
        val token = appToken()
        val features = createClient { }.get("/api/health").obj()["features"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("gzip-ingest" in features && "idempotency" in features)
        val at = 1_795_000_000_000L
        val batch = IngestBatch(
            DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:01", "Ring"),
            samples = (0 until 120).map { Sample(Metric.HEART_RATE, at + it * 60_000L, value = 60.0 + it % 7) },
        )
        val json = ApiJson.encodeToString(IngestBatch.serializer(), batch)
        val packed = gzip(json)
        assertTrue(packed.size * 3 < json.length)
        val sent = createClient { }.post("/api/ingest") {
            bearerAuth(token)
            header(HttpHeaders.ContentEncoding, "gzip")
            contentType(ContentType.Application.Json)
            setBody(packed)
        }
        assertEquals(sent.bodyAsText(), HttpStatusCode.OK, sent.status)
        assertEquals(120, sent.obj()["samples"]!!.jsonPrimitive.int)
        // Plain JSON as ever.
        val plain = createClient { }.post("/api/ingest") { bearerAuth(token); json(json) }
        assertEquals(HttpStatusCode.OK, plain.status)
        // Another encoding: refused, not misread.
        val br = createClient { }.post("/api/ingest") {
            bearerAuth(token)
            header(HttpHeaders.ContentEncoding, "br")
            contentType(ContentType.Application.Json)
            setBody(packed)
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, br.status)
        // Not gzip at all.
        val broken = createClient { }.post("/api/ingest") {
            bearerAuth(token)
            header(HttpHeaders.ContentEncoding, "gzip")
            contentType(ContentType.Application.Json)
            setBody(json.toByteArray())
        }
        assertEquals(HttpStatusCode.BadRequest, broken.status)
    }

    @Test
    fun `a small gzip that unpacks past the cap is refused when it gets there`() {
        // 40 MB of spaces packs to a few dozen KB.
        val bomb = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { z -> val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }; repeat(40) { z.write(chunk) } }
        }.toByteArray()
        assertTrue(bomb.size < 200_000)
        assertNull(com.health.server.health.unpackGzip(bomb, com.health.server.health.MAX_INGEST_UNPACKED))
        assertEquals("hello", com.health.server.health.unpackGzip(gzip("hello"), 10))
        assertNull(com.health.server.health.unpackGzip(gzip("hello, world"), 10))
    }
}
