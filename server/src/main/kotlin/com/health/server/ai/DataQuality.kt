package com.health.server.ai

import com.health.api.AiFix
import com.health.api.AiFixKind
import com.health.api.AppPage
import com.health.api.Device
import com.health.api.DeviceKind
import com.health.api.Metric
import com.health.api.Module
import com.health.api.SleepSession
import com.health.api.Units
import com.health.api.Workout
import com.health.server.health.StoredSample
import com.health.server.util.Days
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The app's own checks on a person's data, with no AI and nothing leaving the server: a device that
 * stopped sending, something entered twice, a reading that can't be right (a weight typo, a ring's
 * 250 bpm, a temperature entered in the other unit), a device's clock running ahead, and a scale two
 * people share. Each says what it saw plainly and, where the app can put it right, offers a fix
 * through the endpoint that already does it, asked first; it never changes anything itself. Pure:
 * tested without a server.
 */
object DataQuality {
    const val LOOKBACK_DAYS = 30
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    data class Input(
        val now: Long,
        val days: Days,
        val units: Units,
        val devices: List<Device>,
        /** The last [LOOKBACK_DAYS] of weight, heart rate, blood oxygen and temperature readings (and a little after now). */
        val samples: List<StoredSample>,
        val sleep: List<SleepSession>,
        val workouts: List<Workout>,
        /** When each device last recorded anything (samples, nights, workouts), by device id, and on how many of the last [LOOKBACK_DAYS] days. */
        val activity: Map<String, Pair<Long, Int>> = emptyMap(),
    )

    /** One thing found. [key] stays the same while it's the same thing, so it's shown once. */
    data class Finding(val key: String, val title: String, val body: String, val module: Module?, val fix: AiFix?)

    fun find(input: Input): List<Finding> = (
        gaps(input) + clocks(input) + sharedScales(input) + weights(input) + impossible(input) + doubleNights(input) + doubleWorkouts(input)
        ).distinctBy { it.key }

    private val DAY_FMT = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
    private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

    private fun Input.day(at: Long) = days.dateOf(at).format(DAY_FMT)
    private fun Input.time(at: Long) = java.time.Instant.ofEpochMilli(at).atZone(days.zone).format(TIME_FMT)
    private fun Input.weight(kg: Double) = if (units == Units.IMPERIAL) "${InsightDigest.fmt(kg * 2.20462, 1)} lb" else "${InsightDigest.fmt(kg, 1)} kg"

    private val OPEN_DEVICES = AiFix(AiFixKind.OPEN, "Open Devices", page = AppPage.DEVICES)

    /** A device that sent something most days, and nothing for two days now. */
    private fun gaps(input: Input): List<Finding> = input.devices.filter { it.kind != DeviceKind.MANUAL }.mapNotNull { d ->
        val (last, activeDays) = input.activity[d.id] ?: return@mapNotNull null
        val quiet = input.now - last
        if (activeDays < 7 || quiet < 2 * DAY || quiet > LOOKBACK_DAYS * DAY) return@mapNotNull null
        Finding(
            "gap:${d.id}:${input.days.dateOf(last)}",
            "Nothing from ${d.name} since ${input.day(last)}",
            "It sent something on $activeDays of the last $LOOKBACK_DAYS days, and nothing since ${input.day(last)} at ${input.time(last)}. " +
                "It may need charging, or the phone may need to see it again. What it missed while away can come in when it syncs, if it kept it.",
            null, OPEN_DEVICES,
        )
    }

    /** Readings or nights from later than now: the device's clock is ahead. */
    private fun clocks(input: Input): List<Finding> {
        val ahead = input.samples.filter { !it.manual && it.start > input.now + 15 * MINUTE }.groupBy { it.deviceId }.map { (id, s) -> id to s.maxOf { it.start } } +
            input.sleep.filter { !it.manual && it.deviceId != null && it.end > input.now + 15 * MINUTE }.groupBy { it.deviceId!! }.map { (id, s) -> id to s.maxOf { it.end } }
        return ahead.groupBy({ it.first }, { it.second }).mapNotNull { (id, times) ->
            val device = input.devices.firstOrNull { it.id == id } ?: return@mapNotNull null
            val hours = (times.max() - input.now) / HOUR.toDouble()
            Finding(
                "clock:$id",
                "${device.name}'s clock looks ahead",
                "It sent readings timed ${if (hours >= 1) "about ${InsightDigest.fmt(hours, 0)} hours" else "a little"} after now. Its clock (or its time zone) may be set wrong; " +
                    "syncing it with the phone usually sets it again. Until then, its readings may land on the wrong day.",
                null, OPEN_DEVICES,
            )
        }
    }

    private fun weighIns(input: Input) = input.samples.filter { it.metric == Metric.WEIGHT && it.value > 0 && it.start <= input.now + 15 * MINUTE }

