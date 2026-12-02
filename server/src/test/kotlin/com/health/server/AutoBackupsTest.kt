package com.health.server

import com.health.server.db.AutoBackups
import com.health.server.db.BackupEvery
import com.health.server.db.BackupSchedule
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.ZipFile

/**
 * Admin › Security › Back up automatically: off until turned on, at the quiet hour each night or
 * week, into a folder, keeping the last few, never filling the disk, and only ever removing its own.
 */
class AutoBackupsTest {
    private val dataDir: File = Files.createTempDirectory("samh-autobackup").toFile()
    private var now = at("2026-12-01T12:00:00Z")
    private var free = 50_000_000_000L
    private val services = testServices(config = ServerConfig(dataDir = dataDir, adminPassword = "break-glass-pw", outboundLoopback = true), clock = { now })
    private val auto = AutoBackups(dataDir, services.db, services.backups, "test", { now }, ZoneOffset.UTC) { free }
    private val folder = File(dataDir, "backups")

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    /** The scheduler's minute at [iso]: whether a backup started, waiting for it to finish. */
    private fun tickAt(iso: String): Boolean = runBlocking {
        now = at(iso)
        auto.tick(now).also { auto.await() }
    }

    private fun ours() = folder.listFiles().orEmpty().filter { AutoBackups.OURS.matches(it.name) }.map { it.name }.sorted()

    @Test
    fun `off until turned on`() = runBlocking<Unit> {
        val status = auto.status()
        assertEquals(BackupEvery.OFF, status.schedule.every)
        assertEquals(7, status.schedule.keep)
        assertEquals(folder.path, status.folder)
        assertNull(status.nextAt)
        assertFalse(tickAt("2026-12-02T03:00:00Z"))
        assertFalse(folder.exists())
    }

    @Test
    fun `nightly at the quiet hour, keeping the last few, and removing only its own`() = runBlocking<Unit> {
        auto.setSchedule(BackupSchedule(BackupEvery.DAILY, keep = 2))
        assertEquals(at("2026-12-02T03:00:00Z"), auto.status().nextAt)
        // Someone else's files, and a temporary one left by a backup that never finished.
        File(folder, "notes.txt").writeText("mine")
        File(folder, "my-backup.zip").writeText("mine")
        File(folder, ".samh-backup-2026-11-30-030000.zip.tmp").writeText("half")

        assertFalse(tickAt("2026-12-01T12:01:00Z"))
        assertFalse(tickAt("2026-12-02T02:59:00Z"))
        assertTrue(tickAt("2026-12-02T03:00:00Z"))
        assertEquals(listOf("samh-backup-2026-12-02-030000.zip"), ours())
        ZipFile(File(folder, ours().single())).use { zip ->
            assertNotNull(zip.getEntry("samh.db"))
            assertNotNull(zip.getEntry("backup.json"))
        }
        val status = auto.status()
        assertEquals(at("2026-12-02T03:00:00Z"), status.lastAt)
        assertEquals("samh-backup-2026-12-02-030000.zip", status.lastFile)
        assertTrue(status.lastBytes!! > 0)
        assertNull(status.lastError)
        assertEquals(1, status.kept)
        assertEquals(at("2026-12-03T03:00:00Z"), status.nextAt)
        assertFalse("no temporary files left", folder.listFiles()!!.any { it.name.endsWith(".tmp") })
        assertFalse("the database's copy is gone", dataDir.listFiles()!!.any { it.name.startsWith("backup-") })

        // Once a night.
        assertFalse(tickAt("2026-12-02T03:01:00Z"))
        assertFalse(tickAt("2026-12-02T03:59:00Z"))
        assertTrue(tickAt("2026-12-03T03:00:00Z"))
        assertTrue(tickAt("2026-12-04T03:02:00Z"))
        assertEquals(listOf("samh-backup-2026-12-03-030000.zip", "samh-backup-2026-12-04-030200.zip"), ours())
        assertTrue(File(folder, "notes.txt").exists())
        assertTrue(File(folder, "my-backup.zip").exists())
    }

    @Test
    fun `weekly, and a missed night is made up the next`() = runBlocking<Unit> {
        auto.setSchedule(BackupSchedule(BackupEvery.WEEKLY))
        assertTrue(tickAt("2026-12-02T03:00:00Z"))
        assertFalse(tickAt("2026-12-03T03:00:00Z"))
        assertFalse(tickAt("2026-12-08T03:00:00Z"))
        assertEquals(at("2026-12-09T03:00:00Z"), auto.status().nextAt)
        // The server was off on the 9th at the quiet hour: the 10th's.
        assertFalse(tickAt("2026-12-09T05:00:00Z"))
        assertTrue(tickAt("2026-12-10T03:00:00Z"))
        assertEquals(2, ours().size)
    }

