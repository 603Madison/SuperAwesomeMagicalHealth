package com.health.server.health

import com.health.api.CheckIn
import com.health.server.security.noteAccess
import com.health.api.DeviceChoices
import com.health.api.FitImportResult
import com.health.api.IngestBatch
import com.health.api.MeasurementInput
import com.health.api.Module
import com.health.api.Metric
import com.health.api.Profile
import com.health.api.Sample
import com.health.api.SessionKind
import com.health.api.SleepSession
import com.health.api.UploadKey
import com.health.api.UploadKeyRequest
import com.health.api.Workout
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.principal
import com.health.server.auth.publicBase
import com.health.server.auth.requireUser
import com.health.server.care.viewScope
import com.health.server.insights.DayService
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.toByteArray
import kotlinx.serialization.Serializable

@Serializable
data class DeviceRename(val name: String)

/** Profile, days and trends, and the records people enter by hand. */
fun Route.healthRoutes(services: Services) {
    route("/api/profile") {
        get {
            val user = call.requireUser(services)
            val profile = services.profiles.get(user.id)
            call.respond(call.viewScope?.let { com.health.server.care.SharedView.limit(profile, it.modules) } ?: profile)
        }
        put {
            val user = call.requireUser(services)
            val before = services.profiles.get(user.id)
            val saved = services.profiles.put(user.id, call.receive<Profile>())
            // A new time zone moves every day's edges; anything else changes only scores and targets.
            if (saved.timezone != before.timezone) services.days.changedAll(user.id)
            call.respond(saved)
        }
    }

    get("/api/day/{date}") {
        val user = call.requireUser(services)
        // Pregnancy's nutrient targets would tell a viewer who doesn't see the cycle.
        val summary = services.days.summary(user.id, call.parameters["date"].orEmpty(), pregnancy = call.viewScope?.let { Module.CYCLE in it.modules } ?: true)
        // Someone viewing shared data sees only the features shared with them; health alerts are the person's own.
        val scope = call.viewScope
        if (scope != null) return@get call.respond(com.health.server.care.SharedView.limit(summary, scope.modules))
        val today = services.profiles.days(user.id).today(services.clock()).toString()
        val alerts = if (summary.date == today) com.health.server.keys.lockedOr(emptyList()) { services.alerts.insights(user.id) } else emptyList()
        call.respond(if (alerts.isEmpty()) summary else summary.copy(insights = alerts + summary.insights))
    }

    get("/api/trends") {
        val user = call.requireUser(services)
        val q = call.request.queryParameters
        val days = services.profiles.days(user.id)
        val trends = services.days.trends(
            user.id,
            q["from"]?.let { days.parse(it, services.clock()) },
            q["to"]?.let { days.parse(it, services.clock()) },
            q["days"]?.toIntOrNull(),
            pregnancy = call.viewScope?.let { Module.CYCLE in it.modules } ?: true,
        )
        call.respond(
            call.viewScope?.let { v ->
                trends.copy(days = trends.days.map { com.health.server.care.SharedView.limit(it, v.modules) }, nutritionTarget = trends.nutritionTarget.takeIf { Module.NUTRITION in v.modules })
            } ?: trends,
        )
    }

    get("/api/series") {
        val user = call.requireUser(services)
        val q = call.request.queryParameters
        val metric = q["metric"]?.let { runCatching { Metric.valueOf(it) }.getOrNull() } ?: throw ApiError.badRequest("Which metric?")
        val to = q["to"]?.toLongOrNull() ?: services.clock()
        val from = q["from"]?.toLongOrNull() ?: (to - DAY_MS)
        if (to <= from || to - from > 400 * DAY_MS) throw ApiError.badRequest("A series covers up to 400 days")
        call.respond(services.days.series(user.id, metric, from, to, q["points"]?.toIntOrNull()?.coerceIn(10, 5000) ?: 400))
    }

    route("/api/measurements") {
        get {
            val user = call.requireUser(services)
            val q = call.request.queryParameters
            val metric = q["metric"]?.let { runCatching { Metric.valueOf(it) }.getOrNull() } ?: Metric.WEIGHT
            val days = (q["days"]?.toIntOrNull() ?: 365).coerceIn(1, 3650)
            val now = services.clock()
            call.respond(services.records.samples(user.id, now - days * DAY_MS, now + DAY_MS, listOf(metric)).map { it.toApi() }.reversed())
        }
        post {
            val user = call.requireUser(services)
            val input = call.receive<MeasurementInput>()
            if (input.metric.aggregation == com.health.api.Aggregation.SUM) throw ApiError.badRequest("Steps and calories come from devices or workouts")
            call.respond(services.ingest.manualSample(user.id, Sample(input.metric, input.at ?: services.clock(), value = input.value)))
        }
        delete("/{id}") {
            val user = call.requireUser(services)
            services.ingest.deleteSample(user.id, call.parameters["id"]?.toLongOrNull() ?: throw ApiError.notFound())
            call.respond(mapOf("ok" to true))
        }
    }

    route("/api/workouts") {
        get {
            val user = call.requireUser(services)
            val days = (call.request.queryParameters["days"]?.toIntOrNull() ?: 30).coerceIn(1, 3650)
            val now = services.clock()
            call.respond(services.records.workouts(user.id, now - days * DAY_MS, now + DAY_MS))
        }
        post {
            val user = call.requireUser(services)
            call.respond(services.ingest.manualWorkout(user.id, call.receive<Workout>().copy(id = null)))
        }
        put("/{id}") {
            val user = call.requireUser(services)
            call.respond(services.ingest.manualWorkout(user.id, call.receive<Workout>().copy(id = call.parameters["id"])))
        }
        delete("/{id}") {
            val user = call.requireUser(services)
            services.ingest.deleteWorkout(user.id, call.parameters["id"].orEmpty())
            call.respond(mapOf("ok" to true))
        }
    }

    route("/api/sleep") {
        get {
            val user = call.requireUser(services)
            val days = (call.request.queryParameters["days"]?.toIntOrNull() ?: 30).coerceIn(1, 3650)
            val now = services.clock()
            val from = now - days * DAY_MS
            val sessions = services.records.sleep(user.id, from, now + DAY_MS)
            call.respond(DayService.nights(services.records, user.id, sessions.reversed(), from - DAY_MS, now + DAY_MS))
        }
        post {
            val user = call.requireUser(services)
            call.respond(services.ingest.manualSleep(user.id, call.receive<SleepSession>()))
        }
        delete("/{id}") {
            val user = call.requireUser(services)
            services.ingest.deleteSleep(user.id, call.parameters["id"].orEmpty())
            call.respond(mapOf("ok" to true))
        }
    }

    route("/api/checkins/{date}") {
        get {
            val user = call.requireUser(services)
            val date = services.profiles.days(user.id).parse(call.parameters["date"].orEmpty(), services.clock())
            call.respond(services.checkIns.get(user.id, date))
        }
        put {
            val user = call.requireUser(services)
            val date = services.profiles.days(user.id).parse(call.parameters["date"].orEmpty(), services.clock())
            call.respond(services.checkIns.put(user.id, date, call.receive<CheckIn>()))
        }
    }
}

