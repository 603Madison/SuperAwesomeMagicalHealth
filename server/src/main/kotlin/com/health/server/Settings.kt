package com.health.server

import com.health.server.db.Database
import com.health.server.util.SecretBox
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Signing in through an OpenID Connect provider such as Authentik. */
@Serializable
data class OidcSettings(
    val enabled: Boolean = false,
    /** e.g. https://auth.example.com/application/o/superawesomemagicalhealth/ */
    val issuer: String = "",
    val clientId: String = "",
    val scopes: String = "openid profile email",
    val buttonLabel: String = "Sign in with Authentik",
    /** The claim holding the username; email and the subject are fallbacks. */
    val usernameClaim: String = "preferred_username",
    val groupsClaim: String = "groups",
    /** Only members of this group may sign in; blank lets in anyone the provider does. */
    val userGroup: String = "",
    /** Members of this group are admins, everyone else a user; blank leaves roles to the admin page. */
    val adminGroup: String = "",
    /** Make an account the first time someone signs in; off means an admin adds people first. */
    val autoCreateUsers: Boolean = true,
)

@Serializable
data class ServerSettings(
    val serverName: String = "SuperAwesomeMagicalHealth",
    /** The address people reach the server at, e.g. https://health.example.com (for sign-in redirects). */
    val publicUrl: String = "",
    /** Whether accounts other than the break-glass admin may sign in with a password. */
    val localLogin: Boolean = true,
    /**
     * SuperAwesomeMagicalOrchestrator's address, e.g. https://orchestrator.example.com: apps on a
     * device signed in there sign in here with its tickets. Blank: none of that exists.
     */
    val orchestratorUrl: String = "",
    /**
     * Also ask Open Food Facts when USDA doesn't know a food (the search terms and barcodes go to
     * openfoodfacts.org). Off for new servers: USDA FoodData Central is the food database.
     */
    val foodDatabase: Boolean = false,
    /** Air pressure for symptom patterns (a rough place goes to the National Weather Service, api.weather.gov). */
    val weather: Boolean = true,
    /** Where people can turn for support, shown in Mind: set them for where your people live. */
    val crisisResources: List<com.health.api.CrisisResource> = com.health.server.modules.MindService.DEFAULT_RESOURCES,
    val oidc: OidcSettings = OidcSettings(),
    /** Mail for weekly digests (the password is set apart, at /api/admin/smtp). */
    val smtp: com.health.server.platform.SmtpSettings = com.health.server.platform.SmtpSettings(),
    /**
     * Let webhooks and Mealie reach addresses on private networks (Home Assistant and Mealie usually
     * live on one). Off on a new server: anyone with an account could otherwise use them to look
     * around the server's home network. Servers that saved it on keep it on.
     */
    val webhooksPrivateNetworks: Boolean = false,
    /** Search USDA FoodData Central for foods once an API key is set (the search terms go to api.nal.usda.gov). */
    val usdaFoods: Boolean = true,
    /** USDA's food list kept on this server instead of asking its online service (food/UsdaLocal.kt). */
    val usdaLocal: UsdaLocalSettings = UsdaLocalSettings(),
    /** Medical records from patient portals: the app registered with each system (secrets are set apart). */
    val records: RecordsSettings = RecordsSettings(),
    /**
     * Ask everyone who signs in with a password to use two-factor: at their next sign-in, those
     * without it set it up before anything else. Off for new servers.
     */
    val requireTwoFactor: Boolean = false,
    /** The longest anyone's automatic sign-out may be (Settings › Security); null: no limit. */
    val maxIdleSignOut: com.health.api.IdleSignOut? = null,
    /**
     * With [httpsOnly] on, still take plain HTTP from home-network addresses (security/Transport.kt
     * says the risk).
     */
    val plainHttpOnHomeNetwork: Boolean = false,
    /**
     * What plain HTTP from the network gets (security/Transport.kt): answered and noted ([com.health.api.HttpsOnly.WARN],
     * every server's to start with), or sent to HTTPS and refused ([com.health.api.HttpsOnly.ON], which Admin only
     * allows from a request that reached the server over HTTPS).
     */
    val httpsOnly: com.health.api.HttpsOnly = com.health.api.HttpsOnly.WARN,
)

/**
 * USDA FoodData Central kept on this server: with [use], searches and scans are answered from the
 * copy in the data folder (`usda-foods.db`) and never leave the server. [packaged] brings US
 * packaged foods too (large; barcodes need them). With [autoUpdate], a newer release is
 * downloaded and swapped in by itself when the monthly check finds one.
 */
@Serializable
data class UsdaLocalSettings(
    val use: Boolean = false,
    val packaged: Boolean = false,
    val autoUpdate: Boolean = false,
)

/**
 * The apps this server registered to read people's medical records from their patient portals:
 * with Epic (fhir.epic.com) and athenahealth (its developer portal); and their claims from an
 * insurer's patient access API (Anthem's, anthem.com/developers). Each proves it's the app with
 * this server's key ([ClientAuth.KEY]) or its client secret, kept sealed apart ([SettingsStore.recordSecret]).
 */
