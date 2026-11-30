package com.health.server.db

import com.health.server.util.Random
import com.health.server.util.SecretBox
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A secret from outside the data folder that locks this server's key: `SAMH_KEY_FILE` (a file,
 * such as a container secret, preferred) or `SAMH_KEY` (the value itself). Read only when needed,
 * and never shown (not even by [toString]).
 */
class ExternalKey(
    /** "SAMH_KEY_FILE" or "SAMH_KEY". */
    val name: String,
    /** The file, for SAMH_KEY_FILE. */
    val file: File? = null,
    private val read: () -> ByteArray,
) {
    /** The secret's bytes; at least 32. */
    fun bytes(): ByteArray {
        val bytes = read()
        if (bytes.size < MIN_BYTES) throw StartupError("$name must hold at least $MIN_BYTES characters (for example from `openssl rand -base64 48`).")
        return bytes
    }

    override fun toString() = "ExternalKey($name)"

    companion object {
        const val MIN_BYTES = 32

        fun fromEnvironment(env: Map<String, String>): ExternalKey? {
            env["SAMH_KEY_FILE"]?.trim()?.ifBlank { null }?.let { path ->
                val file = File(path)
                return ExternalKey("SAMH_KEY_FILE", file) {
                    if (!file.isFile) throw StartupError("SAMH_KEY_FILE is set to $path, but there's no file there.")
                    val bytes = try {
                        file.readBytes()
                    } catch (e: java.io.IOException) {
                        throw StartupError("SAMH_KEY_FILE ($path) can't be read by the server's user: let it read the file (in the image, uid 1000).")
                    }
                    // A text file usually ends with a newline, which isn't part of the key.
                    String(bytes, Charsets.ISO_8859_1).trim().toByteArray(Charsets.ISO_8859_1)
                }
            }
            env["SAMH_KEY"]?.trim()?.ifBlank { null }?.let { value ->
                val bytes = value.toByteArray(Charsets.UTF_8)
                return ExternalKey("SAMH_KEY") { bytes.copyOf() }
            }
            return null
        }

        /** For tests. */
        fun of(value: String) = ExternalKey("SAMH_KEY") { value.toByteArray() }
    }
}

/** Where this server's key comes from, for Admin › Security. */
enum class KeySource(val id: String, val label: String) {
    DATA_FOLDER("data-folder", "secret.key in the data folder"),
    KEY_FILE("key-file", "the data folder, locked with SAMH_KEY_FILE"),
    KEY_ENV("environment", "the data folder, locked with SAMH_KEY"),
}

/** This server's key, and where it came from. */
class ServerKeys(val box: SecretBox, val source: KeySource) {
    /** The database's own key, derived from the main one (so there's still one key to keep). */
    val databaseKey: ByteArray get() = box.derive(DATABASE_KEY_PURPOSE)

    companion object {
        const val DATABASE_KEY_PURPOSE = "samh database key v1"
    }
}

/**
 * This server's key: 32 random bytes in `secret.key`, made the first time (readable only by the
 * server). Everything sealed (sensitive entries, saved sign-ins, photos) and the whole database
 * are encrypted with it or keys derived from it.
 *
 * With an [ExternalKey], the key is kept locked in `secret.key.sealed` instead (AES-256-GCM, with a
 * key stretched from the secret by PBKDF2), and a `secret.key` from before is moved in and
 * shredded: then the data folder alone (a stolen disk, a copied volume) opens nothing.
 */
object Keys {
    private val log = LoggerFactory.getLogger("samh")
    private const val SEALED_HEADER = "samh-sealed-key v1 pbkdf2-sha256"
    private const val ITERATIONS = 600_000

    fun plainFile(dataDir: File) = File(dataDir, "secret.key")
    fun sealedFile(dataDir: File) = File(dataDir, "secret.key.sealed")

