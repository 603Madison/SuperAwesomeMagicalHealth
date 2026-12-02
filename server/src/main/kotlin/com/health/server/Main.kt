package com.health.server

import com.health.server.db.Backups
import com.health.server.db.Keys
import com.health.server.db.StartupError
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    try {
        val config = ServerConfig.fromEnvironment()
        when (args.firstOrNull()) {
            null, "serve" -> serve(config)
            "reset-admin-password" -> {
                // For when the break-glass password is lost: `samh-server reset-admin-password [new]`.
                val services = Services.open(config)
                val (username, password, hadTwoFactor) = runBlocking { services.resetBreakGlass(args.getOrNull(1)) }
                println("The break-glass admin $username now has the password: $password")
                if (hadTwoFactor) println("Their two-factor sign-in is off now: set it up again in Settings › Security after signing in.")
                services.close()
            }
            // A backup from Admin › Security, into a data folder that has only this server's key.
            "restore-backup" -> {
                val file = args.getOrNull(1) ?: usage()
                println(Backups.restore(config, File(file)))
            }
            // Back to the key in the data folder, from one locked with SAMH_KEY_FILE / SAMH_KEY.
            "unseal-key" -> println(Keys.unsealToFile(config.dataDir, config.externalKey))
            "version", "--version" -> println(Services.version)
            else -> usage()
        }
    } catch (e: StartupError) {
        // Said plainly, without a stack trace: something in the data folder for the admin to sort out.
        System.err.println("\n  ${e.message}\n")
        LoggerFactory.getLogger("samh").error("Not started: {}", e.message)
        exitProcess(1)
    } catch (e: Exception) {
        // Anything else: what it was, where to look, and what usually helps.
        LoggerFactory.getLogger("samh").error("Not started", e)
        System.err.println(
            "\n  The server didn't start: ${e.javaClass.simpleName}${e.message?.let { ": $it" } ?: ""}.\n" +
                "  The log above has the details. Check the data folder is there and the server's user can write to it\n" +
                "  (in the image, uid 1000), then start it again.\n",
        )
        exitProcess(1)
    }
}

private fun usage(): Nothing {
    System.err.println("Usage: samh-server [serve | reset-admin-password [password] | restore-backup <file> | unseal-key | version]")
    exitProcess(2)
}

private fun serve(config: ServerConfig) {
    val log = LoggerFactory.getLogger("samh")
    val services = Services.open(config, serving = true)
    runBlocking { services.bootstrap() }
    runBlocking { com.health.server.security.Transport.startupWarnings(config, services.settings.get()) }
    log.info("SuperAwesomeMagicalHealth server {} listening on {}:{}, data in {}", Services.version, config.host, config.port, config.dataDir)
    val server = embeddedServer(Netty, port = config.port, host = config.host) { module(services) }
    // Reminders, webhooks and the weekly digest, each minute.
    services.platform.scheduler.start()
    // The monthly look for a newer USDA food list, where it's kept on this server.
    services.usdaLocal.start()
    // Shreds the unencrypted copy of the database from before encryption, once it's due.
    services.atRest.start()
    // High availability: a standby copies its main; a main checks on its standby.
    services.ha.start()
    Runtime.getRuntime().addShutdownHook(
        Thread {
            services.ha.stop()
            services.platform.scheduler.stop()
            services.autoBackups.stop()
            services.usdaLocal.stop()
            services.atRest.stop()
            server.stop(1_000, 5_000)
            services.close()
        },
    )
    try {
        server.start(wait = true)
    } catch (e: java.io.IOException) {
        // NIO says BindException; Netty's native transports, an IOException saying so.
        if (e !is java.net.BindException && e.message?.contains("in use", ignoreCase = true) != true) throw e
        throw StartupError(
            "Port ${config.port} on ${config.host} is taken: another server (or another copy of this one) is listening there. " +
                "Stop it, or set SAMH_PORT to another port.",
        )
    }
}
