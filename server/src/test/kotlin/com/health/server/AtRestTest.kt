package com.health.server

import com.health.api.Photo
import com.health.api.Role
import com.health.server.db.AtRest
import com.health.server.db.Backups
import com.health.server.db.Database
import com.health.server.db.DatabaseCipher
import com.health.server.db.ExternalKey
import com.health.server.db.Keys
import com.health.server.db.Schema
import com.health.server.db.ServerKeys
import com.health.server.db.StartupError
import com.health.server.photos.Images
import com.health.server.util.SecretBox
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.zip.ZipFile
import javax.imageio.ImageIO

/** The whole database encrypted at rest: new servers, servers from before, keys, failures, backups. */
class AtRestTest {
    private fun dir(): File = Files.createTempDirectory("samh-atrest").toFile()

    private fun config(dir: File, external: ExternalKey? = null, encrypt: Boolean = true) =
        ServerConfig(dataDir = dir, adminPassword = "break-glass-pw", externalKey = external, encryptDatabase = encrypt)

    private fun db(dir: File) = File(dir, "samh.db")

    /**
     * A server's data folder from before encryption: a plain database (WAL, as the server kept it)
     * at the current schema with rows in every table, and its secret.key.
     */
    private fun plainServer(dir: File, rowsPerTable: Int = 3): Map<String, Long> {
        SecretBox.fromFile(File(dir, "secret.key"))
        Database.file(File(dir, "samh.db").path).use { Schema.migrate(it) }
        DriverManager.getConnection("jdbc:sqlite:${File(dir, "samh.db").path}").use { c ->
            c.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
            val tables = tableNames(c).filterNot { it.startsWith("sqlite_") }
            c.autoCommit = false
            for (table in tables) {
                val columns = c.createStatement().use { s ->
                    s.executeQuery("PRAGMA table_info(\"$table\")").use { r -> buildList { while (r.next()) add(r.getString("name") to r.getString("type").uppercase()) } }
                }
                val sql = "INSERT INTO \"$table\" (${columns.joinToString { "\"${it.first}\"" }}) VALUES (${columns.joinToString { "?" }})"
                c.prepareStatement(sql).use { insert ->
                    for (i in 1..rowsPerTable) {
                        columns.forEachIndexed { index, (name, type) ->
                            val position = index + 1
                            when {
                                "INT" in type -> insert.setLong(position, 1_000L + i)
                                "REAL" in type || "FLOA" in type || "DOUB" in type -> insert.setDouble(position, i + 0.25)
                                "BLOB" in type -> insert.setBytes(position, byteArrayOf(i.toByte(), 7, 9))
                                else -> insert.setString(position, "seed-$table-$name-$i")
                            }
                        }
                        insert.executeUpdate()
                    }
                }
            }
            c.commit()
        }
        return counts(File(dir, "samh.db"))
    }

    private fun tableNames(c: Connection): List<String> = c.createStatement().use { s ->
        s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").use { r -> buildList { while (r.next()) add(r.getString(1)) } }
    }

    private fun counts(c: Connection): Map<String, Long> = tableNames(c).associateWith { t ->
        c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM \"$t\"").use { r -> r.next(); r.getLong(1) } }
    }

    private fun counts(plain: File): Map<String, Long> = DriverManager.getConnection("jdbc:sqlite:${plain.path}").use(::counts)

    private fun counts(services: Services): Map<String, Long> = runBlocking {
        services.db.tx {
            query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name") { it.string("name") }
                .associateWith { t -> long("SELECT count(*) FROM \"$t\"") }
        }
    }

    private fun databaseKey(dir: File): ByteArray = SecretBox(File(dir, "secret.key").readBytes()).derive(ServerKeys.DATABASE_KEY_PURPOSE)

    /** Every file in [dir], with a hash of its contents. */
    private fun fingerprint(dir: File): Map<String, String> = dir.walkTopDown().filter { it.isFile }.associate { f ->
        f.relativeTo(dir).path to MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    }

    private fun contains(file: File, text: String): Boolean {
        val bytes = file.readBytes()
        val needle = text.toByteArray()
        return (0..bytes.size - needle.size).any { start -> needle.indices.all { bytes[start + it] == needle[it] } }
    }

    @Test
    fun `a new server's database is encrypted from the start`() {
        val dir = dir()
        Services.open(config(dir), serving = true).use { services ->
            runBlocking {
                services.bootstrap()
                services.users.create("robin-the-tester", "Robin", Role.USER, "a-long-password-1")
            }
            val status = services.atRest.status()
            assertTrue(status.databaseEncrypted)
            assertEquals("Database encrypted · key from secret.key in the data folder", status.line)
            assertEquals("data-folder", status.keySource)
        }
        val file = db(dir)
        assertEquals(DatabaseCipher.Format.ENCRYPTED, DatabaseCipher.format(file))
        assertFalse("the WAL went into the file when it closed", File(file.path + "-wal").exists())
        assertFalse("nothing readable in the file", contains(file, "robin-the-tester"))
        // Without the key it isn't a database at all.
        assertThrows(java.sql.SQLException::class.java) {
            DriverManager.getConnection("jdbc:sqlite:${file.path}").use { c -> c.createStatement().use { it.executeQuery("SELECT count(*) FROM users").next() } }
        }
        // A restart opens it again.
        Services.open(config(dir), serving = true).use { services ->
            assertNotNull(runBlocking { services.users.byUsername("robin-the-tester") })
            assertTrue(services.atRest.status().databaseEncrypted)
        }
        assertFalse(File(dir, "samh.db.unencrypted").exists())
    }

    @Test
    fun `a plain database from before is encrypted, checked, and opens again after a restart`() {
        val dir = dir()
        val before = plainServer(dir)
        assertTrue("every table has rows", before.filterKeys { !it.startsWith("sqlite_") }.values.all { it > 0 })
        assertTrue(before.size > 30)

        Services.open(config(dir), serving = true).use { services ->
            val status = services.atRest.status()
            assertTrue(status.warnings.toString(), status.databaseEncrypted)
            assertNotNull(status.unencryptedCopyUntil)
            assertEquals(before, counts(services))
        }
        assertEquals(DatabaseCipher.Format.ENCRYPTED, DatabaseCipher.format(db(dir)))
        assertFalse(File(dir, "samh.db.encrypting").exists())
        // The plain copy from before is kept, as it was.
        val kept = File(dir, "samh.db.unencrypted")
        assertEquals(DatabaseCipher.Format.PLAIN, DatabaseCipher.format(kept))
        assertEquals(before, counts(kept))
        val keptSince = kept.lastModified()
        // Encrypted with the key derived from secret.key (in SQLCipher 4's format).
        DatabaseCipher.connectChecked(db(dir).path, databaseKey(dir)).use { assertEquals(before, counts(it)) }

        // A restart: opened as it is, not encrypted again.
        Services.open(config(dir), serving = true).use { services ->
            assertTrue(services.atRest.status().databaseEncrypted)
            assertEquals(before, counts(services))
            assertFalse("not due yet", services.atRest.shredUnencryptedCopy())
        }
        assertEquals(keptSince, kept.lastModified())

        // A week on, the plain copy is shredded.
        val later = System.currentTimeMillis() + AtRest.KEEP_UNENCRYPTED_MS + 60_000
        val opened = AtRest.open(config(dir), encryptExisting = true, clock = { later })
        opened.db.use {
            assertTrue(opened.atRest.shredUnencryptedCopy())
            assertFalse(kept.exists())
            assertNull(opened.atRest.status().unencryptedCopyUntil)
        }
        opened.atRest.close()
        Services.open(config(dir), serving = true).use { assertEquals(before, counts(it)) }
    }

    @Test
    fun `the admin can shred the unencrypted copy now`() {
        val dir = dir()
        // A server from before with nothing in it yet (the break-glass admin is made at the start).
        plainServer(dir, rowsPerTable = 0)
        serverTest(Services.open(config(dir), serving = true)) {
            val admin = adminBrowser()
            val status = admin.get("/api/admin/security").obj()
            assertEquals("true", status.str("databaseEncrypted"))
            assertTrue(status.str("line").startsWith("Database encrypted"))
            assertTrue(File(dir, "samh.db.unencrypted").exists())
            val shredded = admin.delete("/api/admin/security/unencrypted-copy") { csrf() }
            assertEquals(HttpStatusCode.OK, shredded.status)
            assertFalse(File(dir, "samh.db.unencrypted").exists())
            assertEquals(HttpStatusCode.NotFound, admin.delete("/api/admin/security/unencrypted-copy") { csrf() }.status)
        }
    }

    @Test
    fun `a wrong or missing key stops the start and changes nothing`() {
        val dir = dir()
        Services.open(config(dir), serving = true).use { runBlocking { it.bootstrap() } }
        // Another server's key in place of this one's.
        File(dir, "secret.key").writeBytes(com.health.server.util.Random.bytes(32))
        val files = fingerprint(dir)
        val wrong = assertThrows(StartupError::class.java) { Services.open(config(dir), serving = true) }
        assertTrue(wrong.message!!, wrong.message!!.contains("doesn't open with this server's key"))
        assertEquals(files, fingerprint(dir))

        // No key at all: never a new one in its place.
        File(dir, "secret.key").delete()
        val before = fingerprint(dir)
        val missing = assertThrows(StartupError::class.java) { Services.open(config(dir), serving = true) }
        assertTrue(missing.message!!, missing.message!!.contains("secret.key is missing"))
        assertEquals(before, fingerprint(dir))
        assertFalse(File(dir, "secret.key").exists())
    }

    @Test
    fun `a failure part way through encrypting leaves the plain database in use and intact`() {
        val dir = dir()
        val before = plainServer(dir, rowsPerTable = 5)
        for (step in AtRest.Step.entries) {
            val hooks = AtRest.Hooks(at = { if (it == step) throw IOException("the disk went away at $step") })
            Services.open(config(dir), serving = true, hooks = hooks).use { services ->
                val status = services.atRest.status()
                assertFalse(step.name, status.databaseEncrypted)
                assertTrue(status.line, status.line.startsWith("Database not encrypted"))
                assertTrue(status.warnings.toString(), status.warnings.first().contains("tried again at the next start"))
                // Still in use, with everything in it.
                assertEquals(before, counts(services))
            }
            assertEquals(step.name, DatabaseCipher.Format.PLAIN, DatabaseCipher.format(db(dir)))
            assertFalse(step.name, File(dir, "samh.db.encrypting").exists())
            assertFalse(step.name, File(dir, "samh.db.unencrypted").exists())
            assertEquals(step.name, before, counts(db(dir)))
        }

        // A copy that comes out wrong is caught by the check, and nothing changes.
        val corrupt = AtRest.Hooks(at = { step ->
            if (step == AtRest.Step.COPIED) {
                java.io.RandomAccessFile(File(dir, "samh.db.encrypting"), "rw").use { it.seek(4096L * 3 + 100); it.write(ByteArray(64) { 0x55 }) }
            }
        })
        Services.open(config(dir), serving = true, hooks = corrupt).use { assertFalse(it.atRest.status().databaseEncrypted) }
        assertEquals(DatabaseCipher.Format.PLAIN, DatabaseCipher.format(db(dir)))
        assertEquals(before, counts(db(dir)))

        // Not enough room: it isn't tried.
        Services.open(config(dir), serving = true, hooks = AtRest.Hooks(freeSpace = { 1024L })).use { services ->
            val status = services.atRest.status()
            assertFalse(status.databaseEncrypted)
            assertTrue(status.warnings.first(), status.warnings.first().contains("there isn't room"))
        }
        assertEquals(before, counts(db(dir)))

        // A command-line tool never encrypts it (the server might be running).
        Services.open(config(dir)).use { assertFalse(it.atRest.status().databaseEncrypted) }
        assertEquals(DatabaseCipher.Format.PLAIN, DatabaseCipher.format(db(dir)))

        // Turned off: it stays plain, said so.
        Services.open(config(dir, encrypt = false), serving = true).use {
            assertTrue(it.atRest.status().line, it.atRest.status().line.contains("SAMH_ENCRYPT_DATABASE"))
        }

        // A copy kept from before is never overwritten.
        val kept = File(dir, "samh.db.unencrypted").apply { writeText("someone's only copy") }
        Services.open(config(dir), serving = true).use { services ->
            assertTrue(services.atRest.status().warnings.toString(), services.atRest.status().warnings.first().contains("never overwritten"))
        }
        assertEquals("someone's only copy", kept.readText())
        assertEquals(before, counts(db(dir)))
        kept.delete()

        // And then it works.
        Services.open(config(dir), serving = true).use { assertTrue(it.atRest.status().databaseEncrypted); assertEquals(before, counts(it)) }
    }

    @Test
    fun `changes still in a plain database's WAL (as after a crash) come along, and the encrypted WAL is unreadable`() {
        val source = dir()
        val before = plainServer(source)
        val crashed = dir()
        DriverManager.getConnection("jdbc:sqlite:${File(source, "samh.db").path}").use { c ->
            c.createStatement().use { it.execute("PRAGMA wal_autocheckpoint = 0") }
            c.createStatement().use { it.execute("INSERT INTO settings (key, value) VALUES ('wal-only', 'written after the last checkpoint')") }
            // The files as a crash would leave them: the change only in the WAL.
            listOf("samh.db", "samh.db-wal", "secret.key").forEach { File(source, it).copyTo(File(crashed, it)) }
        }
        assertTrue(File(crashed, "samh.db-wal").length() > 0)
        Services.open(config(crashed), serving = true).use { services ->
            assertTrue(services.atRest.status().databaseEncrypted)
            assertEquals(before + ("settings" to before.getValue("settings") + 1), counts(services))
            // While it's in use, what's waiting in its WAL is encrypted too.
            runBlocking { services.users.create("wal-watcher-name", "W", Role.USER, "a-long-password-4") }
            val wal = File(crashed, "samh.db-wal")
            assertTrue(wal.length() > 0)
            assertFalse(contains(wal, "wal-watcher-name"))
        }
    }

    @Test
    fun `a start that stopped part way through encrypting is put right`() {
        // Stopped mid-copy: a half-written encrypted copy beside the plain database.
        val dir = dir()
        val before = plainServer(dir)
        File(dir, "samh.db.encrypting").writeBytes(ByteArray(10_000) { 3 })
        Services.open(config(dir), serving = true).use { assertTrue(it.atRest.status().databaseEncrypted); assertEquals(before, counts(it)) }

        // Stopped between the two moves: the plain database aside, the copy not yet in place.
        val dir2 = dir()
        val before2 = plainServer(dir2)
        Files.move(File(dir2, "samh.db").toPath(), File(dir2, "samh.db.unencrypted").toPath())
        File(dir2, "samh.db.encrypting").writeBytes(ByteArray(5_000) { 9 })
        Services.open(config(dir2), serving = true).use { services ->
            assertTrue(services.atRest.status().databaseEncrypted)
            assertEquals(before2, counts(services))
        }
        assertEquals(before2, counts(File(dir2, "samh.db.unencrypted")))
    }

    @Test
    fun `a key from outside the data folder locks the server's key`() {
        val secret = "an-outside-secret-of-at-least-32-characters"
        // A server from before, with its key in the data folder.
        val dir = dir()
        val before = plainServer(dir)
        val original = File(dir, "secret.key").readBytes()
        Services.open(config(dir, ExternalKey.of(secret)), serving = true).use { services ->
            val status = services.atRest.status()
            assertTrue(status.databaseEncrypted)
            assertEquals("environment", status.keySource)
            assertEquals("Database encrypted · key from the data folder, locked with SAMH_KEY", status.line)
            assertEquals(before, counts(services))
        }
        assertFalse("shredded", File(dir, "secret.key").exists())
        assertTrue(File(dir, "secret.key.sealed").exists())
        assertFalse(contains(File(dir, "secret.key.sealed"), String(original, Charsets.ISO_8859_1)))

        // Without it, or with another, the server doesn't start, and nothing changes.
        val files = fingerprint(dir)
        val unset = assertThrows(StartupError::class.java) { Services.open(config(dir), serving = true) }
        assertTrue(unset.message!!, unset.message!!.contains("locked"))
        assertThrows(StartupError::class.java) { Services.open(config(dir, ExternalKey.of("another-secret-also-32-characters-long")), serving = true) }
        assertThrows(StartupError::class.java) { Services.open(config(dir, ExternalKey.of("too-short")), serving = true) }
        assertEquals(files, fingerprint(dir))

        // With it: as before.
        Services.open(config(dir, ExternalKey.of(secret)), serving = true).use { assertEquals(before, counts(it)) }

        // Back to the key in the data folder.
        Keys.unsealToFile(dir, ExternalKey.of(secret))
        assertArrayEquals(original, File(dir, "secret.key").readBytes())
        assertFalse(File(dir, "secret.key.sealed").exists())
        Services.open(config(dir), serving = true).use { assertEquals(before, counts(it)) }
    }

    @Test
    fun `a new server with an outside key never writes its key unlocked`() {
        val dir = dir()
        val key = File(dir(), "samh.key").apply { writeText("a-container-secret-that-is-long-enough-123\n") }
        val external = ExternalKey.fromEnvironment(mapOf("SAMH_KEY_FILE" to key.path))!!
        Services.open(config(dir, external), serving = true).use {
            assertEquals("key-file", it.atRest.status().keySource)
            assertTrue(it.atRest.status().databaseEncrypted)
        }
        assertFalse(File(dir, "secret.key").exists())
        Services.open(config(dir, external), serving = true).use { assertTrue(it.atRest.status().databaseEncrypted) }
        // The trailing newline isn't part of the key.
        Services.open(config(dir, ExternalKey.of("a-container-secret-that-is-long-enough-123")), serving = true).close()
        assertEquals("ExternalKey(SAMH_KEY_FILE)", external.toString())
    }

    private fun png(): ByteArray {
        val image = BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB).apply { for (x in 0 until 40) setRGB(x, x % 30, 0x33AA66) }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun `an encrypted backup restores into a new data folder with the same key`() {
        val dir = dir()
        val zip = File(dir(), "backup.zip")
        val (photoId, user) = Services.open(config(dir), serving = true).use { services ->
            runBlocking {
                services.bootstrap()
                val user = services.users.create("sam-backup", "Sam", Role.USER, "a-long-password-2")
                val photo = services.photos.upload(user.id, png(), Photo(album = "Weight", at = 1_767_261_600_000))
                val prepared = services.backups.prepare("test")
                try {
                    zip.outputStream().use { prepared.writeTo(it) }
                } finally {
                    prepared.delete()
                }
                assertFalse("the copy is removed", dir.listFiles()!!.any { it.name.startsWith("backup-") })
                photo.id!! to user.id
            }
        }
        ZipFile(zip).use { z ->
            val names = z.entries().asSequence().map { it.name }.toList()
            assertTrue(names.toString(), names.containsAll(listOf("backup.json", "samh.db")))
            assertEquals(2, names.count { it.startsWith("photos/") })
            assertFalse(names.any { "secret" in it || "usda" in it })
        }
        assertFalse("nothing readable in the backup", contains(zip, "sam-backup"))

        // Into a folder with the key only.
        val restored = dir()
        File(dir, "secret.key").copyTo(File(restored, "secret.key"))
        val said = Backups.restore(config(restored), zip)
        assertTrue(said, said.contains("2 photos"))
        Services.open(config(restored), serving = true).use { services ->
            assertTrue(services.atRest.status().databaseEncrypted)
            runBlocking {
                assertEquals("sam-backup", services.users.byUsername("sam-backup")?.username)
                assertTrue(services.photos.image(user, photoId, thumb = false).isNotEmpty())
            }
        }
        Services.open(config(dir)).use { original ->
            Services.open(config(restored)).use { copy -> assertEquals(counts(original).filterKeys { it != "sessions" }, counts(copy).filterKeys { it != "sessions" }) }
        }

        // Never over a database, and never with another key.
        assertThrows(StartupError::class.java) { Backups.restore(config(restored), zip) }
        val other = dir()
        File(other, "secret.key").writeBytes(com.health.server.util.Random.bytes(32))
        val wrong = assertThrows(StartupError::class.java) { Backups.restore(config(other), zip) }
        assertTrue(wrong.message!!, wrong.message!!.contains("different key"))
        assertFalse(File(other, "samh.db").exists())

        // A crafted backup can't write outside photos/, nor more than a backup would hold (a zip bomb):
        // nothing is left behind, so a real one can still be restored after.
        fun crafted(name: String, extra: String, bytes: Long): File = File(dir(), name).also { out ->
            java.util.zip.ZipOutputStream(out.outputStream()).use { zout ->
                ZipFile(zip).use { z ->
                    z.entries().asSequence().forEach { e ->
                        zout.putNextEntry(java.util.zip.ZipEntry(e.name))
                        z.getInputStream(e).use { it.copyTo(zout) }
                        zout.closeEntry()
                    }
                }
                zout.putNextEntry(java.util.zip.ZipEntry(extra))
                val chunk = ByteArray(1 shl 20)
                var left = bytes
                while (left > 0) {
                    val n = minOf(left, chunk.size.toLong()).toInt()
                    zout.write(chunk, 0, n)
                    left -= n
                }
                zout.closeEntry()
            }
        }
        for ((name, extra, bytes) in listOf(
            Triple("slip.zip", "photos/../../escaped.sealed", 10L),
            Triple("bomb.zip", "photos/abc/huge.sealed", 65L * 1024 * 1024),
        )) {
            val target = dir()
            File(dir, "secret.key").copyTo(File(target, "secret.key"))
            val refused = assertThrows(StartupError::class.java) { Backups.restore(config(target), crafted(name, extra, bytes)) }
            assertTrue(refused.message!!, refused.message!!.contains("Nothing was changed"))
            assertFalse(File(target, "samh.db").exists())
            assertFalse(File(target, "photos").walkTopDown().any { it.isFile })
            assertFalse(File(target.parentFile, "escaped.sealed").exists())
            assertTrue(Backups.restore(config(target), zip).contains("2 photos"))
        }
    }

    @Test
    fun `admins download backups and see the status, others can't`() = serverTest {
        val admin = adminBrowser()
        assertEquals("Database in memory (a test server)", admin.get("/api/admin/security").obj().str("line"))
        val backup = admin.get("/api/admin/backup")
        assertEquals(HttpStatusCode.OK, backup.status)
        assertTrue(backup.headers["Content-Disposition"]!!.contains("samh-backup-"))
        val bytes = backup.readRawBytes()
        val file = File.createTempFile("samh-backup", ".zip").apply { writeBytes(bytes); deleteOnExit() }
        ZipFile(file).use { assertNotNull(it.getEntry("samh.db")) }

        admin.postJson("/api/admin/users", """{"username":"pat","password":"a-long-password-3"}""")
        val pat = browser().also { it.postJson("/api/auth/login", """{"username":"pat","password":"a-long-password-3"}""") }
        assertEquals(HttpStatusCode.Forbidden, pat.get("/api/admin/backup").status)
        assertEquals(HttpStatusCode.Forbidden, pat.get("/api/admin/security").status)
    }

    @Test
    fun `pictures are never cached in temporary files`() {
        Images.sniff(ByteArray(0))
        assertFalse(ImageIO.getUseCache())
    }

    @Test
    fun `a data folder that can't be made says what to check`() {
        val file = File(dir(), "not-a-folder").apply { writeText("x") }
        val error = assertThrows(StartupError::class.java) { Services.open(config(File(file, "data")), serving = true) }
        assertTrue(error.message!!, error.message!!.contains("check SAMH_DATA_DIR"))
    }
}
