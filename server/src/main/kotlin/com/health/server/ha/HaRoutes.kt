package com.health.server.ha

import com.health.api.ErrorBody
import com.health.api.HaConfirm
import com.health.api.HaPairRequest
import com.health.api.HaPause
import com.health.api.HaRole
import com.health.api.HaSettingsChange
import com.health.api.HaText
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.publicBase
import com.health.server.auth.requireAdmin
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer

/** What a phone sends back: the highest term it has seen (and the answer's own on every /api answer of a paired server). */
const val TERM_HEADER = "X-SAMH-Term"
const val ROLE_HEADER = "X-SAMH-Role"

/** On a standby, what still takes changes: the other server's requests, Admin › High availability, and signing in and out. */
private fun allowedOnStandby(path: String) =
    path.startsWith("/api/replication/") || path == "/api/admin/ha" || path.startsWith("/api/admin/ha/") || path in SIGN_IN

/** Signing in and out (a sign-in made on a standby lasts there until the next whole copy), and checking a reset link. */
private val SIGN_IN = setOf(
    "/api/auth/login", "/api/auth/login/code", "/api/auth/logout", "/api/auth/app/code", "/api/auth/app/token", "/api/auth/orchestrator", "/api/auth/reset/check",
    "/api/auth/device/start", "/api/auth/device/poll", "/api/auth/device/decide",
)

private val SAFE = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

/**
 * On a paired server: says its role and term on every API answer, hears of a newer term from the
 * apps (checked with the other server before anything is done about it), and on a standby (or a
 * main handing over) refuses changes with 409, code "standby", and where the main is.
 */
fun Application.haGuard(services: Services) {
    intercept(ApplicationCallPipeline.Plugins) {
        val ha = services.ha
        if (ha.role == HaRole.ALONE) return@intercept
        val path = call.request.path()
        if (!path.startsWith("/api/") && !path.startsWith("/mcp")) return@intercept
        call.request.headers[TERM_HEADER]?.toLongOrNull()?.let { if (it > ha.term) ha.heardOfTerm(it) }
        call.response.header(ROLE_HEADER, ha.role.name)
        call.response.header(TERM_HEADER, ha.term.toString())
        if (call.request.httpMethod in SAFE || !ha.readOnly || allowedOnStandby(path)) return@intercept
        val handingOver = ha.role == HaRole.MAIN
        call.respond(
            HttpStatusCode.Conflict,
            ErrorBody(
                if (handingOver) HaText.HANDING_OVER else HaText.STANDBY, "standby",
                main = if (handingOver) ha.local.peerUrl else ha.mainUrl, term = ha.term,
            ),
        )
        finish()
    }
}

/** A request from the other server, checked, answered sealed. */
private suspend fun ApplicationCall.peer(services: Services, block: suspend (HaService.Verified) -> ByteArray) {
    val body = if (request.httpMethod == HttpMethod.Get) ByteArray(0) else receive<ByteArray>()
    val verified = services.ha.verify(request.httpMethod.value, request.uri, { request.headers[it] }, body)
    respondBytes(verified.answer(block(verified)), ContentType.Application.OctetStream)
}

private fun <T> HaService.Verified.decode(serializer: KSerializer<T>): T = PeerJson.decodeFromString(serializer, body.decodeToString())

private fun <T> json(serializer: KSerializer<T>, value: T): ByteArray = PeerJson.encodeToString(serializer, value).toByteArray()