/** Devices, upload keys, and data coming in from them. */
fun Route.deviceRoutes(services: Services) {
    // Health alerts. Never shared (see SharedView).
    route("/api/alerts") {
        get {
            val user = call.requireUser(services)
            call.respond(services.alerts.list(user.id, call.request.queryParameters["days"]?.toIntOrNull() ?: 30))
        }
        put("/settings") {
            val user = call.requireUser(services)
            call.respond(services.alerts.putSettings(user.id, call.receive<com.health.api.AlertSettings>()))
        }
        // What the person's answers taught the illness check, let go: each sign back as it started.
        delete("/tuning") {
            val user = call.requireUser(services)
            services.alerts.resetTuning(user.id)
            call.respond(services.alerts.list(user.id, call.request.queryParameters["days"]?.toIntOrNull() ?: 30))
        }
        post("/seen") {
            services.alerts.seen(call.requireUser(services).id, null)
            call.respond(mapOf("ok" to true))
        }
        post("/{id}/seen") {
            services.alerts.seen(call.requireUser(services).id, call.parameters["id"].orEmpty())
            call.respond(mapOf("ok" to true))
        }
        post("/{id}/dismiss") {
            val user = call.requireUser(services)
            val answer = call.receive<com.health.api.AlertDismiss>()
            call.respond(services.alerts.dismiss(user.id, call.parameters["id"].orEmpty(), answer.feedback, answer.illness))
        }
    }
    // Likely body temperature: an estimate from the ring and the person's thermometer readings (shared only with Sleep and Vitals both).
    route("/api/temperature/likely") {
        get {
            val user = call.requireUser(services)
            val q = call.request.queryParameters
            call.respond(services.likelyTemperature.get(user.id, q["hours"]?.toIntOrNull() ?: 24, q["device"], call.viewScope))
        }
        put {
            val user = call.requireUser(services)
            call.respond(services.likelyTemperature.set(user.id, call.receive<com.health.api.LikelyTemperatureInput>()))
        }
    }
    // The last day or so as recorded, from one device or all of them. Never shared (see SharedView).
    get("/api/recent") {
        val user = call.requireUser(services)
        val hours = call.request.queryParameters["hours"]?.toIntOrNull() ?: 24
        call.respond(services.recent.recent(user.id, hours, call.request.queryParameters["device"]))
    }
    route("/api/devices") {
        get {
            val user = call.requireUser(services)
            call.respond(services.devices.list(user.id))
        }
        // Two devices side by side, night by night. Never shared (see SharedView).
        get("/compare") {
            val user = call.requireUser(services)
            val q = call.request.queryParameters
            val days = q["days"]?.toIntOrNull() ?: com.health.server.health.CompareService.DEFAULT_DAYS
            call.respond(services.compare.compare(user.id, q["a"], q["b"], days))
        }
        // Which device to use for a reading (none: combine them). Never shared (see SharedView).
        get("/choices") {
            val user = call.requireUser(services)
            call.respond(services.deviceChoices.get(user.id))
        }
        put("/choices") {
            val user = call.requireUser(services)
            call.respond(services.deviceChoices.put(user.id, call.receive<DeviceChoices>()))
        }
        patch("/{id}") {
            val user = call.requireUser(services)
            val renamed = services.devices.rename(user.id, call.parameters["id"].orEmpty(), call.receive<DeviceRename>().name)
            // Days name the devices behind their combined numbers (and a name can say it's a ring): work them out again.
            services.days.changedAll(user.id)
            call.respond(renamed)
        }
        delete("/{id}") {
            val user = call.requireUser(services)
            val id = call.parameters["id"].orEmpty()
            services.devices.delete(user.id, id)
            services.deviceChoices.deviceDeleted(user.id, id)
            services.ingest.deviceDeleted(user.id)
            call.respond(mapOf("ok" to true))
        }
        post("/upload-keys") {
            val user = call.requireUser(services)
            val name = runCatching { call.receive<UploadKeyRequest>() }.getOrDefault(UploadKeyRequest()).name.trim().take(80).ifBlank { "Upload key" }
            val token = services.sessions.create(user.id, SessionKind.UPLOAD, name)
            call.noteAccess(services, user.id, com.health.api.AccessKind.KEY_MADE, "You made the upload key \"$name\"")
            val id = com.health.server.auth.SessionStore.idOf(token)
            call.respond(UploadKey(id, name, token, "${publicBase(services, call)}/api/ingest"))
        }
    }

    post("/api/ingest") {
        val user = call.principal(services, allowUpload = true)?.user ?: throw ApiError.unauthorized()
        call.respond(services.ingest.ingest(user.id, call.receiveBatch()))
    }

    post("/api/import/fit") {
        val user = call.principal(services, allowUpload = true)?.user ?: throw ApiError.unauthorized()
        val files = mutableListOf<Pair<String, ByteArray>>()
        var total = 0L
        call.receiveMultipart(formFieldLimit = MAX_FIT_BYTES).forEachPart { part ->
            try {
                if (part is PartData.FileItem) {
                    val bytes = part.provider().toByteArray()
                    total += bytes.size
                    if (bytes.size > MAX_FIT_BYTES || total > MAX_UPLOAD_BYTES) throw ApiError.badRequest("Upload at most 100 MB of FIT files at a time")
                    if (files.size >= 500) throw ApiError.badRequest("Upload at most 500 files at a time")
                    files += (part.originalFileName ?: "file.fit") to bytes
                }
            } finally {
                part.dispose()
            }
        }
        val result: FitImportResult = services.fit.import(user.id, files)
        call.respond(result)
    }
}

