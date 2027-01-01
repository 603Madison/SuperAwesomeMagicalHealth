package com.health.server.auth

import com.health.server.ApiError
import com.health.server.Services
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import com.health.api.AppCodeRequest
import com.health.api.AppCodeResponse
import com.health.api.AppTokenRequest
import com.health.api.AuthConfig
import com.health.api.ConnectorLink
import com.health.api.ConnectorRequest
import com.health.api.LoginRequest
import com.health.api.Me
import com.health.api.OidcButton
import com.health.api.OrchestratorSignIn
import com.health.api.PasskeySignIn
import com.health.api.PasskeySignInStart
import com.health.api.PasskeyText
import com.health.server.OidcSettings
import com.health.api.Role
import com.health.api.SessionKind
import com.health.api.SignedIn
import com.health.api.User
import com.health.api.AccessKind
import com.health.api.SecondStep
import com.health.api.SecondStepNeeded
import com.health.api.SecondStepRequest
import com.health.api.SignInMethod
import com.health.server.security.WRONG_CODE
import com.health.server.security.passwordResetRoutes
import com.health.server.security.where
import com.health.server.security.wrongCode
import com.health.server.security.wrongPassword
import io.ktor.http.HttpStatusCode
import org.slf4j.LoggerFactory

@Serializable
data class ProfileUpdate(val displayName: String)

@Serializable
data class PasswordChange(val current: String, val new: String)

private val log = LoggerFactory.getLogger("samh.auth")

private const val OIDC_STATE_COOKIE = "samh_oidc"

