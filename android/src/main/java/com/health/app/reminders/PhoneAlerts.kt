package com.health.app.reminders

import android.content.Context
import androidx.core.content.edit
import com.health.api.AlertKind
import com.health.api.AlertLevel
import com.health.api.AlertReading
import com.health.api.AlertSettings
import com.health.api.ApiJson
import com.health.api.HealthAlert
import com.health.api.IngestBatch
import com.health.api.UrgentAlert
import com.health.api.UrgentRules
import com.health.app.attempt
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * The phone's own word on the most urgent alerts, for when the server can't be reached
 * ([UrgentRules], the server's urgent rules on device readings alone): what it has told of, kept
 * (kind and time, no readings), so the same spell isn't told twice, and so the server's alert for
 * it, when it comes, doesn't sound the alarm again.
 */
object PhoneAlertsLogic {
    /** What's kept of each alert the phone told of. */
    @Serializable
    data class Kept(val key: String, val kind: AlertKind, val start: Long, val end: Long? = null, val at: Long)

    /** How long they're kept: longer than the server's lookback, so its alert still finds the phone's. */
    const val KEEP_MS = 3 * 86_400_000L

    /** The phone's id for one of its own (never one the server makes). */
    fun id(key: String): String = "phone-$key"

    /** Of [found], those not told of yet: not the same key, nor the same kind at about the same time. */
    fun fresh(found: List<UrgentAlert>, kept: List<Kept>): List<UrgentAlert> =
        found.filter { a -> kept.none { k -> k.key == a.key || UrgentRules.sameAs(a.kind, a.start, a.end, k.kind, k.start, k.end) } }
            .distinctBy { it.key }

    /** [kept] with [told] added at [now], and those older than [KEEP_MS] let go. */
    fun remember(kept: List<Kept>, told: List<UrgentAlert>, now: Long): List<Kept> =
        (kept + told.map { Kept(it.key, it.kind, it.start, it.end, now) }).filter { now - it.at <= KEEP_MS }.distinctBy { it.key }

    /** Whether the server's [alert] is one the phone already told of (urgent, the same kind, at about the same time). */
    fun matches(alert: HealthAlert, kept: List<Kept>): Boolean =
        alert.level == AlertLevel.URGENT && kept.any { UrgentRules.sameAs(alert.kind, alert.start, alert.end, it.kind, it.start, it.end) }

    /** [a] as an alert the app can show and sound, made at [now]. */
    fun toHealthAlert(a: UrgentAlert, now: Long): HealthAlert = HealthAlert(
        id = id(a.key), kind = a.kind, level = AlertLevel.URGENT, title = a.title, body = a.body, advice = a.advice,
        evidence = listOf(AlertReading("Worked out", "On this phone, while your server couldn't be reached")),
        start = a.start, end = a.end, createdAt = now,
    )
}

class PhoneAlerts(context: Context, private val notices: AlertNotices) {
    private val prefs = context.getSharedPreferences("phone-alerts", Context.MODE_PRIVATE)

    init {
        notices.toldOnPhone = ::matches
    }

    fun kept(): List<PhoneAlertsLogic.Kept> = prefs.getString(KEPT, null)
        ?.let { attempt { ApiJson.decodeFromString(ListSerializer(PhoneAlertsLogic.Kept.serializer()), it) }.getOrNull() }.orEmpty()

    /** The person's alert settings as the server last said them (kept for checking offline). */
    fun settings(): AlertSettings = prefs.getString(SETTINGS, null)
        ?.let { attempt { ApiJson.decodeFromString(AlertSettings.serializer(), it) }.getOrNull() } ?: AlertSettings()

    fun rememberSettings(settings: AlertSettings) {
        prefs.edit { putString(SETTINGS, ApiJson.encodeToString(AlertSettings.serializer(), settings)) }
    }

    /**
     * Checks [batches] (readings waiting to be sent) at [now]: each urgent alert not told of yet is
     * told as the server's would be (the emergency alarm where it's armed). Returns those told.
     */
    @Synchronized
    fun check(batches: List<IngestBatch>, now: Long, canNotify: Boolean, discreet: Boolean): List<UrgentAlert> {
        if (batches.isEmpty()) return emptyList()
        val found = UrgentRules.check(UrgentRules.inputOf(batches, settings(), now))
        val kept = kept()
        val fresh = PhoneAlertsLogic.fresh(found, kept)
        if (fresh.isEmpty()) return emptyList()
        fresh.forEach { notices.tellOne(PhoneAlertsLogic.toHealthAlert(it, now), canNotify, discreet) }
        prefs.edit { putString(KEPT, ApiJson.encodeToString(ListSerializer(PhoneAlertsLogic.Kept.serializer()), PhoneAlertsLogic.remember(kept, fresh, now))) }
        return fresh
    }

    /** Whether the server's [alert] is one the phone told of already. */
    fun matches(alert: HealthAlert): Boolean = PhoneAlertsLogic.matches(alert, kept())

    /** Forgets them (signing out). */
    fun clear() = prefs.edit { clear() }

    companion object {
        private const val KEPT = "kept"
        private const val SETTINGS = "settings"

        /** How far back the readings waiting are checked: the server's lookback. */
        const val LOOKBACK_MS = 36 * 3_600_000L
    }
}
