package com.health.server

import java.io.File

/** Start-up settings, from environment variables (see README.md). */
data class ServerConfig(
    val dataDir: File,
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    /** Trust X-Forwarded-* headers from a reverse proxy in front of the server. */
    val trustProxy: Boolean = false,
    /** How many proxies in a row are in front (each adds the address it saw to X-Forwarded-For). */
    val proxies: Int = 1,
    /** A header the proxy in front sets to the visitor's address (Cloudflare's CF-Connecting-IP). */
    val clientIpHeader: String? = null,
    val adminUsername: String = "admin",
    /** The break-glass admin's password for a new server; generated (and logged once) if empty. */
    val adminPassword: String? = null,
    /** Settings applied at every start, overriding the admin page (for configuration as code). */
    val overrides: Map<String, String> = emptyMap(),
    /** Lets webhooks, Mealie and push reach the server's own loopback: for tests only (never from the environment). */
    val outboundLoopback: Boolean = false,
    /**
     * A secret from outside the data folder (SAMH_KEY_FILE, or SAMH_KEY) that locks this server's
     * key, so the data folder alone opens nothing; null keeps the key in the data folder.
     */
    val externalKey: com.health.server.db.ExternalKey? = null,
    /** Whether the database is encrypted on disk (on unless SAMH_ENCRYPT_DATABASE=false; an encrypted one stays encrypted). */
    val encryptDatabase: Boolean = true,
    /**
     * Take plain HTTP from anywhere (`SAMH_ALLOW_HTTP`): for development and tests only, with a
     * warning at start. Otherwise plain HTTP follows Admin's HTTPS only (security/Transport.kt: noted
     * by default, refused once it's on), and is always taken from this machine itself.
     */
    val allowHttp: Boolean = false,
    /**
     * How long after a person's last request their own data key stays in memory for background work
     * (records syncs, the digest, reminders): `SAMH_KEY_CACHE_HOURS`, 24 by default (1 to 720).
     */
    val keyCacheHours: Int = 24,
    /**
     * The SHA-256 fingerprints of the certificates the Android app is signed with
     * (`SAMH_ANDROID_CERT_SHA256`, comma-separated, "AB:CD:…" as keytool prints them): served in
     * `/.well-known/assetlinks.json` so the app can use this site's passkeys, and taken as the app's
     * origin for them. The release image carries the release APK's; none: the app can't use passkeys.
     */
    val androidCertSha256: List<String> = emptyList(),
    /** The Android app's package (`SAMH_ANDROID_PACKAGE`, for a fork that renamed it). */
    val androidPackage: String = ANDROID_PACKAGE,
) {
    val keyCacheMs: Long get() = keyCacheHours * 3_600_000L

    val databaseFile: File get() = File(dataDir, "samh.db")

    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): ServerConfig = ServerConfig(
            dataDir = File(env["SAMH_DATA_DIR"]?.ifBlank { null } ?: "/data"),
            host = env["SAMH_HOST"]?.ifBlank { null } ?: "0.0.0.0",
            port = env["SAMH_PORT"]?.toIntOrNull() ?: 8080,
            trustProxy = env["SAMH_TRUST_PROXY"]?.lowercase() in setOf("1", "true", "yes"),
            proxies = env["SAMH_PROXIES"]?.trim()?.toIntOrNull()?.coerceIn(1, 10) ?: 1,
            clientIpHeader = env["SAMH_CLIENT_IP_HEADER"]?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9-]{1,64}")) },
            adminUsername = env["SAMH_ADMIN_USERNAME"]?.ifBlank { null } ?: "admin",
            // A placeholder copied from an example is known to everyone: a password is made instead.
            adminPassword = env["SAMH_ADMIN_PASSWORD"]?.ifBlank { null }?.takeUnless { it.trim().lowercase() in PLACEHOLDER_PASSWORDS },
            overrides = env.filterKeys { it in OVERRIDES }.filterValues { it.isNotBlank() },
            externalKey = com.health.server.db.ExternalKey.fromEnvironment(env),
            encryptDatabase = env["SAMH_ENCRYPT_DATABASE"]?.trim()?.lowercase() !in setOf("0", "false", "no", "off"),
            allowHttp = env["SAMH_ALLOW_HTTP"]?.lowercase() in setOf("1", "true", "yes"),
            keyCacheHours = env["SAMH_KEY_CACHE_HOURS"]?.trim()?.toIntOrNull()?.coerceIn(1, 720) ?: 24,
            androidCertSha256 = env["SAMH_ANDROID_CERT_SHA256"].orEmpty().split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() },
            androidPackage = env["SAMH_ANDROID_PACKAGE"]?.trim()?.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) } ?: ANDROID_PACKAGE,
        )

        /** The Android app's package (its applicationId). */
        const val ANDROID_PACKAGE = "app.superawesomemagical.health"

        /** Example passwords that must never become the admin's. */
        val PLACEHOLDER_PASSWORDS = setOf("change-me-please", "change-me", "changeme", "password", "admin", "...")

        val OVERRIDES = setOf(
            "SAMH_PUBLIC_URL",
            "SAMH_ORCHESTRATOR_URL",
            "SAMH_OIDC_ISSUER",
            "SAMH_OIDC_CLIENT_ID",
            "SAMH_OIDC_CLIENT_SECRET",
            "SAMH_OIDC_BUTTON_LABEL",
            "SAMH_OIDC_USER_GROUP",
            "SAMH_OIDC_ADMIN_GROUP",
            "SAMH_OIDC_SCOPES",
            "SAMH_LOCAL_LOGIN",
            "SAMH_REQUIRE_TWO_FACTOR",
            "SAMH_HTTP_ON_HOME_NETWORK",
            "SAMH_HTTPS_ONLY",
            "SAMH_FOOD_DATABASE",
            "SAMH_USDA_FOODS",
            "SAMH_USDA_API_KEY",
            "SAMH_EPIC_CLIENT_ID",
            "SAMH_EPIC_CLIENT_SECRET",
            "SAMH_ATHENA_CLIENT_ID",
            "SAMH_ATHENA_CLIENT_SECRET",
            "SAMH_ANTHEM_CLIENT_ID",
            "SAMH_ANTHEM_CLIENT_SECRET",
            "SAMH_ANTHEM_FHIR_URL",
        )
    }
}
