package com.health.server.auth

import com.health.api.DeviceDecision
import com.health.api.DevicePoll
import com.health.api.DevicePollRequest
import com.health.api.DeviceRequest
import com.health.api.DeviceStart
import com.health.api.DeviceStartRequest
import com.health.api.SignedIn
import com.health.api.User
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.util.WindowLimit
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/**
 * Signing in with a code from another device (see [DeviceLogins]), as SuperAwesomeMagicalMusic does.
 * The device starts and asks without being signed in; the person approves on the web app's /link
 * page, in a browser that's signed in fully (its password chosen, two-factor set up where that's
 * asked). Wrong codes count against them like wrong two-factor codes do.
 */
fun Route.deviceRoutes(services: Services, signIn: suspend (ApplicationCall, User, String) -> SignedIn) {
    val starts = WindowLimit(10, 60_000L, services.clock)

    route("/api/auth/device") {
        post("/start") {
            if (!starts.allow(clientAddress(call.request.local.remoteAddress, call.request.headers, services.config))) {
                throw ApiError.tooMany("Too many sign-ins started. Try again in a minute.")
            }
            val name = cleanName(runCatching { call.receive<DeviceStartRequest>() }.getOrDefault(DeviceStartRequest()).deviceName)
            val (deviceCode, pending) = services.deviceLogins.start(name)
            val link = "${publicBase(services, call)}/link"
            val shown = DeviceLogins.display(pending.userCode)
            call.respond(
                DeviceStart(
                    deviceCode = deviceCode,
                    userCode = shown,
                    verificationUri = link,
                    verificationUriComplete = "$link?code=$shown",
                    interval = (DeviceLogins.INTERVAL_MS / 1000).toInt(),
                    expiresIn = (DeviceLogins.TTL_MS / 1000).toInt(),
                ),
            )
        }

        post("/poll") {
            val answer = when (val poll = services.deviceLogins.poll(call.receive<DevicePollRequest>().deviceCode)) {
                DeviceLogins.Poll.Waiting -> DevicePoll("pending")
                is DeviceLogins.Poll.SlowDown -> DevicePoll("slow_down", interval = (poll.intervalMs / 1000).toInt())
                DeviceLogins.Poll.Denied -> DevicePoll("denied", message = "The sign-in was turned down")
                DeviceLogins.Poll.Expired -> DevicePoll("expired", message = "That code expired. Start again for a new one.")
                is DeviceLogins.Poll.Approved -> {
                    val user = services.users.byId(poll.userId)?.takeIf { !it.disabled }
                    if (user == null) {
                        DevicePoll("denied", message = "This account is turned off")
                    } else {
                        // The browser's own key, if it had one in hand, comes along (as with the app's sign-in).
                        val signedIn = services.keys.withHeld(held(poll.userCode), user.id) { signIn(call, user, poll.deviceName) }
                        DevicePoll("approved", user = signedIn.user, token = signedIn.token, twoFactorSetupRequired = signedIn.twoFactorSetupRequired)
                    }
                }
            }
            call.respond(answer)
        }

        // The person approving: what's asking, then yes or no.
        get("/request") {
            val pending = findCounted(services, call, approver(services, call), call.request.queryParameters["code"].orEmpty())
            call.respond(
                DeviceRequest(
                    userCode = DeviceLogins.display(pending.userCode),
                    deviceName = pending.deviceName,
                    expiresIn = ((pending.expiresAt - services.clock()) / 1000).toInt().coerceAtLeast(0),
                ),
            )
        }

        post("/decide") {
            val user = approver(services, call)
            val decision = call.receive<DeviceDecision>()
            val pending = findCounted(services, call, user, decision.userCode)
            // Before it's approved: the device may ask in the same moment.
            if (decision.allow) services.keys.holdForAppCode(held(pending.userCode), user.id)
            if (!services.deviceLogins.decide(pending.userCode, user.id, decision.allow)) {
                throw ApiError.notFound("That code has already been used")
            }
            call.respond(mapOf("ok" to true))
        }
    }
}

/** Under what name the person's own key waits for the device: never an app code (those are longer). */
private fun held(userCode: String) = "device:$userCode"

/** Who's approving: the same rules as handing the app a sign-in (`POST /api/auth/app/code`). */
private suspend fun approver(services: Services, call: ApplicationCall): User {
    val principal = call.principal(services) ?: throw ApiError.unauthorized()
    if (!principal.viaCookie) throw ApiError.forbidden("Approve the device from a browser")
    if (principal.user.mustChangePassword) throw ApiError.forbidden(CHOOSE_PASSWORD)
    if (twoFactorSetupRequired(services, principal)) throw ApiError.forbidden(SET_UP_TWO_FACTOR)
    return principal.user
}

/** The sign-in waiting under [code]; a code that isn't one counts as a wrong guess. */
private fun findCounted(services: Services, call: ApplicationCall, user: User, code: String): DeviceLogins.Pending {
    val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
    val account = "device:${user.id}"
    val attempt = services.codeThrottle.check(address, account)
    val pending = services.deviceLogins.find(code)
        ?: throw ApiError.notFound("No sign-in is waiting for that code. Check it, or start again on the device for a new one.")
    services.codeThrottle.succeeded(address, account, attempt)
    return pending
}

/** The name a device gives itself, fit to show: one line, not too long. */
private fun cleanName(raw: String): String =
    raw.filter { it.code >= 0x20 && it.code != 0x7f }.trim().take(60).ifBlank { "A device" }
