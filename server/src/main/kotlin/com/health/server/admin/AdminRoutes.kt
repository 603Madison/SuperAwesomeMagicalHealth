package com.health.server.admin

import com.health.server.ApiError
import com.health.server.OidcSettings
import com.health.server.ServerConfig
import com.health.server.ServerSettings
import com.health.server.Services
import com.health.api.Role
import com.health.api.User
import com.health.server.auth.OrchestratorTickets
import com.health.server.auth.redirectUri
import com.health.server.auth.requireAdmin
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.health.api.AccessKind
import com.health.server.auth.onHttps
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("samh.admin")

@Serializable
data class NewUser(val username: String, val displayName: String = "", val password: String, val role: Role = Role.USER)

@Serializable
data class UserChange(val displayName: String? = null, val role: Role? = null, val disabled: Boolean? = null)

/** An admin's new (temporary) password for someone; [clearTwoFactor] also turns their two-factor off, which they're told. */
@Serializable
data class PasswordReset(val password: String, val clearTwoFactor: Boolean = false)

@Serializable
data class AdminSettings(
    val settings: ServerSettings,
    val oidcClientSecretSet: Boolean,
    /** The address to register with the identity provider as the redirect URI. */
    val redirectUri: String,
    /** Whether a USDA FoodData Central API key is saved (it's never sent back). */
    val usdaApiKeySet: Boolean = false,
    /** The medical records apps whose client secret is saved (secrets are never sent back). */
    val recordSecretsSet: List<com.health.api.RecordProvider> = emptyList(),
    /** The address to register with Epic and athenahealth as the app's redirect URI. */
    val recordsRedirectUri: String = "",
    /** The JWK Set URL to register with Epic: this server's public keys. */
    val recordsJwksUrl: String = "",
    /** The JWK Set URL for Epic's non-production (test) systems: Epic wants a different one. */
    val recordsTestJwksUrl: String = "",
    /** The keys published there (never the keys themselves); empty until the first is needed. */
    val recordKeys: List<com.health.server.records.RecordKeyInfo> = emptyList(),
    /** Where an insurer's API is, to choose from (Anthem's sandbox and production): its `fhirBaseUrl`. */
    val recordPresets: List<com.health.server.records.RecordPreset> = emptyList(),
    /** Settings fixed by environment variables, which win at every start. */
    val fromEnvironment: List<String>,
    val version: String,
    /** `SAMH_ALLOW_HTTP` is on: plain HTTP from anywhere (development and tests only). */
    val allowHttpForDevelopment: Boolean = false,
    /** Whether this request reached the server over HTTPS (directly or through a trusted proxy). */
    val requestOverHttps: Boolean = false,
    /** What to say beside "Take plain HTTP from home-network addresses" before it's turned on. */
    val plainHttpRisk: String = com.health.server.security.Transport.HOME_NETWORK_RISK,
    /**
     * Plain HTTP that HTTPS only would turn away: "Some requests reached this server over plain HTTP
     * (last: …, from a home-network/outside address)", and "Ready to turn on" after a day without.
     */
    val plainHttp: com.health.api.PlainHttpStatus? = null,
)

@Serializable
data class SettingsChange(
    val settings: ServerSettings,
    /** Null keeps the saved secret; empty removes it. */
    val oidcClientSecret: String? = null,
    /** Null keeps the saved key; empty removes it. */
    val usdaApiKey: String? = null,
    /** Medical records apps' client secrets to change: an empty one removes it; one left out is kept. */
    val recordSecrets: Map<com.health.api.RecordProvider, String> = emptyMap(),
)

@Serializable
data class OidcTest(val ok: Boolean, val message: String)

@Serializable
data class OrchestratorCheck(val url: String = "")

