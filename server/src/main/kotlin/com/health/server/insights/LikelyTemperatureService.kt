package com.health.server.insights

import com.health.api.LikelyTemperature
import com.health.api.LikelyTemperatureInput
import com.health.api.Metric
import com.health.api.Module
import com.health.api.RecentPoint
import com.health.server.care.ViewScope
import com.health.server.health.ProfileStore
import com.health.server.health.Records
import com.health.server.modules.UserSettingsStore
import kotlinx.serialization.Serializable

/**
 * Likely body temperature for one person ([LikelyTemperatureRules] works it out): read on each look,
 * from their thermometer readings and their ring's, so it follows every new reading. Nothing is
 * written but their choice (whether to show it, and a new ring keeping an old one's adjustment),
 * sealed in their settings under [KEY].
 */
class LikelyTemperatureService(
    private val records: Records,
    private val profiles: ProfileStore,
    private val settings: UserSettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The person's choice: [show] it; [kept] maps a ring to the earlier one whose adjustment it keeps. */
    @Serializable
    data class Settings(val show: Boolean = false, val kept: Map<String, String> = emptyMap())

    suspend fun settings(userId: String): Settings = settings.get(userId, KEY, Settings.serializer()) ?: Settings()

    /**
     * The estimate over the last [hours], from [deviceId]'s skin (or the ring the latest reading came
     * from). For someone viewing a share ([view]), only where it covers both what the ring measured
     * (Sleep) and the thermometer (Vitals); never the offer to keep an older ring's.
     */
    suspend fun get(userId: String, hours: Int = 24, deviceId: String? = null, view: ViewScope? = null): LikelyTemperature {
        if (view != null && !(Module.SLEEP in view.modules && Module.VITALS in view.modules)) return LikelyTemperature()
        val now = clock()
        val zone = profiles.days(userId)
        val mine = settings(userId)
        val window = hours.coerceIn(1, 72) * HOUR
        val from = now - LikelyTemperatureRules.LOOKBACK_MS
        val thermometer = records.samples(userId, from, now + MINUTE, listOf(Metric.BODY_TEMPERATURE)).filter { LikelyTemperatureRules.usable(it.value) }
        // The ring's readings around each thermometer reading only (not half a year of them).
        val around = records.samplesDuring(
            userId, thermometer.map { (it.start - LikelyTemperatureRules.PAIR_WINDOW_MS)..(it.start + LikelyTemperatureRules.PAIR_WINDOW_MS) }, listOf(Metric.SKIN_TEMPERATURE),
        ).flatten().distinctBy { it.id }
        val recent = records.samples(userId, now - window, now + MINUTE, listOf(Metric.SKIN_TEMPERATURE))
        val workouts = records.workouts(userId, minOf(from, now - window) - HOUR, now + MINUTE).map { it.start..it.end }
        val device = deviceId?.takeIf { it.isNotBlank() } ?: LikelyTemperatureRules.latestDevice(recent) ?: LikelyTemperatureRules.latestDevice(around)
            ?: return LikelyTemperature(show = mine.show, needed = LikelyTemperatureRules.MIN_PAIRS)
        val names = records.deviceRefs(userId)
        fun pairsOf(id: String) = LikelyTemperatureRules.pairs(thermometer, around, id, workouts, zone)
        val kept = mine.kept[device]?.takeIf { it != device && it in names }
        val calibration = LikelyTemperatureRules.calibrate(pairsOf(device) + (kept?.let(::pairsOf) ?: emptyList()))
        // A new ring, not ready yet: the latest other one that is, offered to keep.
        val previous = if (view != null || calibration.ready || kept != null) null else around.map { it.deviceId }.distinct().filter { it != device }
            .map { it to LikelyTemperatureRules.calibrate(pairsOf(it)) }.filter { it.second.ready }.maxByOrNull { it.second.used.maxOf { p -> p.at } }?.first
        val ready = calibration.ready
        val latestSkin = recent.filter { it.deviceId == device && it.value in 20.0..43.0 && !LikelyTemperatureRules.inWorkout(workouts, it.start) }.maxByOrNull { it.start }
        return LikelyTemperature(
            show = mine.show,
            ready = ready,
            deviceId = device,
            device = names[device]?.name,
            used = calibration.used.size,
            days = calibration.days,
            needed = calibration.needed,
            spread = calibration.spread.takeIf { ready },
            offsets = if (ready) calibration.offsets() else emptyList(),
            latest = if (ready) latestSkin?.let { s -> LikelyTemperatureRules.estimate(calibration, s.value, s.start, zone)?.let { RecentPoint(s.start, it) } } else null,
            skin = if (ready) latestSkin?.let { RecentPoint(it.start, it.value) } else null,
            points = if (ready) LikelyTemperatureRules.line(calibration, recent, device, workouts, zone) else emptyList(),
            previousId = previous,
            previous = previous?.let { names[it]?.name },
            keptFrom = kept?.let { names[it]?.name },
        )
    }

    /** Shows it or not; keeps (or lets go of) the earlier ring's adjustment for the current one. */
    suspend fun set(userId: String, input: LikelyTemperatureInput): LikelyTemperature {
        var next = settings(userId)
        input.show?.let { next = next.copy(show = it) }
        val keep = input.keep
        if (keep != null) {
            val now = get(userId)
            val device = now.deviceId
            val previous = now.previousId
            if (device != null) {
                next = when {
                    keep && previous != null -> next.copy(kept = next.kept + (device to previous))
                    !keep -> next.copy(kept = next.kept - device)
                    else -> next
                }
            }
        }
        settings.put(userId, KEY, next, Settings.serializer())
        return get(userId)
    }

    companion object {
        const val KEY = "temperature.likely"
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
    }
}
