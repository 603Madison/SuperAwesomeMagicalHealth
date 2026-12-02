package com.health.app.data

import com.health.app.orchestrator.OrchestratorLink
import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.health.api.ApiJson
import com.health.api.Units
import com.health.api.User
import com.health.app.attempt
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.store by preferencesDataStore("health")

/** The app's settings, kept on the phone. */
data class Settings(
    /** The server's address, e.g. https://health.example.com; empty before signing in. */
    val server: String = "",
    /** The app's sign-in token (long-lived, revocable from the server's Settings). */
    val token: String? = null,
    val user: User? = null,
    val serverName: String = "",
    /** Light, dark, or as the phone is. */
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** The phone's wallpaper colours (Android 12 and later) instead of the theme's. */
    val wallpaperColors: Boolean = false,
    /** All text in Lexend Bold, as the phone's own Bold text setting draws it. */
    val boldText: Boolean = false,
    /** The colours (unless the wallpaper's are used). */
    val palette: Palette = Palette.AURORA,
    /** Sync devices in the background, about once an hour. */
    val backgroundSync: Boolean = true,
    /** Only sync on Wi-Fi (or another unmetered network). */
    val syncOnWifiOnly: Boolean = false,
    /** Metric or imperial, as the profile on the server says (kept here so it's known offline). */
    val units: Units = Units.METRIC,
    /** The "update your server" notice put away, for this pair of versions (ServerVersion.key). */
    val versionNoticeDismissed: String = "",
    /**
     * The person signed out themselves: the app doesn't sign straight back in through
     * SuperAwesomeMagicalOrchestrator until they sign in again, by any means.
     */
    val signedOutOnPurpose: Boolean = false,
) {
    val signedIn: Boolean get() = server.isNotEmpty() && token != null

    /**
     * The account signed in here (this server and this person), as a short key: what's waiting to
     * be sent is kept under it, so it only ever goes to the account it was recorded for. Null once
     * signed out.
     */
    val account: String? get() = user?.id?.takeIf { server.isNotEmpty() }?.let { Accounts.key(server, it) }
}

/** Keys for accounts, for what waits on the phone to be sent. */
object Accounts {
    /** A short, stable key for [userId] on [server], fit for a folder's or file's name. */
    fun key(server: String, userId: String): String =
        MessageDigest.getInstance("SHA-256").digest("${server.trim().trimEnd('/').lowercase()}\n$userId".toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
}

/** Light, dark, or as the phone is. */
enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

/** The themes, as on the web app, with the two colours each shows in Settings. */
enum class Palette(val label: String, val swatchA: Long, val swatchB: Long) {
    AURORA("Aurora", 0xFF6A3FD6, 0xFF12A37C),
    VIOLET("Violet", 0xFF5B3FD1, 0xFF8E3F5C),
    OCEAN("Ocean", 0xFF1D5FC9, 0xFF0E8FA3),
    EMBER("Ember", 0xFFB4471A, 0xFF9C3F60),
}

class Prefs(private val context: Context) {
    val settings: Flow<Settings> = context.store.data.map(::read)

    suspend fun current(): Settings = settings.first()

    suspend fun signIn(server: String, token: String, user: User, serverName: String) = context.store.edit {
        it[SERVER] = server
        it[TOKEN] = TokenSeal.seal(token)
        it[USER] = ApiJson.encodeToString(User.serializer(), user)
        it[SERVER_NAME] = serverName
        it.remove(SIGNED_OUT_ON_PURPOSE)
    }

    /** [onPurpose]: the person asked to (rather than the server ending the sign-in). */
    suspend fun signOut(onPurpose: Boolean = true) {
        // What the person agreed to with the orchestrator goes with the sign-in.
        OrchestratorLink.forget(context)
        signOutHere(onPurpose)
    }

    private suspend fun signOutHere(onPurpose: Boolean) = context.store.edit {
        it.remove(TOKEN)
        it.remove(USER)
        if (onPurpose) it[SIGNED_OUT_ON_PURPOSE] = true
    }

    /** A token kept before it was sealed ([TokenSeal]) is sealed now; a no-op once it is, or where the keystore can't be used. */
    suspend fun sealToken() = context.store.edit { prefs ->
        val stored = prefs[TOKEN] ?: return@edit
        if (!TokenSeal.isSealed(stored)) prefs[TOKEN] = TokenSeal.seal(stored)
    }

    /** Puts the "update your server" notice away for this pair of versions. */
    suspend fun dismissVersionNotice(key: String) = context.store.edit { it[VERSION_NOTICE] = key }

    suspend fun update(transform: (Settings) -> Settings) = context.store.edit { prefs ->
        val next = transform(read(prefs))
        prefs[THEME_MODE] = next.themeMode.name
        prefs[WALLPAPER_COLORS] = next.wallpaperColors
        prefs[BOLD_TEXT] = next.boldText
        prefs[PALETTE] = next.palette.name
        prefs[BACKGROUND_SYNC] = next.backgroundSync
        prefs[SYNC_WIFI_ONLY] = next.syncOnWifiOnly
        prefs[UNITS] = next.units.name
        next.user?.let { prefs[USER] = ApiJson.encodeToString(User.serializer(), it) }
    }

    private fun read(prefs: Preferences) = Settings(
        server = prefs[SERVER].orEmpty(),
        token = prefs[TOKEN]?.let(TokenSeal::open),
        user = prefs[USER]?.let { attempt { ApiJson.decodeFromString(User.serializer(), it) }.getOrNull() },
        serverName = prefs[SERVER_NAME].orEmpty(),
        themeMode = ThemeMode.entries.firstOrNull { it.name == prefs[THEME_MODE] } ?: ThemeMode.SYSTEM,
        wallpaperColors = prefs[WALLPAPER_COLORS] ?: false,
        boldText = prefs[BOLD_TEXT] ?: false,
        palette = Palette.entries.firstOrNull { it.name == prefs[PALETTE] } ?: Palette.AURORA,
        backgroundSync = prefs[BACKGROUND_SYNC] ?: true,
        syncOnWifiOnly = prefs[SYNC_WIFI_ONLY] ?: false,
        units = Units.entries.firstOrNull { it.name == prefs[UNITS] } ?: Units.METRIC,
        versionNoticeDismissed = prefs[VERSION_NOTICE].orEmpty(),
        signedOutOnPurpose = prefs[SIGNED_OUT_ON_PURPOSE] ?: false,
    )

    private companion object {
        val SERVER = stringPreferencesKey("server")
        val TOKEN = stringPreferencesKey("token")
        val USER = stringPreferencesKey("user")
        val SERVER_NAME = stringPreferencesKey("server_name")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val WALLPAPER_COLORS = booleanPreferencesKey("wallpaper_colors")
        val BOLD_TEXT = booleanPreferencesKey("bold_text")
        val PALETTE = stringPreferencesKey("palette")
        val BACKGROUND_SYNC = booleanPreferencesKey("background_sync")
        val SYNC_WIFI_ONLY = booleanPreferencesKey("sync_wifi_only")
        val UNITS = stringPreferencesKey("units")
        val VERSION_NOTICE = stringPreferencesKey("version_notice_dismissed")
        val SIGNED_OUT_ON_PURPOSE = booleanPreferencesKey("signed_out_on_purpose")
    }
}
