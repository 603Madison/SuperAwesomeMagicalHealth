package com.health.server.admin

import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.requireAdmin
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("samh")

/**
 * Admin › Security: whether the database is encrypted and where its key is, the unencrypted copy
 * kept from before encryption, and encrypted backups. None of it shows anyone's data: a backup
 * opens only with this server's key, which isn't in it.
 */
fun Route.adminSecurityRoutes(services: Services) {
    route("/api/admin/security") {
        get {
            call.requireAdmin(services)
            call.respond(services.atRest.status())
        }
        // Shreds the unencrypted copy of the database from before encryption now, rather than when it's due.
        delete("/unencrypted-copy") {
            call.requireAdmin(services)
            if (services.atRest.unencryptedCopyUntil() == null) throw ApiError.notFound("There's no unencrypted copy to shred")
            withContext(Dispatchers.IO) { services.atRest.shredUnencryptedCopy(now = true) }
            call.respond(services.atRest.status())
        }
    }
    // The whole server, encrypted: a consistent copy of the database and the sealed photos.
    get("/api/admin/backup") {
        val admin = call.requireAdmin(services)
        val prepared = services.backups.prepare(Services.version)
        try {
            call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, prepared.name).toString())
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondOutputStream(ContentType.Application.Zip) {
                // Written after respondOutputStream returns: the copy goes once it's sent.
                try {
                    withContext(Dispatchers.IO) { prepared.writeTo(this@respondOutputStream) }
                    log.info("{} downloaded an encrypted backup ({} photos)", admin.username, prepared.manifest.photos)
                } finally {
                    withContext(Dispatchers.IO) { prepared.delete() }
                }
            }
        } catch (e: Throwable) {
            withContext(Dispatchers.IO) { prepared.delete() }
            throw e
        }
    }
}
