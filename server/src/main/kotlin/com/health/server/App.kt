package com.health.server

import com.health.api.ApiJson
import com.health.api.ErrorBody
import com.health.server.admin.adminRoutes
import com.health.server.admin.adminSecurityRoutes
import com.health.server.auth.authRoutes
import com.health.server.auth.onHttps
import com.health.server.food.foodRoutes
import com.health.server.food.usdaLocalRoutes
import com.health.server.food.shoppingRoutes
import com.health.server.health.deviceRoutes
import com.health.server.health.healthRoutes
import com.health.server.mcp.mcpRoutes
import com.health.server.care.careRoutes
import com.health.server.modules.diaryRoutes
import com.health.server.modules.meditationRoutes
import com.health.server.modules.moduleRoutes
import com.health.server.tracking.trackingRoutes
import com.health.server.platform.platformRoutes
import com.health.server.ai.aiRoutes
import com.health.server.neuro.neuroTransitionRoutes
import com.health.server.platform.layoutRoutes
import com.health.server.platform.feedRoutes
import com.health.server.records.claimsRoutes
import com.health.server.records.recordsRoutes
import com.health.server.security.httpsOnly
import com.health.server.security.securityRoutes
import io.ktor.http.isSuccess
import io.ktor.server.http.content.CompressedFileType
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.deflate
import io.ktor.server.plugins.compression.excludeContentType
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import org.slf4j.event.Level

@Serializable
data class Health(val ok: Boolean, val version: String)

private val log = LoggerFactory.getLogger("samh")

/** The most a request to [path] may send, in bytes. */
fun bodyLimitFor(path: String): Long = when {
    path == "/api/import/fit" -> 101L * 1024 * 1024
    path == "/api/photos" || path == "/api/ai/food-photo" -> com.health.server.photos.Images.MAX_BYTES + 1024L * 1024
    path == "/api/ai/portion" -> 2L * com.health.server.photos.Images.MAX_BYTES + 1024L * 1024
    path == "/api/ingest" -> 32L * 1024 * 1024
    else -> 4L * 1024 * 1024
}

/**
 * Answers compressed where it helps: JSON, text, scripts and styles (gzip, or deflate). Not what's
 * compressed already (recordings, which are also served in byte ranges, photos, zips, PDFs, fonts)
 * nor sealed or other binary files: squeezing them again only costs time. Requests are never
 * unpacked: a compressed request could unpack to gigabytes before anything else looks at it.
 */
fun Application.compression() {
    install(Compression) {
        mode = io.ktor.server.plugins.compression.CompressionConfig.Mode.CompressResponse
        gzip { minimumSize(1024) }
        deflate { minimumSize(1024) }
        excludeContentType(
            ContentType.Audio.Any, ContentType.Video.Any,
            ContentType.Image.JPEG, ContentType.Image.PNG, ContentType.Image.GIF, ContentType("image", "webp"), ContentType("image", "avif"),
            ContentType.Application.Zip, ContentType.Application.GZip, ContentType.Application.Pdf, ContentType.Application.OctetStream,
            ContentType("font", "woff"), ContentType("font", "woff2"), ContentType.MultiPart.Any, ContentType.Text.EventStream,
        )
    }
}

/**
 * The web app's files ([base] on the classpath; `npm run build` in web/). Those under /assets carry
 * a hash of their content in their names, so they're kept for good (`immutable`: not even checked on
 * a reload); the page itself is always checked, so an updated server is picked up at once. Each is
 * sent as the Brotli or gzip copy the build made beside it, where the browser takes one, so nothing
 * is compressed as it's asked for.
 */
fun Route.webApp(base: String = "web") {
    staticResources("/", base) {
        default("index.html")
        preCompressed(CompressedFileType.BROTLI, CompressedFileType.GZIP)
        modify { url, call ->
            call.response.header(HttpHeaders.CacheControl, if (url.path.contains("/assets/")) "public, max-age=31536000, immutable" else "no-cache")
        }
    }
}

