package com.health.server.insights

import com.health.api.DayPart
import com.health.api.LikelyOffset
import com.health.api.Metric
import com.health.api.RecentPoint
import com.health.server.health.StoredSample
import com.health.server.util.Days
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Likely body temperature: a ring reads the skin of a finger, a few degrees cooler than the body
 * (and more so by day, when the hands are cooler), so its 35 °C isn't the body's. Paired with the
 * person's own thermometer readings taken at the same time, the difference between the two is
 * theirs to learn, and the ring's reading plus it is a fair estimate of the body's.
 *
 * Pure functions, as the alerts are. What comes out is an estimate, labelled as one everywhere: it's
 * kept nowhere, is never a [Metric.BODY_TEMPERATURE] reading, and nothing here is read by an alert
 * or the illness check ([AlertRules], [ExtraRules] read only what devices and people recorded).
 */
object LikelyTemperatureRules {
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    /**
     * A thermometer reading is paired with the ring's readings this close to it (either side). Rings
     * read the skin every half hour or so (Colmi's every 30 minutes, as the fever rule's gap has it),
     * so 40 minutes finds one whenever the ring was worn, without reaching for a reading from
     * another part of the hour (a walk in from the cold, a hot drink).
     */
    const val PAIR_WINDOW_MS = 40 * MINUTE

    /** At most this many of the ring's readings nearest a thermometer reading make its skin (their median). */
    private const val NEAREST = 3

    /** Thermometer readings from this far back count: long enough for a season, and recomputed on every look. */
    const val LOOKBACK_MS = 180 * DAY

    /** At most the newest this many pairs: as the seasons (and the ring's fit) change, the offset follows. */
    const val MAX_PAIRS = 40

    /**
     * Ready with at least [MIN_PAIRS] pairs on at least [MIN_DAYS] days. Five is the fewest whose
     * median shrugs off two odd readings (a reading taken straight after a hot drink, a ring worn
     * loose); three days so that one day's conditions (a cold room, a warm bath) can't make the
     * whole offset. A thermometer reading a day for most of a week does it.
     */
    const val MIN_PAIRS = 5
    const val MIN_DAYS = 3

    /**
     * A part of the day ([DayPart]) gets its own offset with at least this many pairs on two days or
     * more; otherwise it uses the offset of every pair. The night's skin runs warmer (closer to the
     * core) than the day's, so where readings at both show it, each has its own.
     */
    const val PART_MIN_PAIRS = 3
    const val PART_MIN_DAYS = 2

    /** The night: 10 pm to 8 am by the person's clock. */
    private const val NIGHT_FROM_HOUR = 22
    private const val NIGHT_TO_HOUR = 8

    /**
     * A pair whose offset is further than this many robust spreads (1.4826 × the median absolute
     * deviation, about a standard deviation) from the median is left out: a ring off the finger, a
     * reading typed wrong. The spread used is never under [MIN_OUTLIER_SPREAD] °C, so readings that
     * agree closely don't make an ordinary one look odd.
     */
    private const val OUTLIER_SPREADS = 3.0
    private const val MIN_OUTLIER_SPREAD = 0.2

    /** "±" is never under this (°C): a home thermometer itself is only good to about ±0.1–0.2 °C. */
    const val MIN_SPREAD = 0.2

    /**
     * Thermometer readings used: above 35 °C and under 38 °C ([ExtraRules.THERMOMETER_LOW_C],
     * [ExtraRules.THERMOMETER_FEVER_C]). A fever (or a chill) moves the body's temperature without
     * the skin moving the same way, so it would bend the offset just when it matters.
     */
    fun usable(celsius: Double): Boolean = celsius > ExtraRules.THERMOMETER_LOW_C && celsius < ExtraRules.THERMOMETER_FEVER_C

    /** The ring's readings that are believable as skin (as the fever rule takes them). */
    private fun skinValue(celsius: Double): Boolean = celsius in 20.0..43.0

    /** A workout, and the hour after, warm the skin and the body differently: as the fever rule, those readings aren't used. */
    fun inWorkout(workouts: List<LongRange>, t: Long): Boolean = workouts.any { w -> t >= w.first && t <= w.last + HOUR }

    fun part(t: Long, zone: Days): DayPart = zone.hourOf(t).let { h -> if (h >= NIGHT_FROM_HOUR || h < NIGHT_TO_HOUR) DayPart.NIGHT else DayPart.DAY }

    /** A thermometer reading and the ring's skin at the same time: on the person's [day] (an epoch day), at [part] of it. */
    data class Pair(val at: Long, val body: Double, val skin: Double, val deviceId: String, val part: DayPart, val day: Long) {
        val offset: Double get() = body - skin
    }

    /**
     * Each usable thermometer reading ([thermometer]) paired with [deviceId]'s skin readings
     * ([skin]: that device's or every device's; only [deviceId]'s are used): the median of the up to
     * [NEAREST] nearest within [PAIR_WINDOW_MS], outside workouts. Oldest first.
     */
    fun pairs(thermometer: List<StoredSample>, skin: List<StoredSample>, deviceId: String, workouts: List<LongRange>, zone: Days): List<Pair> {
        val ring = skin.filter { it.deviceId == deviceId && it.metric == Metric.SKIN_TEMPERATURE && skinValue(it.value) && !inWorkout(workouts, it.start) }.sortedBy { it.start }
        if (ring.isEmpty()) return emptyList()
        return thermometer.filter { it.metric == Metric.BODY_TEMPERATURE && usable(it.value) && !inWorkout(workouts, it.start) }.sortedBy { it.start }.mapNotNull { t ->
            val near = ring.filter { abs(it.start - t.start) <= PAIR_WINDOW_MS }.sortedBy { abs(it.start - t.start) }.take(NEAREST)
            if (near.isEmpty()) null else Pair(t.start, t.value, AlertRules.median(near.map { it.value }), deviceId, part(t.start, zone), zone.dateOf(t.start).toEpochDay())
        }
    }