/**
 * A batch of device data: plain JSON, or gzipped JSON (`Content-Encoding: gzip`, docs/API.md
 * "Sending device data"), which the phone sends where the server says it takes it (`features` in
 * `/api/health`), as on a satellite link. Unpacked here only, a stream at a time, and never past
 * [MAX_INGEST_UNPACKED]: a small body that would unpack to gigabytes is refused (413) when it gets
 * there, not unpacked whole first. Any other encoding is refused (415).
 */
private suspend fun io.ktor.server.application.ApplicationCall.receiveBatch(): IngestBatch {
    val encoding = request.headers[io.ktor.http.HttpHeaders.ContentEncoding]?.trim()?.lowercase()
    if (encoding.isNullOrEmpty() || encoding == "identity") return receive<IngestBatch>()
    if (encoding != "gzip") throw ApiError(io.ktor.http.HttpStatusCode.UnsupportedMediaType, "Send device data as JSON, or gzipped JSON")
    val packed = receive<ByteArray>()
    val json = try {
        unpackGzip(packed, MAX_INGEST_UNPACKED)
    } catch (e: java.io.IOException) {
        throw ApiError.badRequest("That gzipped batch couldn't be unpacked")
    } ?: throw io.ktor.server.plugins.PayloadTooLargeException(MAX_INGEST_UNPACKED)
    return try {
        com.health.api.ApiJson.decodeFromString(IngestBatch.serializer(), json)
    } catch (e: kotlinx.serialization.SerializationException) {
        throw ApiError.badRequest("That request isn't right: ${e.message?.substringBefore('\n')}")
    } catch (e: IllegalArgumentException) {
        throw ApiError.badRequest("That request isn't right")
    }
}

/** [packed] gunzipped as UTF-8 text, or null when it would be more than [max] bytes. */
internal fun unpackGzip(packed: ByteArray, max: Long): String? {
    val out = java.io.ByteArrayOutputStream()
    java.util.zip.GZIPInputStream(packed.inputStream()).use { input ->
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > max) return null
            out.write(buffer, 0, n)
        }
    }
    return out.toString(Charsets.UTF_8)
}

/** The most a gzipped batch may unpack to: what a plain one may be. */
const val MAX_INGEST_UNPACKED = 32L * 1024 * 1024

private const val DAY_MS = 24L * 3600 * 1000
private const val MAX_FIT_BYTES = 25L * 1024 * 1024
private const val MAX_UPLOAD_BYTES = 100L * 1024 * 1024
