package com.health.server.keys

import com.health.api.OwnKeyConfirm
import com.health.api.OwnKeyUnlock
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.Principal
import com.health.server.auth.principal
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/** Security › Lock my data with my own key (docs/API.md, "Your own key"). Never through a share. */
fun Route.keyRoutes(services: Services) {
    suspend fun ApplicationCall.own(): Principal {
        if (request.headers[com.health.server.care.SharedView.HEADER] != null) throw ApiError.forbidden("You're viewing someone else's data")
        return principal(services) ?: throw ApiError.unauthorized()
    }

    route("/api/keys") {
        get {
            val p = call.own()
            call.respond(services.keys.status(call, p.user))
        }
        // A new key (or recovery key): shown once; nothing is saved until /confirm.
        post("/start") {
            call.respond(services.keys.start(call.own()))
        }
        post("/confirm") {
            val p = call.own()
            call.respond(services.keys.confirm(call, p, call.receive<OwnKeyConfirm>()))
        }
        post("/off") {
            val p = call.own()
            call.respond(services.keys.turnOff(call, p))
        }
        // This sign-in, locked, unlocked with the recovery key.
        post("/unlock") {
            val p = call.own()
            call.respond(services.keys.unlock(call, p, call.receive<OwnKeyUnlock>().recoveryKey))
        }
        // A waiting sign-in given the key from this one, or turned away (signed out).
        post("/devices/{id}/approve") {
            val p = call.own()
            services.keys.approve(call, p, call.parameters["id"].orEmpty())
            call.respond(services.keys.status(call, p.user))
        }
        delete("/devices/{id}") {
            val p = call.own()
            services.keys.turnAway(call, p, call.parameters["id"].orEmpty())
            call.respond(services.keys.status(call, p.user))
        }
        // The offer after the first-run notice, put away (it's in Security from then on).
        post("/offer") {
            val p = call.own()
            services.keys.offered(p.user.id)
            call.respond(mapOf("ok" to true))
        }
    }
}
