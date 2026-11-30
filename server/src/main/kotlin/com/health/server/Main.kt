package com.health.server

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

fun main(args: Array<String>) {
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
        "version", "--version" -> println(Services.version)
        else -> {
            System.err.println("Usage: samh-server [serve | reset-admin-password [password] | version]")
            exitProcess(2)
        }
    }
}

private fun serve(config: ServerConfig) {
    val log = LoggerFactory.getLogger("samh")
    val services = Services.open(config)
    runBlocking { services.bootstrap() }
    runBlocking { com.health.server.security.Transport.startupWarnings(config, services.settings.get()) }
    log.info("SuperAwesomeMagicalHealth server {} listening on {}:{}, data in {}", Services.version, config.host, config.port, config.dataDir)
    val server = embeddedServer(Netty, port = config.port, host = config.host) { module(services) }
    // Reminders, webhooks and the weekly digest, each minute.
    services.platform.scheduler.start()
    // The monthly look for a newer USDA food list, where it's kept on this server.
    services.usdaLocal.start()
    Runtime.getRuntime().addShutdownHook(
        Thread {
            services.platform.scheduler.stop()
            services.usdaLocal.stop()
            server.stop(1_000, 5_000)
            services.close()
        },
    )
    server.start(wait = true)
}