    /**
     * What the pairs say: an offset for each part of the day (or one for both), how far off it can
     * be, and whether there's enough. [used] are the pairs kept (the outliers left out).
     */
    data class Calibration(
        val used: List<Pair>,
        val dropped: Int,
        val offset: Double?,
        val parts: Map<DayPart, Double>,
        val spread: Double?,
    ) {
        val days: Int get() = used.map { it.day }.distinct().size
        val ready: Boolean get() = used.size >= MIN_PAIRS && days >= MIN_DAYS

        /** How many more readings, each on a different day, until ready (0 once it is). */
        val needed: Int get() = if (ready) 0 else maxOf(MIN_PAIRS - used.size, MIN_DAYS - days, 1)

        /** The offset at [part] of the day: its own where the readings support one, else every pair's. */
        fun offsetAt(part: DayPart): Double? = parts[part] ?: offset

        fun offsets(): List<LikelyOffset> =
            if (offset == null) emptyList()
            else if (parts.isEmpty()) listOf(LikelyOffset(null, round2(offset), used.size))
            else DayPart.entries.map { p -> LikelyOffset(p, round2(offsetAt(p)!!), used.count { it.part == p }) }
    }

    /** The offsets from [all] pairs (newest [MAX_PAIRS] of them), robustly: medians, with the outliers left out. */
    fun calibrate(all: List<Pair>): Calibration {
        val pairs = all.sortedBy { it.at }.takeLast(MAX_PAIRS)
        if (pairs.isEmpty()) return Calibration(emptyList(), 0, null, emptyMap(), null)
        // Each part of the day with enough pairs is checked for odd ones against its own; the rest against every pair.
        val kept = pairs.groupBy { if (pairs.count { p -> p.part == it.part } >= PART_MIN_PAIRS) it.part else null }
            .flatMap { (part, group) -> withoutOutliers(group, if (part == null) pairs else group) }
            .sortedBy { it.at }
        val offset = AlertRules.median(kept.map { it.offset })
        val parts = DayPart.entries.mapNotNull { p ->
            val inPart = kept.filter { it.part == p }
            if (inPart.size >= PART_MIN_PAIRS && inPart.map { it.day }.distinct().size >= PART_MIN_DAYS) p to AlertRules.median(inPart.map { it.offset }) else null
        }.toMap()
        // Each part its own only when both have one: otherwise the other's "every pair" would mostly be the first part's again.
        val split = if (parts.size == DayPart.entries.size) parts else emptyMap()
        val residuals = kept.map { abs(it.offset - (split[it.part] ?: offset)) }
        val spread = maxOf(MIN_SPREAD, 1.4826 * AlertRules.median(residuals))
        return Calibration(kept, pairs.size - kept.size, offset, split, round1(spread))
    }

    /** [group] without the pairs far from the median of [against] (with fewer than three to go by, none are left out). */
    private fun withoutOutliers(group: List<Pair>, against: List<Pair>): List<Pair> {
        if (against.size < 3) return group
        val median = AlertRules.median(against.map { it.offset })
        val mad = AlertRules.median(against.map { abs(it.offset - median) })
        val spread = maxOf(1.4826 * mad, MIN_OUTLIER_SPREAD)
        return group.filter { abs(it.offset - median) <= OUTLIER_SPREADS * spread }
    }

    /** The likely body temperature (°C) for a skin reading of [skin] at [at], or null without an offset. */
    fun estimate(calibration: Calibration, skin: Double, at: Long, zone: Days): Double? =
        calibration.offsetAt(part(at, zone))?.let { round1(skin + it) }

    /**
     * The window's estimates from [deviceId]'s skin readings (outside workouts), oldest first, at
     * most one every 10 minutes (as charts draw them).
     */
    fun line(calibration: Calibration, skin: List<StoredSample>, deviceId: String, workouts: List<LongRange>, zone: Days): List<RecentPoint> =
        skin.filter { it.deviceId == deviceId && it.metric == Metric.SKIN_TEMPERATURE && skinValue(it.value) && !inWorkout(workouts, it.start) }
            .sortedBy { it.start }
            .mapNotNull { s -> estimate(calibration, s.value, s.start, zone)?.let { RecentPoint(s.start, it) } }
            .let { com.health.server.health.RecentService.thinned(it) }
            .map { it.copy(value = round1(it.value)) }

    /** The worn device whose skin reading is the latest in [skin], or null. */
    fun latestDevice(skin: List<StoredSample>): String? =
        skin.filter { it.metric == Metric.SKIN_TEMPERATURE && skinValue(it.value) }.maxByOrNull { it.start }?.deviceId

    private fun round1(v: Double) = (v * 10).roundToInt() / 10.0
    private fun round2(v: Double) = (v * 100).roundToInt() / 100.0
}