    @Test
    fun `never fills the disk, and says why in plain words`() = runBlocking<Unit> {
        auto.setSchedule(BackupSchedule(BackupEvery.DAILY))
        free = 10_000_000
        assertTrue(tickAt("2026-12-02T03:00:00Z"))
        assertTrue(ours().isEmpty())
        var status = auto.status()
        assertNull(status.lastAt)
        assertTrue(status.lastError, status.lastError!!.startsWith("Not enough free space in ${folder.path}: a backup needs about"))
        assertEquals(at("2026-12-02T03:00:00Z"), status.lastErrorAt)
        // Not again that night; the next night, with room, it goes and the reason is cleared.
        assertFalse(tickAt("2026-12-02T03:30:00Z"))
        free = 50_000_000_000L
        assertTrue(tickAt("2026-12-03T03:00:00Z"))
        status = auto.status()
        assertNull(status.lastError)
        assertEquals(1, ours().size)
    }

    @Test
    fun `a folder the server can't use is refused when saved, and noted if it goes away`() = runBlocking<Unit> {
        val notAFolder = File(dataDir, "a-file").apply { writeText("x") }
        for (bad in listOf(BackupSchedule(BackupEvery.DAILY, keep = 0), BackupSchedule(BackupEvery.DAILY, folder = "relative/path"), BackupSchedule(BackupEvery.DAILY, folder = File(notAFolder, "inside").path))) {
            val refused = runCatching { auto.setSchedule(bad) }.exceptionOrNull()
            assertTrue(bad.toString(), refused is ApiError && refused.status == HttpStatusCode.BadRequest)
        }
        assertEquals(BackupEvery.OFF, auto.schedule().every)

        val mounted = Files.createTempDirectory("samh-volume").toFile()
        auto.setSchedule(BackupSchedule(BackupEvery.DAILY, folder = mounted.path))
        assertEquals(mounted.path, auto.status().folder)
        mounted.deleteRecursively()
        File(mounted.path).writeText("now a file")
        assertTrue(tickAt("2026-12-02T03:00:00Z"))
        assertTrue(auto.status().lastError!!.startsWith("The server can't make the folder"))
        File(mounted.path).delete()
    }

    @Test
    fun `the scheduler's round asks it, and a failure never stops the round`() = runBlocking<Unit> {
        services.bootstrap()
        File(dataDir, "backups").writeText("in the way") // the default folder can't be made
        services.db.tx { update("INSERT OR REPLACE INTO settings (key, value) VALUES ('backups.auto', '{\"schedule\":{\"every\":\"DAILY\"}}')") }
        services.platform.scheduler.webhooksInBackground = false
        // Whatever the server's zone, one of these is its quiet hour.
        for (hour in 0..23) services.platform.scheduler.tick(at("2026-12-02T00:00:00Z") + hour * 3_600_000L)
        services.autoBackups.await()
        assertNotNull(services.autoBackups.status().lastError)
        assertNotNull(services.platform.scheduler.lastTick)
    }

    @Test
    fun `admins set it, start one now, and see how it went, and others can't`() = serverTest(services) {
        val admin = adminBrowser()
        val status = admin.get("/api/admin/backups").obj()
        assertEquals("OFF", status["schedule"]!!.jsonObjectOrNull()?.str("every"))
        assertEquals(folder.path, status.str("defaultFolder"))
        assertEquals(HttpStatusCode.BadRequest, admin.putJson("/api/admin/backups", """{"every":"DAILY","keep":0}""").status)
        val saved = admin.putJson("/api/admin/backups", """{"every":"WEEKLY","keep":3}""")
        assertEquals(HttpStatusCode.OK, saved.status)
        assertEquals("WEEKLY", saved.obj()["schedule"]!!.jsonObjectOrNull()?.str("every"))
        assertEquals(HttpStatusCode.OK, admin.postJson("/api/admin/backups/run", "{}").status)
        services.autoBackups.await()
        val after = admin.get("/api/admin/backups").obj()
        assertTrue(after.str("lastFile").startsWith("samh-backup-"))
        assertEquals("1", after.str("kept"))

        // The download is sent as it is: an encrypted zip doesn't shrink, so it's never gzipped.
        val download = admin.get("/api/admin/backup") { header(HttpHeaders.AcceptEncoding, "gzip, deflate") }
        assertEquals(HttpStatusCode.OK, download.status)
        assertNull(download.headers[HttpHeaders.ContentEncoding])
        download.readRawBytes()

        admin.postJson("/api/admin/users", """{"username":"pat","password":"a-long-password-3"}""")
        val pat = browser().also { it.postJson("/api/auth/login", """{"username":"pat","password":"a-long-password-3"}""") }
        assertEquals(HttpStatusCode.Forbidden, pat.get("/api/admin/backups").status)
        assertEquals(HttpStatusCode.Forbidden, pat.putJson("/api/admin/backups", """{"every":"DAILY"}""").status)
        assertEquals(HttpStatusCode.Forbidden, pat.postJson("/api/admin/backups/run", "{}").status)
    }

    private fun kotlinx.serialization.json.JsonElement.jsonObjectOrNull() = this as? kotlinx.serialization.json.JsonObject
}
