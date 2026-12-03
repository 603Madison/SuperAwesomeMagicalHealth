package com.health.server.ai

import com.health.api.AiAuditEntry
import com.health.api.AiConsent
import com.health.api.AiProviderKind
import com.health.api.AiSettings
import com.health.api.ApiJson
import com.health.server.db.Database
import com.health.server.util.SecretBox
import kotlinx.serialization.Serializable

/**
 * Where the assistant keeps its state: the admin's settings (the `settings` table, key "ai"), the
 * Anthropic key (sealed, key "ai.key"), each person's consent (sealed, in `user_settings`), and
 * the audit log (sealed rows in `ai_audit`: what kind of request, which features and tools, the
 * model and token counts; never what was asked or answered).
 */
class AiStore(private val db: Database, private val box: SecretBox, private val clock: () -> Long, private val personal: com.health.server.keys.PersonalBox? = null) {
    /** A person's consent and audit: under their own key where they turned it on. */
    private fun sealFor(userId: String, plain: String, context: String) = personal?.seal(userId, plain, context) ?: box.seal(plain, context)
    private fun openFor(userId: String, sealed: String, context: String) = personal?.open(userId, sealed, context) ?: box.open(sealed, context)

    @Volatile
    private var cached: AiSettings? = null

    suspend fun settings(): AiSettings = cached ?: db.tx {
        one("SELECT value FROM settings WHERE key = 'ai'") { it.string("value") }
    }?.let { runCatching { ApiJson.decodeFromString(AiSettings.serializer(), it) }.getOrNull() }.let { it ?: AiSettings() }.also { cached = it }

    /** Read again next time (a standby copying its main). */
    fun forget() {
        cached = null
    }

    suspend fun saveSettings(settings: AiSettings): AiSettings {
        val stored = settings.copy(hasKey = false)
        db.tx { update("INSERT OR REPLACE INTO settings (key, value) VALUES ('ai', ?)", ApiJson.encodeToString(AiSettings.serializer(), stored)) }
        cached = stored
        return stored
    }

    /** The settings row (and sealing context) of a provider's key: Anthropic's as it always was. */
    private fun keyName(provider: AiProviderKind) = when (provider) {
        AiProviderKind.ANTHROPIC -> "ai.key"
        AiProviderKind.OPENAI -> "ai.key.openai"
        AiProviderKind.SELF_HOSTED -> "ai.key.self-hosted"
    }

    suspend fun key(provider: AiProviderKind = AiProviderKind.ANTHROPIC): String {
        val name = keyName(provider)
        return db.tx {
            one("SELECT value FROM settings WHERE key = ?", name) { it.string("value") }
        }?.let { runCatching { box.open(it, name) }.getOrNull() }.orEmpty()
    }

    suspend fun setKey(key: String, provider: AiProviderKind = AiProviderKind.ANTHROPIC) {
        val name = keyName(provider)
        db.tx {
            if (key.isEmpty()) update("DELETE FROM settings WHERE key = ?", name)
            else update("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)", name, box.seal(key, name))
        }
    }

    /** A person's consent, with the provider it was given for: consent lapses if that changes. */
    @Serializable
    data class StoredConsent(val consent: AiConsent, val provider: String)

    suspend fun consent(userId: String): StoredConsent? = db.tx {
        one("SELECT data FROM user_settings WHERE user_id = ? AND key = 'ai.consent'", userId) { it.string("data") }
    }?.let { sealed ->
        com.health.server.keys.sealedOrNull { ApiJson.decodeFromString(StoredConsent.serializer(), openFor(userId, sealed, consentContext(userId))) }
    }

    suspend fun saveConsent(userId: String, consent: StoredConsent) = db.tx {
        update(
            "INSERT OR REPLACE INTO user_settings (user_id, key, data, updated_at) VALUES (?, 'ai.consent', ?, ?)",
            userId, sealFor(userId, ApiJson.encodeToString(StoredConsent.serializer(), consent), consentContext(userId)), clock(),
        )
    }

    suspend fun deleteConsent(userId: String) = db.tx { update("DELETE FROM user_settings WHERE user_id = ? AND key = 'ai.consent'", userId) }

    suspend fun audit(userId: String, entry: AiAuditEntry) = db.tx {
        update(
            "INSERT INTO ai_audit (user_id, at, kind, data) VALUES (?, ?, ?, ?)",
            userId, entry.at, entry.kind, sealFor(userId, ApiJson.encodeToString(AiAuditEntry.serializer(), entry), auditContext(userId)),
        )
    }

    /** Questions asked since [from] (epoch ms), for the daily limit: insights run in the background and don't count. */
    suspend fun countSince(userId: String, from: Long): Int = db.tx {
        long("SELECT COUNT(*) FROM ai_audit WHERE user_id = ? AND at >= ? AND (kind IS NULL OR kind <> ?)", userId, from, INSIGHTS_KIND).toInt()
    }

    suspend fun auditSince(userId: String, from: Long): List<AiAuditEntry> = db.tx {
        query("SELECT data FROM ai_audit WHERE user_id = ? AND at >= ? ORDER BY at DESC", userId, from) { it.string("data") }
    }.mapNotNull { sealed ->
        com.health.server.keys.sealedOrNull { ApiJson.decodeFromString(AiAuditEntry.serializer(), openFor(userId, sealed, auditContext(userId))) }
    }

    private fun consentContext(userId: String) = "user:$userId:ai.consent"
    private fun auditContext(userId: String) = "ai_audit:$userId"

    companion object {
        /** The audit's kind for an insights run. */
        const val INSIGHTS_KIND = "insights"
    }
}