fun Route.authRoutes(services: Services) {
    // Password resets: an admin starts one, the person finishes it (security/PasswordResets.kt).
    passwordResetRoutes(services)
    // A code shown on a flip phone, approved in a browser (DeviceRoutes.kt).
    deviceRoutes(services) { call, user, deviceName -> signIn(services, call, user, app = true, deviceName, SignInMethod.APP_APPROVAL) }

    route("/api/auth") {
        get("/config") {
            val settings = services.settings.get()
            val oidc = settings.oidc
            val localLogin = settings.localLogin || !oidc.enabled
            call.respond(
                AuthConfig(
                    serverName = settings.serverName,
                    version = Services.version,
                    localLogin = localLogin,
                    oidc = if (oidc.enabled && oidc.issuer.isNotBlank() && oidc.clientId.isNotBlank()) OidcButton(oidc.buttonLabel) else null,
                    orchestrator = settings.orchestratorUrl.isNotBlank(),
                    // Passkeys stand in for local passwords: offered where those are.
                    passkeyRpId = if (localLogin) services.passkeys.party(call)?.rpId else null,
                ),
            )
        }

        // Passkeys (security/Passkeys.kt): what the authenticator is asked to sign, then its answer
        // in place of the password and the code.
        post("/passkey/options") {
            val request = runCatching { call.receive<PasskeySignInStart>() }.getOrDefault(PasskeySignInStart())
            val user = request.username?.trim()?.takeIf { it.isNotEmpty() }?.let { services.users.byUsername(it) }
            call.respond(services.passkeys.signInOptions(call, user))
        }

        post("/passkey") {
            val request = call.receive<PasskeySignIn>()
            val (user, passkey) = services.passkeys.signIn(call, request.token, request.credential)
            val settings = services.settings.get()
            if (!settings.localLogin && settings.oidc.enabled && !user.breakGlass) {
                throw ApiError.forbidden("Sign in with ${settings.oidc.buttonLabel.removePrefix("Sign in with ")} instead")
            }
            call.respond(signIn(services, call, user, request.app, request.deviceName, SignInMethod.PASSKEY, detail = "\"${passkey.name}\""))
        }

        post("/login") {
            // Behind a reverse proxy that isn't trusted, everyone is one address: one person's wrong
            // passwords would then slow down everyone's sign-in. Said once, in the server's log.
            if (!services.config.trustProxy && call.request.headers["X-Forwarded-For"] != null && proxyWarned.compareAndSet(false, true)) {
                org.slf4j.LoggerFactory.getLogger("samh.auth").warn("Requests come through a reverse proxy, but SAMH_TRUST_PROXY isn't set: everyone looks like one address, so sign-in limits are shared. Set SAMH_TRUST_PROXY=true (and publish the port on 127.0.0.1 only).")
            }
            val request = call.receive<LoginRequest>()
            val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
            val account = "user:${request.username.trim().lowercase()}"
            val attempt = services.throttle.check(address, account)
            val user = services.users.checkPassword(request.username, request.password) ?: run {
                // The account's own history notes it (when there's such an account), one entry a day for each address.
                services.users.byUsername(request.username)?.let { call.wrongPassword(services, it.id) }
                throw ApiError.unauthorized("Wrong username or password")
            }
            services.throttle.succeeded(address, account, attempt)
            if (user.disabled) throw ApiError.forbidden("This account is turned off")
            val settings = services.settings.get()
            if (!settings.localLogin && settings.oidc.enabled && !user.breakGlass) {
                throw ApiError.forbidden("Sign in with ${settings.oidc.buttonLabel.removePrefix("Sign in with ")} instead")
            }
            // Two-factor asked of everyone, and this person's second factor is a passkey (no authenticator
            // app): the password alone isn't enough. A reset after losing it lets them set one up instead.
            if (!user.twoFactor && !user.twoFactorSetupDue && settings.requireTwoFactor && services.passkeys.has(user.id)) {
                throw ApiError(HttpStatusCode.Unauthorized, PasskeyText.NEEDED, "passkey_needed")
            }
            // Two-factor on: no sign-in yet, only a short-lived token for the code (POST /api/auth/login/code).
            if (user.twoFactor) {
                val (token, expiresAt) = services.pending.startSecondStep(user.id, request.app, request.deviceName)
                return@post call.respond(HttpStatusCode.Unauthorized, SecondStepNeeded(SECOND_STEP_TEXT, SecondStep(token, expiresAt)))
            }
            call.respond(signIn(services, call, user, request.app, request.deviceName, SignInMethod.PASSWORD))
        }

        // The second step: the code from the authenticator app (or a recovery code), then the sign-in.
        post("/login/code") {
            val request = call.receive<SecondStepRequest>()
            val step = services.pending.secondStep(request.token) ?: throw ApiError.unauthorized(SECOND_STEP_EXPIRED)
            val user = services.users.byId(step.userId)?.takeIf { !it.disabled } ?: throw ApiError.unauthorized(SECOND_STEP_EXPIRED)
            val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
            val account = "code:${user.id}"
            val attempt = services.codeThrottle.check(address, account)
            val method = services.twoFactor.verify(user.id, request.code) ?: run {
                services.pending.secondStepWrong(request.token)
                call.wrongCode(services, user.id)
                throw ApiError.badRequest(WRONG_CODE)
            }
            services.codeThrottle.succeeded(address, account, attempt)
            // Used once: a second request with the same token signs nobody in.
            services.pending.finishSecondStep(request.token) ?: throw ApiError.unauthorized(SECOND_STEP_EXPIRED)
            if (method == SignInMethod.RECOVERY_CODE) {
                val left = services.twoFactor.recoveryLeft(user.id)
                services.access.record(
                    user.id, AccessKind.RECOVERY_CODE_USED, "A recovery code was used to sign in ($left left)", call.where(services), method, attention = true,
                )
            }
            call.respond(signIn(services, call, user, step.app, step.deviceName, method))
        }

        post("/logout") {
            // "Bearer" in any case, as signing in reads it: otherwise "bearer …" would sign out nothing.
            val token = call.request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
                ?: call.request.cookies[SESSION_COOKIE]
            // Checks the CSRF header for cookie sign-ins; a sign-in still waiting for a new password or two-factor can sign out too.
            val principal = call.principal(services)
            token?.let { services.sessions.revokeToken(it) }
            principal?.let { services.security.ended(it.user.id, it.session, "You signed out", call.where(services)) }
            call.response.cookies.append(call.clearedSessionCookie(call.onHttps(services)))
            call.respond(mapOf("ok" to true))
        }

        // The browser goes to the identity provider…
        get("/oidc/start") {
            val settings = services.settings.get()
            if (!settings.oidc.enabled) throw ApiError.notFound("Single sign-on isn't set up")
            val returnTo = safeReturn(call.request.queryParameters["return"])
            val discovery = services.oidc.discover(settings.oidc.issuer)
            val (state, pending) = services.pending.startOidc(returnTo)
            call.response.cookies.append(
                Cookie(
                    OIDC_STATE_COOKIE, state, CookieEncoding.RAW, maxAge = 600, path = "/api/auth/oidc",
                    secure = call.onHttps(services), httpOnly = true, extensions = mapOf("SameSite" to "Lax"),
                ),
            )
            call.respondRedirect(
                services.oidc.authorizationUrl(discovery, settings.oidc, redirectUri(services, call), state, pending.nonce, pending.verifier),
            )
        }

        // …and comes back here.
        get("/oidc/callback") {
            val params = call.request.queryParameters
            val state = params["state"].orEmpty()
            call.response.cookies.append(
                Cookie(
                    OIDC_STATE_COOKIE, "", CookieEncoding.RAW, maxAge = 0, path = "/api/auth/oidc",
                    secure = call.onHttps(services), httpOnly = true, extensions = mapOf("SameSite" to "Lax"),
                ),
            )
            fun fail(message: String) = "/login?error=${message.encodeURLParameter()}"
            // The state must match the cookie set when this browser started, so nobody can sign
            // someone else's browser in to their own account.
            val pending = if (state.isNotEmpty() && call.request.cookies[OIDC_STATE_COOKIE] == state) services.pending.finishOidc(state) else null
            if (pending == null) return@get call.respondRedirect(fail("That sign-in expired or came from another browser. Try again."))
            params["error"]?.let { error ->
                return@get call.respondRedirect(fail(params["error_description"] ?: "The identity provider said: $error"))
            }
            val code = params["code"] ?: return@get call.respondRedirect(fail("The identity provider sent no sign-in code"))
            val target = try {
                val user = oidcUser(services, call, code, pending)
                val (token, _) = services.security.startSession(user, SessionKind.WEB, deviceName(call), call, SignInMethod.SSO)
                call.response.cookies.append(call.sessionCookie(token, SessionStore.WEB_LIFETIME_MS / 1000, call.onHttps(services)))
                pending.returnTo
            } catch (e: ApiError) {
                log.warn("Single sign-on failed: {}", e.message)
                fail(e.message ?: "Sign-in failed")
            }
            call.respondRedirect(target)
        }

        // The app's sign-in: the person signs in to the web page in a browser tab the app opened,
        // agrees, and the page hands the app a one-time code for the app's own token.
        post("/app/code") {
            val principal = call.principal(services) ?: throw ApiError.unauthorized()
            if (!principal.viaCookie) throw ApiError.forbidden("Approve the app from a browser")
            // A browser that must still choose a password or set up two-factor can't hand the app a
            // sign-in that skips those steps (the app's sign-in would be a full one).
            if (principal.user.mustChangePassword) throw ApiError.forbidden(CHOOSE_PASSWORD)
            if (twoFactorSetupRequired(services, principal)) throw ApiError.forbidden(SET_UP_TWO_FACTOR)
            val challenge = call.receive<AppCodeRequest>().challenge
            if (!challenge.matches(Regex("[A-Za-z0-9_-]{43}"))) throw ApiError.badRequest("That isn't a PKCE challenge")
            val code = services.pending.issueAppCode(principal.user.id, challenge)
            // A browser with the person's own key hands it to the app's new sign-in (in memory, for minutes).
            services.keys.holdForAppCode(code, principal.user.id)
            call.respond(AppCodeResponse(code))
        }

        post("/app/token") {
            val request = call.receive<AppTokenRequest>()
            val userId = services.pending.redeemAppCode(request.code, request.verifier)
                ?: throw ApiError.unauthorized("That sign-in code expired; sign in again")
            val user = services.users.byId(userId)?.takeIf { !it.disabled } ?: throw ApiError.unauthorized("This account is turned off")
            call.respond(services.keys.withHeld(request.code, user.id) { signIn(services, call, user, app = true, request.deviceName, SignInMethod.APP_APPROVAL) })
        }

        // An app on a device signed in to SuperAwesomeMagicalOrchestrator: the agent there gave it a
        // short-lived signed ticket, and it's signed in here as the same person (docs/API.md).
        post("/orchestrator") {
            val settings = services.settings.get()
            if (settings.orchestratorUrl.isBlank()) throw ApiError.notFound("No orchestrator is set up")
            val request = call.receive<OrchestratorSignIn>()
            // Refused tickets count against the address like wrong passwords (one that works is taken back).
            val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
            val account = "orchestrator:$address"
            val attempt = services.throttle.check(address, account)
            val (user, claims) = try {
                val claims = services.orchestrator.verify(
                    request.ticket, settings.orchestratorUrl, listOfNotNull(settings.publicUrl.takeIf { it.isNotBlank() }, requestBase(call)), ORCHESTRATOR_APP,
                )
                orchestratorUser(services, claims) to claims
            } catch (e: OrchestratorTickets.Refused) {
                // The reason says what was wrong with the ticket or the account, never the ticket itself.
                log.warn("A sign-in through the orchestrator was refused: {}", e.message)
                throw ApiError.unauthorized("That sign-in didn't work here. Sign in the usual way.")
            }
            services.throttle.succeeded(address, account, attempt)
            call.respond(signIn(services, call, user, app = true, claims.deviceName.ifBlank { request.deviceName.trim().take(64) }, SignInMethod.ORCHESTRATOR))
        }
    }

    route("/api/me") {
        get {
            val principal = call.principal(services) ?: throw ApiError.unauthorized()
            val showDisclaimer = services.security.disclaimer(principal.user.id).show
            call.respond(
                Me(
                    principal.user.copy(ownKey = services.vault.personal(principal.user.id)), principal.session,
                    showDisclaimer = showDisclaimer,
                    twoFactorSetupRequired = twoFactorSetupRequired(services, principal),
                    ownKey = services.vault.state(principal.user.id),
                    locked = !services.keys.unlocked(call, principal.user.id),
                    // Offered once, after the first-run notice.
                    offerOwnKey = !showDisclaimer && services.keys.offer(principal.user),
                ),
            )
        }
        patch {
            val user = call.requireUser(services)
            call.respond(services.users.update(user.id, displayName = call.receive<ProfileUpdate>().displayName))
        }
        post("/password") {
            val principal = call.principal(services) ?: throw ApiError.unauthorized()
            val change = call.receive<PasswordChange>()
            val address = "ip:${clientAddress(call.request.local.remoteAddress, call.request.headers, services.config)}"
            val account = "user:${principal.user.username.lowercase()}"
            if (!principal.user.hasPassword) throw ApiError.badRequest("This account signs in through single sign-on")
            val attempt = services.throttle.check(address, account)
            if (services.users.checkPassword(principal.user.username, change.current) == null) {
                throw ApiError.badRequest("The current password is wrong")
            }
            services.throttle.succeeded(address, account, attempt)
            services.users.setPassword(principal.user.id, change.new)
            // Signs out everywhere else.
            val others = services.sessions.list(principal.user.id).filter { it.id != principal.session.id }
            others.forEach { services.sessions.revoke(principal.user.id, it.id) }
            val signedOut = others.count { it.kind == SessionKind.WEB || it.kind == SessionKind.APP }
            services.access.record(
                principal.user.id, AccessKind.PASSWORD_CHANGED,
                "You changed your password" + if (signedOut > 0) " (and signed out everywhere else)" else "",
                call.where(services), session = principal.session,
            )
            call.respond(mapOf("ok" to true))
        }
        get("/sessions") {
            val principal = call.principal(services) ?: throw ApiError.unauthorized()
            call.respond(services.sessions.list(principal.user.id, principal.session.id))
        }
        // A link for an AI connector (MCP, see mcp/Mcp.kt): shown once; listed, and revoked, with
        // the account's devices.
        post("/connectors") {
            val user = call.requireUser(services)
            val request = runCatching { call.receive<ConnectorRequest>() }.getOrDefault(ConnectorRequest())
            // Admins manage accounts and never read anyone's data: no link reads another account.
            if (request.allAccounts) throw ApiError.badRequest("A link only ever reads your own account. Admins can't make one that reads other people's.")
            val (kind, name) = when {
                request.allowLogging -> SessionKind.MCP_WRITE to "AI connector (can log)"
                else -> SessionKind.MCP to "AI connector"
            }
            // Sensitive modules only for the person's own links, and only the ones they chose.
            val scope = request.modules.filter { it.sensitive }.toSet()
            val label = name + scope.takeIf { it.isNotEmpty() }?.joinToString(", ", " + ") { it.label }.orEmpty()
            val linkName = request.name.trim().take(80).ifBlank { label }
            val token = services.sessions.create(user.id, kind, linkName, scope)
            services.access.record(user.id, AccessKind.KEY_MADE, "You made the AI connector link \"$linkName\"", call.where(services), session = call.resolvedPrincipal()?.session)
            call.respond(ConnectorLink("${publicBase(services, call)}/mcp/$token", token))
        }
        delete("/sessions/{id}") {
            val user = call.requireUser(services)
            val id = call.parameters["id"].orEmpty()
            val session = services.sessions.get(user.id, id)
            if (!services.sessions.revoke(user.id, id)) throw ApiError.notFound()
            session?.let {
                val signIn = it.kind == SessionKind.WEB || it.kind == SessionKind.APP
                services.security.ended(user.id, it, if (signIn) "You signed out ${it.name}" else "You removed \"${it.name}\"", call.where(services))
            }
            call.respond(mapOf("ok" to true))
        }
    }
}