fun Route.adminRoutes(services: Services) {
    route("/api/admin") {
        route("/users") {
            get {
                call.requireAdmin(services)
                call.respond(services.users.list())
            }
            post {
                call.requireAdmin(services)
                val request = call.receive<NewUser>()
                call.respond(services.users.create(request.username, request.displayName, request.role, request.password, byAdmin = true))
            }
            route("/{id}") {
                patch {
                    val admin = call.requireAdmin(services)
                    val id = call.parameters["id"].orEmpty()
                    val change = call.receive<UserChange>()
                    if (id == admin.id && (change.role == Role.USER || change.disabled == true)) {
                        throw ApiError.badRequest("You can't demote or turn off your own account")
                    }
                    val wasDisabled = services.users.byId(id)?.disabled
                    val updated = services.users.update(id, change.displayName, change.role, change.disabled)
                    if (updated.disabled) {
                        services.sessions.revokeAll(updated.id)
                        if (wasDisabled == false) services.access.record(updated.id, AccessKind.SIGN_OUT, "An admin turned your account off, which signed you out everywhere", attention = true)
                    }
                    call.respond(updated)
                }
                delete {
                    val admin = call.requireAdmin(services)
                    val id = call.parameters["id"].orEmpty()
                    if (id == admin.id) throw ApiError.badRequest("You can't delete your own account")
                    services.users.delete(id)
                    // The account's rows go with it; its photos' files are in the data folder.
                    services.photos.deleteAll(id)
                    call.respond(mapOf("ok" to true))
                }
                post("/password") {
                    val admin = call.requireAdmin(services)
                    val id = call.parameters["id"].orEmpty()
                    val user: User = services.users.byId(id) ?: throw ApiError.notFound("No such user")
                    if (user.oidc && !user.hasPassword) throw ApiError.badRequest("${user.username} signs in through single sign-on")
                    val reset = call.receive<PasswordReset>()
                    services.users.setPassword(id, reset.password, byAdmin = true)
                    services.sessions.revokeAll(id)
                    // An admin can turn someone's two-factor off with the reset (a lost phone), never read it.
                    val cleared = reset.clearTwoFactor && user.twoFactor
                    if (cleared) services.twoFactor.clear(id, byAdmin = true)
                    log.info("{} set a new password for {}{}", admin.username, user.username, if (cleared) " and turned their two-factor sign-in off" else "")
                    services.access.record(
                        id, AccessKind.PASSWORD_CHANGED,
                        "An admin set a new password for you" + (if (cleared) " and turned your two-factor sign-in off" else "") + ", which signed you out everywhere",
                        attention = true,
                    )
                    call.respond(services.users.byId(id)!!)
                }
                delete("/sessions") {
                    call.requireAdmin(services)
                    val id = call.parameters["id"].orEmpty()
                    services.sessions.revokeAll(id)
                    if (services.users.byId(id) != null) services.access.record(id, AccessKind.SIGN_OUT, "An admin signed you out everywhere", attention = true)
                    call.respond(mapOf("ok" to true))
                }
            }
        }

        get("/settings") {
            call.requireAdmin(services)
            call.respond(adminSettings(services, call))
        }

        put("/settings") {
            call.requireAdmin(services)
            val change = call.receive<SettingsChange>()
            val next = validated(change.settings)
            // The saved client secret only goes to the identity provider it was given for: a new one needs it again.
            val before = services.settings.get().oidc
            val moved = before.issuer.isNotBlank() && before.issuer.trimEnd('/') != next.oidc.issuer.trimEnd('/')
            if (moved && change.oidcClientSecret == null && services.settings.oidcClientSecret().isNotEmpty()) {
                throw ApiError.badRequest("Enter the client secret again for the new identity provider")
            }
            // HTTPS only is turned on only from a page the server sees as HTTPS: otherwise it would lock this admin out.
            if (next.httpsOnly == com.health.api.HttpsOnly.ON && services.settings.get().httpsOnly != com.health.api.HttpsOnly.ON && !call.onHttps(services)) {
                throw ApiError.conflict(com.health.server.security.Transport.WOULD_LOCK_OUT)
            }
            val idleBefore = services.settings.get().maxIdleSignOut
            services.settings.update { next }
            // A new longest automatic sign-out applies to browsers already signed in, too.
            if (next.maxIdleSignOut != idleBefore) services.security.applyIdleToAll()
            change.oidcClientSecret?.let { services.settings.setOidcClientSecret(it.trim()) }
            change.usdaApiKey?.let { services.settings.setUsdaApiKey(it.trim()) }
            change.recordSecrets.forEach { (provider, secret) -> services.settings.setRecordSecret(provider, secret.trim()) }
            call.respond(adminSettings(services, call))
        }

        // Admin › Medical records' "Make a new key": the one before stops signing but stays published a while.
        post("/records/keys") {
            call.requireAdmin(services)
            call.respond(services.medicalRecords.keys.rotate())
        }

        post("/oidc/test") {
            call.requireAdmin(services)
            val oidc = call.receive<OidcSettings>()
            val result = try {
                val discovery = services.oidc.discover(oidc.issuer)
                OidcTest(true, "Found ${discovery.issuer}. Register this redirect URI with it: ${redirectUri(services, call)}")
            } catch (e: ApiError) {
                OidcTest(false, e.message ?: "Couldn't reach the provider")
            }
            call.respond(result)
        }

        // Admin › Server's "Test" beside the orchestrator's address: does it answer, and publish keys?
        post("/orchestrator/test") {
            call.requireAdmin(services)
            val url = orchestratorAddress(call.receive<OrchestratorCheck>().url)
            val result = when {
                url.isEmpty() -> OidcTest(false, "Enter the orchestrator's address first")
                else -> try {
                    OidcTest(true, services.orchestrator.check(url))
                } catch (e: OrchestratorTickets.Refused) {
                    OidcTest(false, e.message ?: "No orchestrator answered there")
                }
            }
            call.respond(result)
        }
    }
}

