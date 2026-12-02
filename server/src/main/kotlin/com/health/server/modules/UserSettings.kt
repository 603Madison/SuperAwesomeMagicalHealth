package com.health.server.modules

import com.health.api.ApiJson
import com.health.server.db.Database
import com.health.server.keys.KeyLocked
import com.health.server.keys.PersonalBox
import com.health.server.keys.UserSettingsKeys
import kotlinx.serialization.KSerializer

/**
 * Each person's own settings (their conditions, how a feature's diary works for them), one sealed
 * row per key: like the diary itself, they say a lot about someone, so they're encrypted. With
 * their own key on, under it, except the few the server needs without it ([UserSettingsKeys.server]).
 * Read where their key isn't in hand (a locked sign-in), a setting under it reads as not set (the
 * defaults), so what isn't sealed still works; saving one there is refused ([KeyLocked]).
 */
class UserSettingsStore(private val db: Database, private val box: PersonalBox, private val clock: () -> Long = System::currentTimeMillis) {
    private fun context(userId: String, key: String) = "settings:$userId:$key"

    suspend fun <T> get(userId: String, key: String, serializer: KSerializer<T>): T? {
        val data = db.tx { one("SELECT data FROM user_settings WHERE user_id = ? AND key = ?", userId, key) { it.string("data") } } ?: return null
        return try {
            ApiJson.decodeFromString(serializer, open(userId, key, data))
        } catch (e: KeyLocked) {
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun open(userId: String, key: String, data: String): String =
        if (UserSettingsKeys.server(key)) box.server.open(data, context(userId, key)) else box.open(userId, data, context(userId, key))

    suspend fun <T> put(userId: String, key: String, value: T, serializer: KSerializer<T>): T {
        val plain = ApiJson.encodeToString(serializer, value)
        val sealed = if (UserSettingsKeys.server(key)) box.server.seal(plain, context(userId, key)) else box.seal(userId, plain, context(userId, key))
        db.tx { update("INSERT OR REPLACE INTO user_settings (user_id, key, data, updated_at) VALUES (?, ?, ?, ?)", userId, key, sealed, clock()) }
        return value
    }

    suspend fun delete(userId: String, key: String) {
        db.tx { update("DELETE FROM user_settings WHERE user_id = ? AND key = ?", userId, key) }
    }
}