/** The sign-in itself, once every step is done ([method] says which): a token for the app, a cookie for a browser. */
private suspend fun signIn(services: Services, call: ApplicationCall, user: User, app: Boolean, deviceName: String, method: SignInMethod, detail: String? = null): SignedIn {
    return if (app) {
        val (token, setupFirst) = services.security.startSession(user, SessionKind.APP, deviceName.ifBlank { "SuperAwesomeMagicalHealth app" }, call, method, detail)
        SignedIn(user, token, twoFactorSetupRequired = setupFirst)
    } else {
        val (token, setupFirst) = services.security.startSession(user, SessionKind.WEB, deviceName(call), call, method, detail)
        call.response.cookies.append(call.sessionCookie(token, SessionStore.WEB_LIFETIME_MS / 1000, call.onHttps(services)))
        SignedIn(user, twoFactorSetupRequired = setupFirst)
    }
}

/** Said with the second step, also to apps that don't know about it yet. */
const val SECOND_STEP_TEXT = "Enter the 6-digit code from your authenticator app. If this app doesn't ask for one, update it."

/** Said when the second step's token has expired or was used up: back to the password. */
const val SECOND_STEP_EXPIRED = "That sign-in timed out. Enter your password again."

/** Finds or makes the account for the person the provider signed in. */
private suspend fun oidcUser(services: Services, call: ApplicationCall, code: String, pending: PendingLogins.OidcState): User {
    val settings = services.settings.get().oidc
    val discovery = services.oidc.discover(settings.issuer)
    val identity = services.oidc.signIn(
        discovery, settings, services.settings.oidcClientSecret(), code, redirectUri(services, call), pending.verifier, pending.nonce,
    )
    return ssoAccount(services, settings, identity, "single sign-on")
}