    /** One scale's weigh-ins in two groups far apart, each several times: two people on one scale. */
    fun sharedScale(values: List<Double>): Pair<Double, Double>? {
        if (values.size < 6) return null
        val sorted = values.sorted()
        // The widest gap between neighbours splits them in two.
        val (i, gap) = (1 until sorted.size).map { it to sorted[it] - sorted[it - 1] }.maxByOrNull { it.second } ?: return null
        val low = sorted.subList(0, i)
        val high = sorted.subList(i, sorted.size)
        if (low.size < 3 || high.size < 3) return null
        val lowMid = median(low)
        val highMid = median(high)
        if (gap < 0.08 * lowMid || highMid < 1.15 * lowMid) return null
        // Each group tight around its middle (one person's weight moves a few percent in a month).
        if (low.any { abs(it - lowMid) > 0.06 * lowMid } || high.any { abs(it - highMid) > 0.06 * highMid }) return null
        return lowMid to highMid
    }

    private fun sharedScales(input: Input): List<Finding> = weighIns(input).filter { !it.manual }.groupBy { it.deviceId }.mapNotNull { (id, s) ->
        val (low, high) = sharedScale(s.map { it.value }) ?: return@mapNotNull null
        val name = s.first().deviceName
        Finding(
            "shared-scale:$id",
            "$name may be weighing two people",
            "Its weigh-ins fall into two groups, around ${input.weight(low)} and around ${input.weight(high)}, as if two people use it. " +
                "Most scales can tell people apart with a profile on the scale or in its app: set that up, and only yours will come here. " +
                "The app hasn't changed anything; your weight trend may look jumpy until then.",
            Module.BODY, OPEN_DEVICES,
        )
    }

    /** A weigh-in far from the others (a slip of a digit), and one entered by hand right after a scale's. */
    private fun weights(input: Input): List<Finding> {
        val all = weighIns(input)
        val shared = all.filter { !it.manual }.groupBy { it.deviceId }.filterValues { s -> sharedScale(s.map { it.value }) != null }.keys
        val out = mutableListOf<Finding>()
        for (w in all) {
            if (w.deviceId in shared) continue
            val others = all.filter { it.id != w.id }.map { it.value }
            if (others.size < 3) continue
            val usual = median(others)
            if (abs(w.value - usual) > 0.2 * usual) {
                out += Finding(
                    "weight-slip:${w.id}",
                    "A weight of ${input.weight(w.value)} looks like a slip",
                    "On ${input.day(w.start)} at ${input.time(w.start)}${if (w.manual) ", entered by hand" else ", from ${w.deviceName}"}. Your other weigh-ins are around ${input.weight(usual)}." +
                        if (w.manual) " If it was a typo, it can go." else " A device's own reading can't be deleted here; if it keeps happening, check how the scale is set up.",
                    Module.BODY,
                    if (w.manual) AiFix(AiFixKind.DELETE_MEASUREMENT, "Delete that entry", "Delete the weight you entered on ${input.day(w.start)} at ${input.time(w.start)} (${input.weight(w.value)})? This can't be undone.", w.id.toString())
                    else AiFix(AiFixKind.OPEN, "Open Body", page = AppPage.BODY),
                )
            }
        }
        // Entered by hand within two hours of a scale's weigh-in, the same within a little: the same weigh-in twice.
        for (m in all.filter { it.manual }) {
            val twin = all.firstOrNull { !it.manual && abs(it.start - m.start) <= 2 * HOUR && abs(it.value - m.value) <= 0.3 } ?: continue
            out += Finding(
                "weight-twice:${m.id}",
                "The same weigh-in, twice",
                "You entered ${input.weight(m.value)} on ${input.day(m.start)} at ${input.time(m.start)}, and ${twin.deviceName} sent ${input.weight(twin.value)} at ${input.time(twin.start)}. " +
                    "Both count toward your weight until one goes.",
                Module.BODY,
                AiFix(AiFixKind.DELETE_MEASUREMENT, "Delete the one you entered", "Delete the weight you entered on ${input.day(m.start)} at ${input.time(m.start)} (${input.weight(m.value)})? The scale's stays. This can't be undone.", m.id.toString()),
            )
        }
        return out
    }

