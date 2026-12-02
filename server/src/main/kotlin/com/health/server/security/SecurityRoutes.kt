package com.health.server.security

import com.health.api.AccessHistory
import com.health.api.AccessKind
import com.health.api.CodeRequest
import com.health.api.IdleChange
import com.health.api.PasskeyAdd
import com.health.api.PasskeyConfirm
import com.health.api.PasskeyConfirmed
import com.health.api.PasskeyRename
import com.health.api.RecoveryCodes
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.SignedOut
import com.health.api.TwoFactorOff
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.Principal
import com.health.server.auth.clearedSessionCookie
import com.health.server.auth.clientAddress
import com.health.server.auth.onHttps
import com.health.server.auth.principal
import com.health.server.auth.resolvedPrincipal
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("samh.security")

/**
 * The person's own security (docs/API.md, "Security"): two-factor sign-in, their access history,
 * their sign-ins, automatic sign-out and the first-run notice. Only ever the signed-in person's
 * own: never through a share (`X-SAMH-View` is refused: SharedView has no path here), never an
 * admin reading someone else's, never a key or a connector link.
 */
fun Route.securityRoutes(services: Services) {
    route("/api/security") {
        get { call.respond(services.security.overview(call.own(services).user)) }

        get("/history") {
            val user = call.own(services).user
            val days = call.request.queryParameters["days"]?.toIntOrNull()?.coerceIn(1, AccessLog.KEEP_DAYS) ?: 30
            call.respond(AccessHistory(services.access.list(user.id, days), days, AccessLog.KEEP_DAYS))
        }

        // "Was this you?": the browsers and apps signed in, and signing them out.
        route("/sessions") {
            get {
                val principal = call.own(services)
                call.respond(services.sessions.signIns(principal.user.id, principal.session.id))
            }
            delete("/{id}") {
                val principal = call.own(services)
                val id = call.parameters["id"].orEmpty()
                val session = services.sessions.get(principal.user.id, id)?.takeIf { it.kind == SessionKind.WEB || it.kind == SessionKind.APP }
                    ?: throw ApiError.notFound("That sign-in has ended already")
                services.sessions.revoke(principal.user.id, id)
                val current = id == principal.session.id
                services.security.ended(principal.user.id, session, if (current) "You signed out" else "You signed out ${session.name}", call.where(services))
                if (current && principal.viaCookie) call.response.cookies.append(call.clearedSessionCookie(call.onHttps(services)))
                call.respond(SignedOut(1))
            }
            post("/sign-out-others") {
                val principal = call.own(services)
                val ended = services.sessions.revokeOtherSignIns(principal.user.id, principal.session.id)
                if (ended.isNotEmpty()) {
                    services.access.record(
                        principal.user.id, AccessKind.SIGN_OUT,
                        "You signed out everywhere else (${ended.size} ${if (ended.size == 1) "sign-in" else "sign-ins"})",
                        call.where(services), session = principal.session,
                    )
                }
                call.respond(SignedOut(ended.size))
            }
        }

        route("/idle") {
            get { call.respond(services.security.idle(call.own(services).user.id)) }
            put {
                val user = call.own(services).user
                call.respond(services.security.setIdle(user.id, call.receive<IdleChange>().choice))
            }
        }

        // The first-run notice's "Got it": once per person, on whichever app they first sign in on.
        post("/disclaimer") { call.respond(services.security.acknowledgeDisclaimer(call.own(services).user.id)) }

        // Passkeys (security/Passkeys.kt): list, add (after confirming it's them), rename, remove.
        route("/passkeys") {
            get {
                val principal = call.own(services)
                call.respond(services.passkeys.list(principal, call))
            }
            post("/confirm/options") { call.respond(services.passkeys.confirmOptions(call, call.own(services).user)) }
            post("/confirm") {
                val principal = call.own(services)
                call.respond(PasskeyConfirmed(services.passkeys.confirm(call, principal, call.receive<PasskeyConfirm>())))
            }
            post("/options") { call.respond(services.passkeys.addOptions(call, call.own(services))) }
            post {
                val principal = call.own(services)
                call.respond(services.passkeys.add(call, principal, call.receive<PasskeyAdd>()))
            }
            patch("/{id}") {
                val user = call.own(services).user
                call.respond(services.passkeys.rename(user.id, call.parameters["id"].orEmpty(), call.receive<PasskeyRename>().name))
            }
            delete("/{id}") {
                val principal = call.own(services)
                val removed = services.passkeys.remove(principal.user.id, call.parameters["id"].orEmpty())
                services.access.record(
                    principal.user.id, AccessKind.PASSKEY_REMOVED, "You removed the passkey \"${removed.name}\"",
                    call.where(services), session = principal.session, attention = true,
                )
                log.info("A passkey was removed for {}", principal.user.username)
                call.respond(services.passkeys.list(principal, call))
            }
        }

        route("/two-factor") {
            get {
                val user = call.own(services).user
                call.respond(services.twoFactor.status(user, services.settings.get().requireTwoFactor))
            }
            post("/setup") {
                val user = call.own(services).user
                call.respond(services.twoFactor.startSetup(user, services.settings.get().serverName))
            }
            post("/confirm") {
                val principal = call.own(services)
                val user = principal.user
                val code = call.receive<CodeRequest>().code
                // A typo while setting up isn't anyone trying to get in: counted, not in the history.
                val codes = call.checkingCode(services, user.id, record = false) { services.twoFactor.confirm(user, code) }
                services.sessions.twoFactorDone(user.id)
                services.access.record(user.id, AccessKind.TWO_FACTOR_ON, "Two-factor sign-in turned on", call.where(services), session = principal.session)
                log.info("Two-factor sign-in turned on for {}", user.username)
                val now = services.users.byId(user.id)!!
                call.respond(RecoveryCodes(codes, services.twoFactor.status(now, services.settings.get().requireTwoFactor)))
            }
            post("/recovery-codes") {
                val principal = call.own(services)
                val user = principal.user
                val code = call.receive<CodeRequest>().code
                call.checkingCode(services, user.id) { services.twoFactor.verify(user.id, code) ?: throw ApiError.badRequest(WRONG_CODE) }
                val codes = services.twoFactor.newRecoveryCodes(user, services.settings.get().requireTwoFactor)
                services.access.record(user.id, AccessKind.RECOVERY_CODES_MADE, "New recovery codes made (the old ones stopped working)", call.where(services), session = principal.session)
                call.respond(codes)
            }
            post("/off") {
                val principal = call.own(services)
                val user = principal.user
                val request = call.receive<TwoFactorOff>()
                if (!user.twoFactor) throw ApiError.badRequest("Two-factor sign-in is already off")
                val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
                val account = "user:${user.username.lowercase()}"
                val attempt = services.throttle.check(address, account)
                if (services.users.checkPassword(user.username, request.password) == null) throw ApiError.badRequest("The password is wrong")
                services.throttle.succeeded(address, account, attempt)
                call.checkingCode(services, user.id) { services.twoFactor.verify(user.id, request.code) ?: throw ApiError.badRequest(WRONG_CODE) }
                services.twoFactor.clear(user.id)
                services.access.record(user.id, AccessKind.TWO_FACTOR_OFF, "Two-factor sign-in turned off", call.where(services), session = principal.session, attention = true)
                log.info("Two-factor sign-in turned off for {}", user.username)
                // Where the server asks for it, this sign-in sets it up again before anything else.
                if (services.settings.get().requireTwoFactor) services.sessions.needTwoFactor(principal.session.id)
                call.respond(services.twoFactor.status(services.users.byId(user.id)!!, services.settings.get().requireTwoFactor))
            }
        }
    }
}