/**
 * Whose account [identity] is, by this server's single sign-on rules: only the allowed group, the
 * role from the admin group, the account already tied to that subject, or a new one where that's
 * on. The same whether the identity provider said so itself or the orchestrator's ticket did ([via]).
 */
private suspend fun ssoAccount(services: Services, settings: OidcSettings, identity: OidcIdentity, via: String): User {
    if (settings.userGroup.isNotBlank() && settings.userGroup !in identity.groups && settings.adminGroup !in identity.groups) {
        throw ApiError.forbidden("Your account isn't in the group allowed to use this server (${settings.userGroup})")
    }
    val role = when {
        settings.adminGroup.isBlank() -> null
        settings.adminGroup in identity.groups -> Role.ADMIN
        else -> Role.USER
    }
    val existing = services.users.byOidc(identity.issuer, identity.subject)
    if (existing != null) {
        if (existing.disabled) throw ApiError.forbidden("This account is turned off")
        return if (role != null && role != existing.role) services.users.update(existing.id, role = role) else existing
    }
    if (!settings.autoCreateUsers) throw ApiError.forbidden("There's no account for you on this server yet; ask an admin")
    val user = services.users.create(
        username = services.users.freeUsername(identity.username),
        displayName = identity.displayName,
        role = role ?: Role.USER,
        oidcIssuer = identity.issuer,
        oidcSubject = identity.subject,
    )
    log.info("Created account {} for {} from {}", user.username, identity.username, via)
    return user
}