    /** Readings no body gives: a heart rate past 230 or under 25, blood oxygen under 50 or past 100, a temperature outside 30–44 °C. */
    private fun impossible(input: Input): List<Finding> {
        val out = mutableListOf<Finding>()
        val odd = input.samples.filter { s ->
            when (s.metric) {
                Metric.HEART_RATE -> s.value > 230 || (s.value in 0.1..24.9)
                Metric.SPO2 -> s.value > 100.5 || (s.value in 0.1..49.9)
                Metric.BODY_TEMPERATURE -> s.value < 30 || s.value > 44
                else -> false
            }
        }
        // A device's: one finding a device and kind a day. One entered by hand: its own, with a fix.
        odd.filter { !it.manual }.groupBy { Triple(it.deviceId, it.metric, input.days.dateOf(it.start)) }.forEach { (k, list) ->
            val s = list.maxByOrNull { abs(it.value - typical(it.metric)) }!!
            out += Finding(
                "impossible:${k.first}:${k.second}:${k.third}",
                "${s.deviceName} read ${reading(s)}",
                "On ${input.day(s.start)} at ${input.time(s.start)}${if (list.size > 1) ", and ${list.size - 1} more like it that day" else ""}. " +
                    "That's outside what a body gives, so it's most likely a misread: a loose fit, movement, or a cold hand. " +
                    "If you felt unwell then, trust that over any reading. The app can't delete a device's own readings.",
                null, AiFix(AiFixKind.OPEN, "Open Body", page = AppPage.BODY),
            )
        }
        odd.filter { it.manual }.forEach { s ->
            val fahrenheit = s.metric == Metric.BODY_TEMPERATURE && s.value in 93.0..110.0
            out += Finding(
                "impossible-entry:${s.id}",
                if (fahrenheit) "A temperature that looks like °F" else "An entry of ${reading(s)} looks like a slip",
                "You entered ${reading(s)} on ${input.day(s.start)} at ${input.time(s.start)}." +
                    (if (fahrenheit) " Temperatures here are kept in °C, so it may have gone in as the other unit." else "") + " If it was a slip, it can go.",
                null,
                AiFix(AiFixKind.DELETE_MEASUREMENT, "Delete that entry", "Delete the ${s.metric.label.lowercase()} you entered on ${input.day(s.start)} at ${input.time(s.start)} (${reading(s)})? This can't be undone.", s.id.toString()),
            )
        }
        return out
    }

    private fun typical(m: Metric) = when (m) {
        Metric.HEART_RATE -> 70.0
        Metric.SPO2 -> 97.0
        else -> 36.8
    }

    private fun reading(s: StoredSample) = when (s.metric) {
        Metric.HEART_RATE -> "${InsightDigest.fmt(s.value, 0)} bpm"
        Metric.SPO2 -> "${InsightDigest.fmt(s.value, 0)}% blood oxygen"
        Metric.BODY_TEMPERATURE -> "${InsightDigest.fmt(s.value, 1)} °C"
        else -> InsightDigest.fmt(s.value, 1)
    }

    /** A night entered by hand over one a device recorded (or one device's night twice). */
    private fun doubleNights(input: Input): List<Finding> {
        val nights = input.sleep.filter { it.id != null && it.end > it.start }
        val out = mutableListOf<Finding>()
        for (i in nights.indices) for (j in i + 1 until nights.size) {
            val a = nights[i]
            val b = nights[j]
            val sameDevice = a.deviceId != null && a.deviceId == b.deviceId
            if (!(a.manual || b.manual || sameDevice)) continue
            val overlap = min(a.end, b.end) - max(a.start, b.start)
            if (overlap < 0.5 * min(a.end - a.start, b.end - b.start)) continue
            // The one to go: the one entered by hand, or the shorter of one device's two.
            val gone = when {
                a.manual && !b.manual -> a
                b.manual && !a.manual -> b
                else -> if (a.end - a.start <= b.end - b.start) a else b
            }
            val kept = if (gone === a) b else a
            out += Finding(
                "night-twice:${gone.id}",
                "The night of ${input.day(gone.start)}, twice",
                "${if (gone.manual) "A night you entered" else "A night from ${gone.source ?: "the same device"}"} (${input.time(gone.start)} to ${input.time(gone.end)}) overlaps " +
                    "${if (kept.manual) "one you entered" else "one from ${kept.source ?: "a device"}"} (${input.time(kept.start)} to ${input.time(kept.end)}).",
                Module.SLEEP,
                AiFix(AiFixKind.DELETE_SLEEP, "Delete the ${if (gone.manual) "one you entered" else "shorter one"}", "Delete the night from ${input.time(gone.start)} to ${input.time(gone.end)} on ${input.day(gone.start)}? The other stays. This can't be undone.", gone.id),
            )
        }
        return out.distinctBy { it.key }
    }

    /** A workout entered by hand that a device also recorded (same kind, starting within ten minutes). */
    private fun doubleWorkouts(input: Input): List<Finding> {
        val list = input.workouts.filter { it.id != null }
        val out = mutableListOf<Finding>()
        for (m in list.filter { it.manual }) {
            val twin = list.firstOrNull { it !== m && it.type == m.type && abs(it.start - m.start) <= 10 * MINUTE } ?: continue
            out += Finding(
                "workout-twice:${m.id}",
                "${m.type.label} on ${input.day(m.start)}, twice",
                "You entered one at ${input.time(m.start)}, and ${if (twin.manual) "entered another" else "${twin.source ?: "a device"} recorded one"} at ${input.time(twin.start)}. " +
                    "Both count toward your activity until one goes.",
                Module.ACTIVITY,
                AiFix(AiFixKind.DELETE_WORKOUT, "Delete the one you entered", "Delete the ${m.type.label.lowercase()} you entered on ${input.day(m.start)} at ${input.time(m.start)}? This can't be undone.", m.id),
            )
        }
        return out.distinctBy { it.title }
    }

    fun median(values: List<Double>): Double {
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }
}