/** The server's web app: the API under /api, and the web pages everywhere else. */
fun Application.module(services: Services) {
    install(ContentNegotiation) { json(ApiJson) }
    compression()
    // How much any request may send: a little for most, more for photos, device data and FIT files.
    install(io.ktor.server.plugins.bodylimit.RequestBodyLimit) {
        bodyLimit { call -> bodyLimitFor(call.request.path()) }
    }
    if (services.config.trustProxy) install(XForwardedHeaders)
    // Only HTTPS, before anything else reads the request (security/Transport.kt).
    httpsOnly(services)
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("Referrer-Policy", "same-origin")
        header("X-Frame-Options", "DENY")
        header(
            "Content-Security-Policy",
            "default-src 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; " +
                "script-src 'self'; connect-src 'self'; font-src 'self'; object-src 'none'; " +
                "frame-ancestors 'none'; base-uri 'self'; form-action 'self'",
        )
    }
    // On HTTPS, browsers keep to it for a year (they ignore this header over plain http).
    install(
        io.ktor.server.application.createApplicationPlugin("Hsts") {
            onCall { call -> if (call.onHttps(services)) call.response.header("Strict-Transport-Security", "max-age=31536000") }
        },
    )
    // Health data is never kept in a browser's or a proxy's cache (a shared computer's disk, say).
    install(
        io.ktor.server.application.createApplicationPlugin("NoStoreApi") {
            // At the end, where a route hasn't said otherwise (photos and exports say their own).
            onCallRespond { call, _ ->
                if (call.request.path().startsWith("/api/") && call.response.headers[HttpHeaders.CacheControl] == null) {
                    call.response.header(HttpHeaders.CacheControl, "private, no-store")
                }
            }
        },
    )
    // The access history's part in what routes did (medical records brought up to date: security/Security.kt).
    install(
        io.ktor.server.application.createApplicationPlugin("AccessHistory") {
            onCallRespond { call, _ ->
                val status = call.response.status()
                services.security.afterCall(call, status == null || status.isSuccess())
            }
        },
    )
    install(CallLogging) {
        level = Level.INFO
        // The connector's own requests carry its key in the path, so they're logged by the connector instead.
        filter { call -> call.request.path().startsWith("/api/") && call.request.path() != "/api/health" }
    }
    install(StatusPages) {
        exception<ApiError> { call, error -> call.respond(error.status, ErrorBody(error.message ?: "Error")) }
        exception<io.ktor.server.plugins.PayloadTooLargeException> { call, _ ->
            call.respond(HttpStatusCode.PayloadTooLarge, ErrorBody("That's more than this server takes at once"))
        }
        exception<BadRequestException> { call, error ->
            val cause = generateSequence(error as Throwable) { it.cause }.firstOrNull { it is SerializationException }
            call.respond(HttpStatusCode.BadRequest, ErrorBody(cause?.message?.substringBefore('\n')?.let { "That request isn't right: $it" } ?: "That request isn't right"))
        }
        exception<Throwable> { call, error ->
            // A connection that ended (a closed tab, a phone going out of range) isn't a fault.
            if (error is kotlinx.coroutines.CancellationException) return@exception
            log.error("Failed: ${call.request.path()}", error)
            call.respond(HttpStatusCode.InternalServerError, ErrorBody("Something went wrong on the server"))
        }
    }

    routing {
        get("/api/health") { call.respond(Health(true, Services.version)) }
        authRoutes(services)
        adminRoutes(services)
        adminSecurityRoutes(services)
        healthRoutes(services)
        deviceRoutes(services)
        foodRoutes(services)
        shoppingRoutes(services)
        usdaLocalRoutes(services)
        mcpRoutes(services)
        moduleRoutes(services)
        meditationRoutes(services)
        careRoutes(services)
        diaryRoutes(services)
        trackingRoutes(services)
        platformRoutes(services)
        aiRoutes(services)
        neuroTransitionRoutes(services)
        layoutRoutes(services)
        feedRoutes(services)
        recordsRoutes(services)
        claimsRoutes(services)
        securityRoutes(services)
        route("/api/{...}") {
            handle { call.respond(HttpStatusCode.NotFound, ErrorBody("No such API")) }
        }

        if (Services::class.java.getResource("/web/index.html") != null) {
            webApp()
        } else {
            get("/") {
                call.respondText(
                    "The SuperAwesomeMagicalHealth server is running, but this build has no web app (build web/ first).",
                    ContentType.Text.Plain,
                )
            }
        }
    }
}
