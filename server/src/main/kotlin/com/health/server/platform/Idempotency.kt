package com.health.server.platform

import com.health.api.ErrorBody
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.principal
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.serialization.json.JsonObject

/**
 * A change sent with `Idempotency-Key: <key>` (docs/API.md, "Sending again safely") is done once
 * for each person and key, however many times it arrives: the phone's outbox sends each thing
 * logged offline with a key it made when it was logged, so a retry after a timeout, a lost answer
 * or the main changing never makes it twice.
 *
 * The first time, the key is noted as being done (state 0), the change is made, and the key keeps
 * how it was answered. A success sent again is answered `200 {}` with `Idempotency-Replayed: true`
 * and isn't done again; one still being done is answered 409, code "in_progress" (the app tries
 * again later); a failure lets the key go, so sending it again does it then. Only the key, whose
 * it is and how it went are kept (never what was sent), for a week ([KEEP_MS]).
 *
 * A request with no key, a read, or one nobody signed in made, goes on as ever. On a standby the
 * HA guard has answered 409 "standby" before this runs, so nothing is written there.
 */
object Idempotency {
    const val HEADER = "Idempotency-Key"
    const val REPLAYED = "Idempotency-Replayed"
    const val IN_PROGRESS = "in_progress"

    /** How long a key is kept. */
    const val KEEP_MS = 7 * 86_400_000L

    /** One still "being done" after this was cut short (the server stopped): it can be done again. */
    const val STALE_MS = 2 * 60_000L

    private val KEY = Regex("^[A-Za-z0-9_-]{16,100}$")
    private val WRITES = setOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch, HttpMethod.Delete)

    fun validKey(key: String): Boolean = KEY.matches(key)

    /** What to do with a key: do the change ([Start]), answer it was done ([Done]), or say it's under way ([Busy]). */
    sealed interface Claim {
        data object Start : Claim
        data class Done(val status: Int) : Claim
        data object Busy : Claim
    }

    /** Notes [key] as being done for [userId], unless it's done or under way already. */
    suspend fun claim(services: Services, userId: String, key: String, now: Long): Claim = services.db.tx {
        val inserted = update(
            "INSERT INTO idempotency_keys (user_id, key, state, created_at) VALUES (?, ?, 0, ?) ON CONFLICT (user_id, key) DO NOTHING",
            userId, key, now,
        )
        if (inserted == 1) return@tx Claim.Start
        val (state, at) = one("SELECT state, created_at FROM idempotency_keys WHERE user_id = ? AND key = ?", userId, key) { it.int("state") to it.long("created_at") }
            ?: return@tx Claim.Start
        when {
            state != 0 -> Claim.Done(state)
            now - at >= STALE_MS -> {
                update("UPDATE idempotency_keys SET created_at = ? WHERE user_id = ? AND key = ?", now, userId, key)
                Claim.Start
            }
            else -> Claim.Busy
        }
    }

    /** The change behind [key] is answered: kept as done with [status] (a success), or let go to be done again. */
    suspend fun finish(services: Services, userId: String, key: String, status: Int?) {
        services.db.tx {
            if (status != null && status in 200..299) {
                update("UPDATE idempotency_keys SET state = ? WHERE user_id = ? AND key = ?", status, userId, key)
            } else {
                update("DELETE FROM idempotency_keys WHERE user_id = ? AND key = ? AND state = 0", userId, key)
            }
        }
    }

    /** Lets keys older than [KEEP_MS] go (the scheduler, on the main). */
    suspend fun trim(services: Services, now: Long) {
        services.db.tx { update("DELETE FROM idempotency_keys WHERE created_at < ?", now - KEEP_MS) }
    }

    /** Installs it: after the HA guard (a standby refuses changes first), before the routes. */
    fun install(app: Application, services: Services) {
        app.intercept(ApplicationCallPipeline.Plugins) {
            val key = call.request.header(HEADER) ?: return@intercept
            if (call.request.httpMethod !in WRITES || !call.request.path().startsWith("/api/")) return@intercept
            // Viewing a share is read-only: the route refuses it as ever.
            if (call.request.header(com.health.server.care.SharedView.HEADER) != null) return@intercept
            if (!validKey(key)) {
                call.respond(HttpStatusCode.BadRequest, ErrorBody("That Idempotency-Key isn't one this server takes (16 to 100 letters, digits, - or _)"))
                finish()
                return@intercept
            }
            // Who's asking; anything wrong with the sign-in is the route's to say.
            val userId = try {
                call.principal(services, allowUpload = true)?.user?.id
            } catch (e: ApiError) {
                null
            } ?: return@intercept
            when (val claim = claim(services, userId, key, services.clock())) {
                is Claim.Done -> {
                    call.response.header(REPLAYED, "true")
                    call.respond(HttpStatusCode.OK, JsonObject(emptyMap()))
                    finish()
                }
                Claim.Busy -> {
                    call.respond(HttpStatusCode.Conflict, ErrorBody("That's still being saved: it'll be tried again", IN_PROGRESS))
                    finish()
                }
                Claim.Start -> {
                    var status: Int? = null
                    try {
                        proceed()
                        status = call.response.status()?.value
                    } finally {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { finish(services, userId, key, status) }
                    }
                }
            }
        }
    }
}