/** The orchestrator's address as it's kept: trimmed, no slash at the end, a web address or nothing. */
private fun orchestratorAddress(raw: String): String {
    val url = raw.trim().trimEnd('/')
    if (url.isNotEmpty() && !url.startsWith("https://") && !url.startsWith("http://")) {
        throw ApiError.badRequest("The orchestrator's address must start with https:// (or http://)")
    }
    return url
}

private suspend fun adminSettings(services: Services, call: io.ktor.server.application.ApplicationCall) = AdminSettings(
    settings = services.settings.get(),
    oidcClientSecretSet = services.settings.oidcClientSecret().isNotEmpty(),
    redirectUri = redirectUri(services, call),
    usdaApiKeySet = services.settings.usdaApiKey().isNotEmpty(),
    recordSecretsSet = com.health.api.RecordProvider.entries.filter { services.settings.recordSecret(it).isNotEmpty() },
    recordsRedirectUri = "${com.health.server.auth.publicBase(services, call)}${com.health.server.records.RecordsService.CALLBACK_PATH}",
    recordsJwksUrl = "${com.health.server.auth.publicBase(services, call)}${com.health.server.records.RecordsService.JWKS_PATH}",
    recordsTestJwksUrl = "${com.health.server.auth.publicBase(services, call)}${com.health.server.records.RecordsService.TEST_JWKS_PATH}",
    recordKeys = services.medicalRecords.keys.list(),
    recordPresets = com.health.server.records.RecordsService.PRESETS,
    fromEnvironment = services.config.overrides.keys.filter { it in ServerConfig.OVERRIDES }.sorted(),
    version = Services.version,
    allowHttpForDevelopment = services.config.allowHttp,
    requestOverHttps = call.onHttps(services),
    plainHttp = services.transport.status(),
)

private fun validated(settings: ServerSettings): ServerSettings {
    val publicUrl = settings.publicUrl.trim().trimEnd('/')
    if (publicUrl.isNotEmpty() && !publicUrl.startsWith("https://") && !publicUrl.startsWith("http://")) {
        throw ApiError.badRequest("The public address must start with https:// (or http://)")
    }
    val orchestratorUrl = orchestratorAddress(settings.orchestratorUrl)
    val oidc = settings.oidc
    if (oidc.enabled && (oidc.issuer.isBlank() || oidc.clientId.isBlank())) {
        throw ApiError.badRequest("Single sign-on needs the issuer address and client ID")
    }
    if (oidc.issuer.isNotBlank() && !oidc.issuer.trim().startsWith("https://") && !oidc.issuer.trim().startsWith("http://")) {
        throw ApiError.badRequest("The issuer must be a web address")
    }
    // An insurer's address: https, as it's compared (no slash at the end); needed to turn it on.
    val anthem = settings.records.anthem.let { it.copy(clientId = it.clientId.trim(), fhirBaseUrl = it.fhirBaseUrl.trim().trimEnd('/')) }
    if (anthem.fhirBaseUrl.isNotEmpty() && (!anthem.fhirBaseUrl.startsWith("https://") || anthem.fhirBaseUrl.toHttpUrlOrNull() == null)) {
        throw ApiError.badRequest("Anthem's address must be a web address starting with https://")
    }
    if (anthem.enabled && anthem.fhirBaseUrl.isEmpty()) throw ApiError.badRequest("Choose Anthem's address: the sandbox or production")
    return settings.copy(
        records = settings.records.copy(anthem = anthem),
        maxIdleSignOut = settings.maxIdleSignOut?.takeIf { it != com.health.api.IdleSignOut.OFF },
        crisisResources = settings.crisisResources.map { r ->
            r.copy(name = r.name.trim().take(120), contact = r.contact.trim().take(200), region = r.region?.trim()?.take(120)?.ifBlank { null },
                url = r.url?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.take(300), note = r.note?.trim()?.take(300)?.ifBlank { null })
        }.filter { it.name.isNotEmpty() && it.contact.isNotEmpty() }.take(40),
        serverName = settings.serverName.trim().take(80).ifBlank { "SuperAwesomeMagicalHealth" },
        publicUrl = publicUrl,
        orchestratorUrl = orchestratorUrl,
        oidc = oidc.copy(
            issuer = oidc.issuer.trim(),
            clientId = oidc.clientId.trim(),
            buttonLabel = oidc.buttonLabel.trim().take(60).ifBlank { "Sign in with single sign-on" },
            usernameClaim = oidc.usernameClaim.trim().ifBlank { "preferred_username" },
            groupsClaim = oidc.groupsClaim.trim().ifBlank { "groups" },
            userGroup = oidc.userGroup.trim(),
            adminGroup = oidc.adminGroup.trim(),
        ),
    )
}
