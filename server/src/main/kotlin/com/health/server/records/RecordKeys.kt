package com.health.server.records

import com.health.server.db.Database
import com.health.server.util.Random
import com.health.server.util.SecretBox
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.Date

/** One of the server's records keys, as the admin page lists it: never the key itself. */
@Serializable
data class RecordKeyInfo(
    /** Its `kid` (the key's RFC 7638 thumbprint). */
    val kid: String,
    val createdAt: Long,
    /** Whether it's the key that signs now. */
    val current: Boolean,
    /** For a replaced key: until when its public half is still published. */
    val publishedUntil: Long? = null,
)

/**
 * The key pair this server proves it's the registered app with, to Epic (and any system set to
 * [com.health.server.ClientAuth.KEY]): SMART's asymmetric client authentication (`private_key_jwt`,
 * RS384). Made the first time it's needed and kept sealed in the settings table; its public half is
 * published at [RecordsService.JWKS_PATH] for the systems to fetch. A new key can be made: the one
 * before stops signing, but its public half stays published for [KEEP_MS] so setups under way keep working.
 */
class RecordKeys(
    private val db: Database,
    private val box: SecretBox,
    private val clock: () -> Long,
    /** Where it's kept: [SETTING] for production; [TEST_SETTING] for the key Epic's test (non-production) systems fetch, which Epic wants at its own address. */
    private val setting: String = SETTING,
) {
    @Serializable
    private data class Stored(val keys: List<Key> = emptyList())

    /** [jwk] is the whole key (private parts too): only ever kept sealed. */
    @Serializable
    private data class Key(val kid: String, val jwk: String, val createdAt: Long, val retiredAt: Long? = null)

    private val log = LoggerFactory.getLogger("samh.records")
    private val lock = Mutex()

    @Volatile
    private var cached: List<Key>? = null

    private suspend fun load(): List<Key> = cached ?: db.tx {
        one("SELECT value FROM settings WHERE key = ?", setting) { it.string("value") }
    }?.let { sealed ->
        runCatching { StoredJson.decodeFromString<Stored>(box.open(sealed, setting)).keys }
            .onFailure { log.warn("The medical records keys couldn't be opened: a new key will be made") }.getOrNull()
    }.orEmpty().also { cached = it }

    /** Read again next time (a standby copying its main). */
    fun forget() {
        cached = null
    }

    private suspend fun save(keys: List<Key>) {
        db.tx { update("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)", setting, box.seal(StoredJson.encodeToString(Stored.serializer(), Stored(keys)), setting)) }
        cached = keys
    }

    private fun make(now: Long): Pair<Key, RSAKey> {
        val rsa = RSAKeyGenerator(BITS).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS384).keyIDFromThumbprint(true).generate()
        return Key(rsa.keyID, rsa.toJSONString(), now) to rsa
    }

    private fun published(keys: List<Key>, now: Long) = keys.filter { it.retiredAt == null || now - it.retiredAt < KEEP_MS }

    /** The key that signs now: made the first time one's needed. */
    private suspend fun current(): RSAKey = lock.withLock {
        val keys = load()
        keys.lastOrNull { it.retiredAt == null }?.let { return@withLock RSAKey.parse(it.jwk) }
        val (key, rsa) = make(clock())
        save(keys + key)
        log.info("Medical records: a key was made ({})", key.kid)
        rsa
    }

    /** Makes a new key to sign with; the one before stays published for [KEEP_MS]. */
    suspend fun rotate(): List<RecordKeyInfo> {
        lock.withLock {
            val now = clock()
            val (key, _) = make(now)
            val kept = published(load(), now).map { if (it.retiredAt == null) it.copy(retiredAt = now) else it }
            save(kept + key)
            log.info("Medical records: a new key was made ({})", key.kid)
        }
        return list()
    }

    /** The keys published now (none made: there's nothing to list until one's needed). */
    suspend fun list(): List<RecordKeyInfo> {
        val now = clock()
        return published(load(), now).map { RecordKeyInfo(it.kid, it.createdAt, it.retiredAt == null, it.retiredAt?.let { r -> r + KEEP_MS }) }
    }

    /** The public JSON Web Key Set: public halves only (`kty`, `n`, `e`, `use`, `alg`, `kid`), the signing key made if there's none. */
    suspend fun jwks(): String {
        current()
        val now = clock()
        val public = published(load(), now).map { RSAKey.parse(it.jwk).toPublicJWK() }
        return JWKSet(public).toString(true)
    }

    /**
     * A client assertion (RFC 7523) for [clientId] at [audience] (the token endpoint): RS384 with
     * the current key's `kid`; `iss` = `sub` = the client ID, a random `jti`, and good for four minutes.
     */
    suspend fun assertion(clientId: String, audience: String): String {
        val key = current()
        val now = clock()
        val claims = JWTClaimsSet.Builder()
            .issuer(clientId).subject(clientId).audience(audience)
            .jwtID(Random.token(24))
            .issueTime(Date(now))
            .expirationTime(Date(now + LIFETIME_MS))
            .build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS384).keyID(key.keyID).type(JOSEObjectType.JWT).build(), claims)
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    companion object {
        private const val SETTING = "records.keys"
        const val TEST_SETTING = "records.keys.test"
        private const val BITS = 2048
        /** How long a replaced key's public half stays published. */
        const val KEEP_MS = 30 * 86_400_000L
        /** An assertion's life: Epic takes up to five minutes. */
        const val LIFETIME_MS = 4 * 60_000L
        private val StoredJson = Json { ignoreUnknownKeys = true }
    }
}