@Serializable
data class RecordsSettings(
    val epic: PortalApp = PortalApp(),
    val athena: PortalApp = PortalApp(),
    /** Anthem's Patient Access API (anthem.com/developers), for claims: its [PortalApp.fhirBaseUrl] is the sandbox's or production's. */
    val anthem: PortalApp = PortalApp(),
) {
    fun of(provider: com.health.api.RecordProvider): PortalApp = when (provider) {
        com.health.api.RecordProvider.EPIC -> epic
        com.health.api.RecordProvider.ATHENA -> athena
        com.health.api.RecordProvider.ANTHEM -> anthem
    }

    /** The systems that are on, with a client ID (and, for an insurer, its address). */
    val providers: List<com.health.api.RecordProvider> get() = com.health.api.RecordProvider.entries.filter {
        of(it).ready && (!it.insurer || of(it).fhirBaseUrl.isNotBlank())
    }
}

/**
 * One registered app: on or off, the client ID the system gave it, and how this server proves it's
 * that app when it asks for access ([auth]; a setup saved before there was a choice is [ClientAuth.SECRET]).
 * [fhirBaseUrl] is only for an insurer, whose one address the admin sets (Epic's come from its list,
 * athenahealth's is fixed): `https://`, with no slash at the end.
 */
@Serializable
data class PortalApp(val enabled: Boolean = false, val clientId: String = "", val auth: ClientAuth = ClientAuth.SECRET, val fhirBaseUrl: String = "") {
    val ready: Boolean get() = enabled && clientId.isNotBlank()
}

/** How a records app proves it's itself to the portal's token endpoint (and its revoking). */
@Serializable
enum class ClientAuth {
    /** The client secret as HTTP Basic when one is saved, else a public client (`client_id` with PKCE alone). */
    SECRET,

    /** A client assertion signed with this server's key (`private_key_jwt`, RS384; records/RecordKeys.kt), published at /api/records/jwks.json. */
    KEY,
}

/** The server's settings, kept in the database and changed from the admin page. */
class SettingsStore(private val db: Database, private val secrets: SecretBox) {
    @Volatile
    private var cached: ServerSettings? = null

    suspend fun get(): ServerSettings = overlay(cached ?: load().also { cached = it })

    /** A paired server's own address over the one copied from the other (ha/HaService.kt). */
    @Volatile
    var overlay: (ServerSettings) -> ServerSettings = { it }

    /** Read again next time: the row was changed underneath (a standby copying its main). */
    fun forget() {
        cached = null
    }

    private suspend fun load(): ServerSettings = db.tx {
        one("SELECT value FROM settings WHERE key = 'server'") { it.string("value") }
    }?.let { runCatching { SettingsJson.decodeFromString<ServerSettings>(it) }.getOrNull() } ?: ServerSettings()

    suspend fun update(transform: (ServerSettings) -> ServerSettings): ServerSettings {
        val next = transform(cached ?: load())
        db.tx { update("INSERT OR REPLACE INTO settings (key, value) VALUES ('server', ?)", SettingsJson.encodeToString(next)) }
        cached = next
        return next
    }

    suspend fun oidcClientSecret(): String = db.tx {
        one("SELECT value FROM settings WHERE key = 'oidc.clientSecret'") { it.string("value") }
    }?.let { runCatching { secrets.open(it, "oidc.clientSecret") }.getOrNull() }.orEmpty()

    suspend fun setOidcClientSecret(secret: String) = db.tx {
        if (secret.isEmpty()) {
            update("DELETE FROM settings WHERE key = 'oidc.clientSecret'")
        } else {
            update("INSERT OR REPLACE INTO settings (key, value) VALUES ('oidc.clientSecret', ?)", secrets.seal(secret, "oidc.clientSecret"))
        }
    }

    /** USDA FoodData Central's API key (from api.data.gov), sealed; empty when there's none. */
    suspend fun usdaApiKey(): String = secret("usda.apiKey")

    suspend fun setUsdaApiKey(key: String) = setSecret("usda.apiKey", key)

    /** A records app's client secret, sealed; empty when there's none (it's then a public client, with PKCE alone). */
    suspend fun recordSecret(provider: com.health.api.RecordProvider): String = secret("records.${provider.name.lowercase()}.clientSecret")

    suspend fun setRecordSecret(provider: com.health.api.RecordProvider, value: String) = setSecret("records.${provider.name.lowercase()}.clientSecret", value)

    private suspend fun secret(key: String): String = db.tx {
        one("SELECT value FROM settings WHERE key = ?", key) { it.string("value") }
    }?.let { runCatching { secrets.open(it, key) }.getOrNull() }.orEmpty()

    private suspend fun setSecret(key: String, value: String) = db.tx {
        if (value.isEmpty()) update("DELETE FROM settings WHERE key = ?", key)
        else update("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)", key, secrets.seal(value, key))
    }

    private companion object {
        val SettingsJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