    /**
     * Loads (or, for a new server, makes) the key. [databaseEncrypted]: there's already an encrypted database
     * that needs the key, so a missing key is an error, never a fresh one.
     */
    fun load(dataDir: File, external: ExternalKey?, databaseEncrypted: Boolean): ServerKeys {
        val plain = plainFile(dataDir)
        val sealed = sealedFile(dataDir)
        if (external == null) {
            if (plain.exists()) return ServerKeys(SecretBox(readPlain(plain)), KeySource.DATA_FOLDER)
            if (sealed.exists()) {
                throw StartupError(
                    "This server's key is locked (secret.key.sealed in the data folder), and neither SAMH_KEY_FILE nor SAMH_KEY is set. " +
                        "Set the one it was locked with again. Nothing was changed.",
                )
            }
            if (databaseEncrypted) throw missing()
            return ServerKeys(SecretBox.fromFile(plain), KeySource.DATA_FOLDER)
        }
        val source = if (external.name == "SAMH_KEY_FILE") KeySource.KEY_FILE else KeySource.KEY_ENV
        if (external.file != null && runCatching { external.file.canonicalFile.startsWith(dataDir.canonicalFile) }.getOrDefault(false)) {
            log.warn("SAMH_KEY_FILE is inside the data folder, so it protects nothing a copy of the folder wouldn't have: keep it somewhere else")
        }
        val secret = external.bytes()
        if (sealed.exists()) {
            val key = unseal(sealed.readText(), secret)
                ?: throw StartupError("${external.name} doesn't unlock secret.key.sealed: is it the one the key was locked with? Nothing was changed.")
            if (plain.exists()) {
                // Left from a move that stopped before the shredding, or put back by hand.
                if (!readPlain(plain).contentEquals(key)) {
                    throw StartupError(
                        "secret.key and secret.key.sealed in the data folder hold different keys. Move the one this server doesn't use " +
                            "out of the data folder (keep it safe until you're sure). Nothing was changed.",
                    )
                }
                Shred.file(plain)
                log.info("Shredded secret.key: the key is kept locked in secret.key.sealed")
            }
            return ServerKeys(SecretBox(key), source)
        }
        val key = when {
            plain.exists() -> readPlain(plain)
            databaseEncrypted -> throw missing()
            else -> Random.bytes(32)
        }
        writeSealed(sealed, key, secret)
        if (plain.exists()) {
            Shred.file(plain)
            log.info("This server's key is now locked with {}: secret.key.sealed replaces secret.key, which was shredded", external.name)
        }
        return ServerKeys(SecretBox(key), source)
    }

    /**
     * `samh-server unseal-key`: puts the key back in `secret.key`, for a server that's to stop
     * using SAMH_KEY_FILE / SAMH_KEY (the secret must still be set, to unlock it).
     */
    fun unsealToFile(dataDir: File, external: ExternalKey?): String {
        val sealed = sealedFile(dataDir)
        val plain = plainFile(dataDir)
        if (!sealed.exists()) return "There's no secret.key.sealed in ${dataDir.path}: nothing to do."
        if (external == null) throw StartupError("Set SAMH_KEY_FILE or SAMH_KEY (the one the key was locked with) to unlock it.")
        val key = unseal(sealed.readText(), external.bytes()) ?: throw StartupError("${external.name} doesn't unlock secret.key.sealed. Nothing was changed.")
        if (plain.exists() && !readPlain(plain).contentEquals(key)) throw StartupError("A different secret.key is already there. Nothing was changed.")
        if (!plain.exists()) {
            val next = File(dataDir, "secret.key.new")
            next.delete()
            Shred.createPrivate(next)
            next.writeBytes(key)
            Shred.sync(next)
            Files.move(next.toPath(), plain.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        sealed.delete()
        Shred.syncFolder(dataDir)
        return "The key is in secret.key again. Unset ${external.name} before the server next starts."
    }

    private fun missing() = StartupError(
        "secret.key is missing from the data folder, and the database needs it. Put it back from your backup " +
            "(a new key can't open what's there). Nothing was changed.",
    )

    private fun readPlain(file: File): ByteArray {
        val bytes = file.readBytes()
        if (bytes.size != 32) throw StartupError("${file.name} should hold 32 bytes, but holds ${bytes.size}. Put back the right one. Nothing was changed.")
        return bytes
    }

    private fun writeSealed(file: File, key: ByteArray, secret: ByteArray) {
        val text = seal(key, secret)
        val next = File(file.path + ".new")
        next.delete()
        Shred.createPrivate(next)
        next.writeText(text)
        Shred.sync(next)
        // Checked before it's used: what's written must open again.
        check(unseal(next.readText(), secret)?.contentEquals(key) == true) { "The locked key didn't read back" }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        Shred.syncFolder(file.parentFile)
    }

    internal fun seal(key: ByteArray, secret: ByteArray): String {
        val salt = Random.bytes(16)
        val iv = Random.bytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(stretch(secret, salt), "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(SEALED_HEADER.toByteArray())
        val sealed = cipher.doFinal(key)
        return "$SEALED_HEADER $ITERATIONS\n" + Base64.getEncoder().encodeToString(salt + iv + sealed) + "\n"
    }

    internal fun unseal(text: String, secret: ByteArray): ByteArray? {
        val lines = text.trim().lines()
        val header = lines.firstOrNull() ?: return null
        if (!header.startsWith("$SEALED_HEADER ")) return null
        val iterations = header.removePrefix("$SEALED_HEADER ").trim().toIntOrNull() ?: return null
        val bytes = runCatching { Base64.getDecoder().decode(lines.getOrNull(1)?.trim().orEmpty()) }.getOrNull() ?: return null
        if (bytes.size != 16 + 12 + 32 + 16) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(stretch(secret, bytes.copyOfRange(0, 16), iterations), "AES"), GCMParameterSpec(128, bytes, 16, 12))
            cipher.updateAAD(SEALED_HEADER.toByteArray())
            cipher.doFinal(bytes, 28, bytes.size - 28)
        }.getOrNull()
    }

    private fun stretch(secret: ByteArray, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray {
        val chars = String(secret, Charsets.ISO_8859_1).toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }
}