/**
 * Notes in [userId]'s access history that this request did [what] (an export, a report, a key made,
 * a way out paused), from where and with which sign-in.
 */
suspend fun ApplicationCall.noteAccess(services: Services, userId: String, kind: AccessKind, what: String, attention: Boolean = false) {
    services.access.record(userId, kind, what, where(services), session = resolvedPrincipal()?.session, attention = attention)
}

/** Said for a wrong two-factor code. */
const val WRONG_CODE = "That code isn't right. Try the newest one from your authenticator app, or a recovery code."

/** The signed-in person themself, in a browser or the app: never a share, a key or a link. */
private suspend fun ApplicationCall.own(services: Services): Principal = principal(services) ?: throw ApiError.unauthorized()

/** Runs [check] (which throws a 400 for a wrong code) counted by the code throttle, as sign-in's second step is. */
internal suspend fun <T> ApplicationCall.checkingCode(services: Services, userId: String, record: Boolean = true, check: suspend () -> T): T {
    val address = "ip:${clientAddress(request.local.remoteAddress, request.headers, services.config)}"
    val account = "code:$userId"
    val attempt = services.codeThrottle.check(address, account)
    val result = try {
        check()
    } catch (e: ApiError) {
        if (record && e.status.value == 400) wrongCode(services, userId)
        throw e
    }
    services.codeThrottle.succeeded(address, account, attempt)
    return result
}

/** A wrong two-factor code, in the person's history: one entry a day for each address, counted. */
internal suspend fun ApplicationCall.wrongCode(services: Services, userId: String) {
    val where = where(services)
    services.access.daily(userId, "wrong-code:${where.ip}", AccessKind.SIGN_IN_FAILED, "A wrong two-factor code", where, counted = true, attention = true)
}

/** A wrong password for an account that exists, in its history: one entry a day for each address, counted. */
internal suspend fun ApplicationCall.wrongPassword(services: Services, userId: String) {
    val where = where(services)
    services.access.daily(userId, "wrong-password:${where.ip}", AccessKind.SIGN_IN_FAILED, "A wrong password", where, counted = true, attention = true)
}