/** This app's name in the orchestrator's list of the family's apps, and in its tickets. */
private const val ORCHESTRATOR_APP = "health"

/**
 * Whose account a checked ticket is for, or [OrchestratorTickets.Refused] with why nobody's:
 * 1. the ticket says who they are at the identity provider, and it's this server's own provider:
 *    the same account, and the same rules, as signing in through it here ([ssoAccount]);
 * 2. otherwise the account with the ticket's username, if it's an ordinary one;
 * 3. otherwise nobody. Never the break-glass admin, and never an account that's turned off.
 */
private suspend fun orchestratorUser(services: Services, claims: OrchestratorTickets.Claims): User {
    val oidc = services.settings.get().oidc
    val subject = claims.oidcSubject
    val who = "${claims.username} (${claims.subject} on the orchestrator)"
    if (subject != null && oidc.enabled && oidc.clientId.isNotBlank() && OrchestratorTickets.sameProvider(claims.oidcIssuer, oidc.issuer)) {
        // Authentik gives each application its own issuer address and the person one subject in all
        // of them: the account is the one under this server's issuer.
        val identity = OidcIdentity(oidc.issuer.trim(), subject, claims.username, claims.displayName, claims.email, claims.groups)
        return try {
            ssoAccount(services, oidc, identity, "the orchestrator")
        } catch (e: ApiError) {
            throw OrchestratorTickets.Refused("$who: ${e.message}")
        }
    }
    val user = services.users.byUsername(claims.username)
    val why = when {
        user == null -> "there's no account for them on this server yet"
        user.breakGlass -> "the break-glass admin never signs in this way"
        user.disabled -> "their account is turned off"
        user.oidc -> "their account here belongs to an identity provider the ticket doesn't name"
        else -> return user
    }
    throw OrchestratorTickets.Refused("$who: $why")
}

