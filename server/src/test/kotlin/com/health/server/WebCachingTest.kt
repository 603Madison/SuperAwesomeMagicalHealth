package com.health.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the web app's files and the API's answers travel: compressed where it helps, kept where they never change. */
class WebCachingTest {
    private val chunk = "/assets/app-Bx7f3k2Q.js"
    private fun fixture(name: String) = javaClass.getResourceAsStream("/webtest$name")!!.readBytes()

    @Test
    fun `hashed files are kept for good and sent as the build's Brotli or gzip copy, the page always checked`() = testApplication {
        application {
            compression()
            routing { webApp("webtest") }
        }
        val br = client.get(chunk) { header(HttpHeaders.AcceptEncoding, "gzip, deflate, br") }
        assertEquals(HttpStatusCode.OK, br.status)
        assertEquals("br", br.headers[HttpHeaders.ContentEncoding])
        assertEquals("public, max-age=31536000, immutable", br.headers[HttpHeaders.CacheControl])
        // A cache between keeps each encoding apart.
        assertEquals(listOf("Accept-Encoding"), br.headers.getAll(HttpHeaders.Vary))
        assertArrayEquals(fixture("$chunk.br"), br.bodyAsBytes())

        val gz = client.get(chunk) { header(HttpHeaders.AcceptEncoding, "gzip") }
        assertEquals("gzip", gz.headers[HttpHeaders.ContentEncoding])
        assertArrayEquals(fixture("$chunk.gz"), gz.bodyAsBytes())

        val plain = client.get(chunk)
        assertNull(plain.headers[HttpHeaders.ContentEncoding])
        assertArrayEquals(fixture(chunk), plain.bodyAsBytes())

        // The page (and an address the app handles itself) is checked each time, so a new build shows at once.
        for (page in listOf("/", "/body")) {
            val r = client.get(page) { header(HttpHeaders.AcceptEncoding, "br") }
            assertEquals(HttpStatusCode.OK, r.status)
            assertEquals("no-cache", r.headers[HttpHeaders.CacheControl])
            assertTrue(r.headers[HttpHeaders.ContentType]!!.startsWith("text/html"))
        }
    }

    @Test
    fun `JSON is compressed, and what's compressed already isn't again`() = testApplication {
        val json = "[" + (1..400).joinToString(",") { """{"t":$it,"v":${it % 90}}""" } + "]"
        val noise = ByteArray(8192) { (it * 31 % 251).toByte() }
        application {
            compression()
            routing {
                get("/json") { call.respondText(json, ContentType.Application.Json) }
                get("/photo") { call.respondBytes(noise, ContentType.Image.JPEG) }
                get("/zip") { call.respondBytes(noise, ContentType.Application.Zip) }
                get("/pdf") { call.respondBytes(noise, ContentType.Application.Pdf) }
                get("/audio") { call.respondBytes(noise, ContentType.Audio.MPEG) }
            }
        }
        val r = client.get("/json") { header(HttpHeaders.AcceptEncoding, "gzip") }
        assertEquals("gzip", r.headers[HttpHeaders.ContentEncoding])
        assertTrue(r.bodyAsBytes().size < json.length / 3)
        for (path in listOf("/photo", "/zip", "/pdf", "/audio")) {
            val bin = client.get(path) { header(HttpHeaders.AcceptEncoding, "gzip") }
            assertNull(path, bin.headers[HttpHeaders.ContentEncoding])
            assertArrayEquals(path, noise, bin.bodyAsBytes())
        }
    }

    @Test
    fun `the meditations are asked for again by their tag, and not sent when unchanged`() = serverTest { _ ->
        val admin = adminBrowser()
        val first = admin.get("/api/meditations")
        assertEquals(HttpStatusCode.OK, first.status)
        val tag = first.headers[HttpHeaders.ETag]!!
        assertEquals("private, no-cache", first.headers[HttpHeaders.CacheControl])
        val again = admin.get("/api/meditations") { header(HttpHeaders.IfNoneMatch, tag) }
        assertEquals(HttpStatusCode.NotModified, again.status)
        assertEquals(0, again.bodyAsBytes().size)
        assertEquals(HttpStatusCode.OK, admin.get("/api/meditations") { header(HttpHeaders.IfNoneMatch, "W/\"older\"") }.status)
        // Still only for someone signed in.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/meditations") { header(HttpHeaders.IfNoneMatch, tag) }.status)
    }
}
