package com.health.app.ui.security

import com.health.api.AuthConfig
import com.health.api.Passkey
import com.health.api.PasskeyList
import com.health.api.PasskeyText
import com.health.app.net.ServerException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Passkeys on the phone, the parts that don't need a screen (unit-tested): when they're offered,
 * each one's line, what a refusal means, and the words, kept with the web's.
 */
object PasskeyWords {
    const val TITLE = "Passkeys"
    const val SIGN_IN = PasskeyText.SIGN_IN
    const val ABOUT = "Sign in with your fingerprint, face or screen lock instead of your password and code. A passkey stays on your phone " +
        "(or your password manager), and only works for this server."
    const val PASSWORD_STILL = "Your password still works (with your code, if two-factor is on), so removing the last passkey is fine."
    const val CONFIRM = "First, confirm it's you."
    const val NAME_HINT = "Your phone will ask to save a passkey for this server. Give it a name you'll recognise."
    const val UNAVAILABLE = "This phone can't use passkeys here."
    const val ADD_FAILED = "The passkey couldn't be added. Try again."
    const val DIDNT_WORK = "That passkey didn't work. Try again, or use your password."
    const val NONE_HERE = "There's no passkey for this server on this phone yet. Sign in with your password, then add one in You › Security."
    const val ALREADY = "This phone already has a passkey for your account here."
    const val NOT_LINKED = "Your phone wouldn't use this server's passkeys: its admin needs to set the app's certificate (SAMH_ANDROID_CERT_SHA256)."
    const val REMOVED = "Passkey removed"

    /** Whether the sign-in screen offers a passkey: the server does, and this phone can. */
    fun offered(config: AuthConfig?, phoneCan: Boolean): Boolean = phoneCan && config?.localLogin == true && !config.passkeyRpId.isNullOrBlank()

    /** Whether You › Security shows its Passkeys card: the phone can make and use them (else it's hidden). */
    fun shown(phoneCan: Boolean): Boolean = phoneCan

    /** What kind it is: synced by a password manager, kept on one device, or a security key. */
    fun kind(p: Passkey): String = when {
        p.synced -> "Synced passkey"
        p.transports.isNotEmpty() && p.transports.none { it == "internal" || it == "hybrid" } -> "Security key"
        else -> "On one device"
    }

    /** "Synced passkey · added 22 Nov · used today" ("not used yet" until it is). */
    fun line(p: Passkey, now: Long, zone: ZoneId): String =
        listOf(kind(p), "added ${day(p.createdAt, now, zone)}", p.lastUsedAt?.let { "used ${day(it, now, zone)}" } ?: "not used yet").joinToString(" · ")

    private fun day(ms: Long, now: Long, zone: ZoneId): String {
        val d = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when (d) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            else -> DateTimeFormatter.ofPattern(if (d.year == today.year) "d MMM" else "d MMM yyyy", Locale.ENGLISH).format(d)
        }
    }

    /** Whether "it's you" is still fresh for adding one (a minute's margin for the time it takes). */
    fun stillConfirmed(list: PasskeyList?, now: Long): Boolean = (list?.confirmedUntil ?: 0L) > now + 60_000

    /** The name a new one is given unless the person changes it: this phone's. */
    fun suggestedName(manufacturer: String?, model: String?): String =
        listOfNotNull(manufacturer?.trim()?.replaceFirstChar { it.uppercase() }?.ifBlank { null }, model?.trim()?.ifBlank { null })
            .distinct().joinToString(" ").take(PasskeyText.MAX_NAME).ifBlank { "Android phone" }

    /** Whether a refused password says to use the passkey instead (401, "passkey_needed"). */
    fun passkeyNeeded(e: Throwable): Boolean = (e as? ServerException)?.errorCode == "passkey_needed"

    /** Whether adding one was refused because "it's you" ran out (403, "confirm_first"). */
    fun confirmFirst(e: Throwable): Boolean = (e as? ServerException)?.errorCode == "confirm_first"

    /** A WebAuthn DOM error from the phone ([type]: Credential Manager's), in plain words. */
    fun domError(type: String, adding: Boolean, message: String?): String = when {
        "INVALID_STATE" in type -> if (adding) ALREADY else DIDNT_WORK
        "SECURITY" in type -> NOT_LINKED
        "NOT_ALLOWED" in type || "ABORT" in type -> if (adding) ADD_FAILED else DIDNT_WORK
        else -> message?.takeIf { it.isNotBlank() } ?: if (adding) ADD_FAILED else DIDNT_WORK
    }
}