/** The address the identity provider sends people back to; the admin page shows it to register. */
suspend fun redirectUri(services: Services, call: ApplicationCall): String = "${publicBase(services, call)}/api/auth/oidc/callback"

suspend fun publicBase(services: Services, call: ApplicationCall): String =
    services.settings.get().publicUrl.trimEnd('/').takeIf { it.isNotBlank() } ?: requestBase(call)

/** The address this request came to (the proxy's word for it, where one is trusted). */
fun requestBase(call: ApplicationCall): String {
    val origin = call.request.origin
    val defaultPort = (origin.scheme == "https" && origin.serverPort == 443) || (origin.scheme == "http" && origin.serverPort == 80)
    return "${origin.scheme}://${origin.serverHost}${if (defaultPort) "" else ":${origin.serverPort}"}"
}

/** Only places on this server: never another site (an open redirect). */
/** A path on this site to go back to after signing in: never another site ("//x", "/\\x"), and no spaces, tabs or other controls a browser might drop. */
internal fun safeReturn(path: String?): String =
    path?.takeIf { p ->
        p.startsWith("/") && (p.length == 1 || (p[1] != '/' && p[1] != '\\')) && p.none { it.code < 0x21 || it.code == 0x7F } && p.length <= 2000
    } ?: "/"

/** "Firefox on Windows" and the like, to tell sign-ins apart. */
fun deviceName(call: ApplicationCall): String {
    val agent = call.request.header(HttpHeaders.UserAgent).orEmpty()
    val browser = when {
        "Edg/" in agent -> "Edge"
        "OPR/" in agent -> "Opera"
        "Firefox/" in agent -> "Firefox"
        "Chrome/" in agent -> "Chrome"
        "Safari/" in agent -> "Safari"
        else -> "Browser"
    }
    val system = when {
        "Windows" in agent -> "Windows"
        "Android" in agent -> "Android"
        "iPhone" in agent || "iPad" in agent -> "iOS"
        "Mac OS" in agent -> "macOS"
        "CrOS" in agent -> "ChromeOS"
        "Linux" in agent -> "Linux"
        else -> null
    }
    return if (system != null) "$browser on $system" else browser
}

/** Whether the untrusted-proxy warning has been logged yet. */
private val proxyWarned = java.util.concurrent.atomic.AtomicBoolean(false)