fun Route.haRoutes(services: Services) {
    val ha = services.ha

    // The apps: which server this is, and both addresses (no sign-in; nothing personal).
    get("/api/ha") { call.respond(ha.info()) }

    route("/api/replication") {
        // Before pairing: the key's id (never the key), the versions, the role. No signature.
        get("/hello") { call.respond(ha.hello()) }
        // Pairing, with the one-time code from the main's admin (and proof of the same key).
        post("/pair") {
            val offer = try {
                PeerJson.decodeFromString(PairOffer.serializer(), call.receiveText())
            } catch (e: kotlinx.serialization.SerializationException) {
                throw ApiError.badRequest("That isn't a pairing request")
            }
            call.respond(ha.acceptPairing(offer))
        }

        get("/changes") {
            call.peer(services) {
                val after = call.request.queryParameters["after"]?.toLongOrNull() ?: throw ApiError.badRequest("after?")
                val wait = call.request.queryParameters["wait"]?.toLongOrNull() ?: 0
                json(Changes.serializer(), ha.changes(after, wait, call.request.queryParameters["schema"]?.toIntOrNull(), call.request.queryParameters["version"]))
            }
        }
        post("/heartbeat") { call.peer(services) { v -> json(PeerState.serializer(), ha.heartbeatFrom(v.decode(PeerState.serializer()))) } }
        post("/copy") {
            call.peer(services) {
                val schema = call.request.queryParameters["schema"]?.toIntOrNull()
                if (schema != null && schema != ha.schemaVersion) throw ApiError(HttpStatusCode.Conflict, HaService.versionText(schema, null), "version")
                json(CopyInfo.serializer(), ha.prepareCopy())
            }
        }
        get("/copy/{id}") {
            call.peer(services) {
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0
                val length = call.request.queryParameters["length"]?.toIntOrNull()?.coerceIn(1, HaService.MAX_CHUNK) ?: HaService.MAX_CHUNK
                ha.copyChunk(call.parameters["id"].orEmpty(), offset, length)
            }
        }
        post("/copy/{id}/done") { call.peer(services) { ha.copyDone(call.parameters["id"].orEmpty()); json(Ok.serializer(), Ok()) } }
        get("/files") { call.peer(services) { json(FileList.serializer(), ha.fileList(call.request.queryParameters["prefix"] ?: "photos/")) } }
        get("/file") { call.peer(services) { ha.fileBytes(call.request.queryParameters["path"].orEmpty()) } }
        post("/handover") { call.peer(services) { v -> json(HandoverAnswer.serializer(), ha.handover(v.decode(Handover.serializer()))) } }
        post("/step-down") { call.peer(services) { v -> ha.stepDown(v.decode(StepDown.serializer()), null); json(Ok.serializer(), Ok()) } }
        post("/take-over") {
            call.peer(services) { v ->
                if (ha.role != HaRole.STANDBY) throw ApiError(HttpStatusCode.Conflict, "This server isn't the standby", "not_standby")
                ha.takeOver(v.decode(TakeOver.serializer()).by)
                json(Ok.serializer(), Ok())
            }
        }
        post("/reconcile") { call.peer(services) { v -> json(com.health.api.HaReconcileReport.serializer(), ha.merge(v.decode(Reconcile.serializer()))) } }
        post("/settings") { call.peer(services) { v -> ha.peerSettings(v.decode(PeerSettings.serializer())); json(Ok.serializer(), Ok()) } }
        post("/unpaired") { call.peer(services) { ha.unpair(null, tellPeer = false); json(Ok.serializer(), Ok()) } }
    }

    // Admin › Server › High availability. Each control is the admin's own choice, confirmed, and in the events (and the server's log).
    route("/api/admin/ha") {
        get {
            call.requireAdmin(services)
            call.respond(ha.status())
        }
        post("/pairing-code") {
            val admin = call.requireAdmin(services)
            call.respond(ha.pairingCode(admin.username, publicBase(services, call)))
        }
        post("/pair") {
            val admin = call.requireAdmin(services)
            val request = call.receive<HaPairRequest>()
            ha.pairAsStandby(admin.username, request, publicBase(services, call))
            call.respond(ha.status())
        }
        post("/promote") {
            val admin = call.requireAdmin(services)
            val confirm = call.receive<HaConfirm>()
            if (!confirm.confirm) throw ApiError.badRequest("Confirm first")
            ha.promote(admin.username, force = confirm.force)
            call.respond(ha.status())
        }
        post("/make-standby") {
            val admin = call.requireAdmin(services)
            if (!call.receive<HaConfirm>().confirm) throw ApiError.badRequest("Confirm first")
            ha.makeStandby(admin.username)
            call.respond(ha.status())
        }
        post("/pause") {
            val admin = call.requireAdmin(services)
            ha.setPaused(admin.username, call.receive<HaPause>().paused)
            call.respond(ha.status())
        }
        post("/unpair") {
            val admin = call.requireAdmin(services)
            if (!call.receive<HaConfirm>().confirm) throw ApiError.badRequest("Confirm first")
            ha.unpair(admin.username)
            call.respond(ha.status())
        }
        put("/settings") {
            val admin = call.requireAdmin(services)
            ha.setSettings(admin.username, call.receive<HaSettingsChange>())
            call.respond(ha.status())
        }
    }
}
