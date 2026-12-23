package com.health.api

import kotlin.math.roundToInt

/*
 * The most urgent health alerts, worked out on the phone from the readings it has just collected,
 * for when the server can't be reached (no signal, a server that's down). Pure: nothing here needs
 * the server's database or the person's history, only device readings.
 *
 * These are the server's own urgent rules (server/…/insights/AlertRules.kt and ExtraRules.kt),
 * kept apart from them on purpose and checked against them by the server's UrgentRulesAgreeTest:
 * the same thresholds, the same spells, the same keys. Only "could need care now" is here (the
 * emergency alarm's level); everything gentler waits for the server. A fever with a fast heart
 * rate and fast breathing is left to the server (it needs the night's resting rate).
 */

/** One reading as the phone has it: from which device (and whether it's a chest strap, whose heart rate is used where it measured). */
data class UrgentSample(
    val device: String,
    val strap: Boolean,
    val metric: Metric,
    val start: Long,
    val end: Long? = null,
    val value: Double,
)

/** What the rules look at. [asleep] and [workouts] are spans (start..end); readings are the last [lookbackMs] or so. */
data class UrgentInput(
    val now: Long,
    val samples: List<UrgentSample>,
    val asleep: List<LongRange> = emptyList(),
    val workouts: List<LongRange> = emptyList(),
    val bloodPressure: List<BloodPressure> = emptyList(),
    val glucose: List<GlucoseReading> = emptyList(),
    val settings: AlertSettings = AlertSettings(),
    val lookbackMs: Long = 36 * 3_600_000L,
)

/** An urgent alert worked out on the phone. [key] is the server's own for the same spell. */
data class UrgentAlert(
    val key: String,
    val kind: AlertKind,
    val title: String,
    val body: String,
    /** Starts with when to call emergency services, as every urgent alert's does. */
    val advice: String,
    val start: Long,
    val end: Long? = null,
)

object UrgentRules {
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE

    // The server's numbers (AlertRules and ExtraRules), each checked against them by a test.
    const val SUSTAIN_MS = 9 * MINUTE
    const val MIN_READINGS = 3
    const val GAP_MS = 20 * MINUTE
    const val ACTIVE_STEPS_PER_MIN = 10.0
    const val RECOVERING_STEPS_PER_MIN = 30.0
    const val URGENT_HEART_RATE = 150.0

    /** Awake, a spell this low or under, from a strap or two devices agreeing (AlertRules.URGENT_LOW_HEART_RATE). */
    const val URGENT_LOW_HEART_RATE = 35.0

    /** What a very low heart rate while awake says to do (the server's alert says the same). */
    const val LOW_HEART_ADVICE = "If you feel dizzy, faint, confused, short of breath or have chest pain, or you fainted, call your local emergency number now. " +
        "If you feel well, it's still worth calling a doctor or a nurse line today: a heart this slow while awake is worth checking."
    const val OXYGEN_LOW = 92.0
    const val OXYGEN_URGENT = 88.0
    const val BP_CRISIS_SYSTOLIC = 180
    const val BP_CRISIS_DIASTOLIC = 120
    const val GLUCOSE_LOW = 3.9

    /** Under 3.0 mmol/L (54 mg/dL): a severe low. */
    const val GLUCOSE_SEVERE_LOW = 3.0

    /** A thermometer's fever (ExtraRules.THERMOMETER_FEVER_C): a spell of readings this high or more. */
    const val THERMOMETER_FEVER_C = 38.0

    /** A fever that reaches this could need care now (ExtraRules.THERMOMETER_URGENT_C). */
    const val THERMOMETER_URGENT_C = 40.0

    /** This low or under is too cold for the body (ExtraRules.THERMOMETER_LOW_C). */
    const val THERMOMETER_LOW_C = 35.0

    /** Fever readings further apart than this are two fevers (ExtraRules.FEVER_GAP_MS). */
    const val FEVER_GAP_MS = 24 * HOUR

    /** Low readings further apart than this are two alerts (ExtraRules.LOW_GAP_MS). */
    const val LOW_GAP_MS = 12 * HOUR

    const val EMERGENCY = "If you have chest pain or pressure, feel faint, are very short of breath, or your heart is racing and won't settle, call your local emergency number now."

    /**
     * What the phone has collected ([batches], as it sends them) as the rules' input: each device
     * known by its kind and identifier, a chest strap's heart rate preferred where it measured.
     */
    fun inputOf(batches: List<IngestBatch>, settings: AlertSettings, now: Long): UrgentInput = UrgentInput(
        now = now,
        samples = batches.flatMap { b ->
            val device = "${b.device.kind.name}:${b.device.identifier}"
            val strap = b.device.kind == DeviceKind.HEART_RATE_STRAP
            b.samples.map { UrgentSample(device, strap, it.metric, it.start, it.end, it.value) }
        },
        asleep = batches.flatMap { b -> b.sleep.map { it.start..it.end } },
        workouts = batches.flatMap { b -> b.workouts.map { it.start..it.end } },
        bloodPressure = batches.flatMap { it.bloodPressure },
        glucose = batches.flatMap { it.glucose },
        settings = settings,
    )

    /** Every urgent alert in [i]; none with alerts off. Each extra alert only where the person turned it on. */
    fun check(i: UrgentInput): List<UrgentAlert> {
        if (!i.settings.enabled) return emptyList()
        val x = i.settings.extras
        return highHeart(i) + lowHeart(i) +
            (if (x.oxygenAtRest) oxygenAtRest(i) else emptyList()) +
            (if (x.bloodPressure) bloodPressure(i) else emptyList()) +
            (if (x.glucose) glucose(i) else emptyList()) +
            (if (x.thermometerReadings) temperature(i) else emptyList())
    }

    // ---- The server's helpers, as they are there ----

    data class Spell(val points: List<Point>) {
        val start get() = points.first().t
        val end get() = points.last().t
        val values get() = points.map { it.v }
    }

    fun spells(points: List<Point>, sustainMs: Long = SUSTAIN_MS, gapMs: Long = GAP_MS, minReadings: Int = MIN_READINGS, test: (Double) -> Boolean): List<Spell> {
        val out = mutableListOf<Spell>()
        var run = mutableListOf<Point>()
        fun close() {
            if (run.size >= minReadings && run.last().t - run.first().t >= sustainMs) out += Spell(run)
            run = mutableListOf()
        }
        for (p in points) {
            if (!test(p.v) || (run.isNotEmpty() && p.t - run.last().t > gapMs)) close()
            if (test(p.v)) run += p
        }
        close()
        return out
    }

    fun smoothed(points: List<Point>): List<Point> = points.mapIndexed { n, p ->
        val near = points.subList(maxOf(0, n - 1), minOf(points.size, n + 2)).map { it.v }.sorted()
        Point(p.t, near[near.size / 2])
    }

    fun median(values: List<Double>): Double = values.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }

    /** Heart rate a minute at a time: a strap's alone where it measured, else each device's average, averaged; then smoothed. */
    fun heartLine(i: UrgentInput): List<Point> {
        val from = i.now - i.lookbackMs
        val heart = i.samples.filter { it.metric == Metric.HEART_RATE && it.start >= from && it.value in 25.0..230.0 }
        val line = heart.groupBy { it.start.floorDiv(MINUTE) }.toSortedMap().map { (bucket, list) ->
            val used = list.filter { it.strap }.ifEmpty { list }
            Point(bucket * MINUTE, used.groupBy { it.device }.values.map { l -> l.sumOf { it.value } / l.size }.average())
        }
        return smoothed(line)
    }

    /** Steps a minute over [range]; null when no device counted steps nearby. */
    fun stepsPerMinute(i: UrgentInput, range: LongRange): Double? {
        val steps = i.samples.filter { it.metric == Metric.STEPS }
        val near = steps.any { (it.end ?: it.start) >= range.first - 2 * HOUR && it.start <= range.last + 2 * HOUR }
        if (!near) return null
        val counted = steps.groupBy { it.device }.values.maxOfOrNull { list ->
            list.sumOf { s ->
                val end = maxOf(s.end ?: (s.start + MINUTE), s.start + 1)
                val overlap = (minOf(end, range.last) - maxOf(s.start, range.first)).coerceAtLeast(0)
                s.value * overlap / (end - s.start)
            }
        } ?: 0.0
        return counted / ((range.last - range.first).coerceAtLeast(MINUTE) / MINUTE.toDouble())
    }

    private fun asleepDuring(i: UrgentInput, start: Long, end: Long) = i.asleep.any { it.first - 15 * MINUTE <= end && it.last + 15 * MINUTE >= start }
    private fun asleepAt(i: UrgentInput, t: Long) = i.asleep.any { t in it }
    private fun inWorkout(i: UrgentInput, t: Long) = i.workouts.any { w -> t >= w.first && t <= w.last + HOUR }

    private fun atRest(i: UrgentInput, t: Long): Boolean {
        if (inWorkout(i, t)) return false
        if (asleepAt(i, t)) return true
        val steps = stepsPerMinute(i, t - 10 * MINUTE..t + MINUTE)
        return steps == null || steps <= ACTIVE_STEPS_PER_MIN
    }

    private fun <T> runs(items: List<T>, at: (T) -> Long, gap: Long): List<List<T>> {
        val out = mutableListOf<MutableList<T>>()
        for (x in items.sortedBy(at)) {
            val last = out.lastOrNull()
            if (last != null && at(x) - at(last.last()) <= gap) last += x else out += mutableListOf(x)
        }
        return out
    }

    private fun minutes(ms: Long): String = "${(ms / MINUTE).coerceAtLeast(1)} minutes"

    // ---- Heart rate: high at rest, from a strap or two devices agreeing ----

    fun highHeart(i: UrgentInput): List<UrgentAlert> {
        val threshold = i.settings.highHeartRate.toDouble()
        return spells(heartLine(i)) { it >= threshold }.mapNotNull { spell ->
            val asleep = asleepDuring(i, spell.start, spell.end)
            if (i.workouts.any { w -> w.first <= spell.end && w.last + 30 * MINUTE >= spell.start }) return@mapNotNull null
            val during = stepsPerMinute(i, spell.start - 10 * MINUTE..spell.end + MINUTE)
            val before = stepsPerMinute(i, spell.start - 20 * MINUTE..spell.start)
            if (!asleep && during != null && (during > ACTIVE_STEPS_PER_MIN || (before ?: 0.0) > RECOVERING_STEPS_PER_MIN)) return@mapNotNull null
            val ids = i.samples.filter { it.metric == Metric.HEART_RATE && it.start in spell.start..spell.end + MINUTE && it.value >= threshold }.map { it.device }.distinct()
            val strap = i.samples.any { it.strap && it.device in ids }
            val typical = median(spell.values)
            if (typical < URGENT_HEART_RATE || !(strap || ids.size >= 2)) return@mapNotNull null
            UrgentAlert(
                key = "high-heart:${spell.start / (30 * MINUTE)}",
                kind = AlertKind.HIGH_HEART_RATE,
                title = "Your heart rate stayed high at rest",
                body = "It was around ${typical.roundToInt()} bpm for ${minutes(spell.end - spell.start)}, ${if (asleep) "while you were asleep" else "while you were still"}. Worked out on this phone while your server couldn't be reached.",
                advice = "$EMERGENCY If you feel well, it's still worth calling a doctor or a nurse line today and telling them about it.",
                start = spell.start, end = spell.end,
            )
        }
    }

    // ---- Heart rate: very low while awake, from a strap or two devices agreeing ----

    fun lowHeart(i: UrgentInput): List<UrgentAlert> {
        val threshold = i.settings.lowHeartRate.toDouble()
        return spells(heartLine(i)) { it <= threshold }.mapNotNull { spell ->
            if (asleepDuring(i, spell.start, spell.end)) return@mapNotNull null
            val ids = i.samples.filter { it.metric == Metric.HEART_RATE && it.start in spell.start..spell.end + MINUTE && it.value <= threshold }.map { it.device }.distinct()
            val strap = i.samples.any { it.strap && it.device in ids }
            val typical = median(spell.values)
            if (typical > URGENT_LOW_HEART_RATE || !(strap || ids.size >= 2)) return@mapNotNull null
            UrgentAlert(
                key = "low-heart:${spell.start / (30 * MINUTE)}",
                kind = AlertKind.LOW_HEART_RATE,
                title = "Your heart rate stayed low while you were awake",
                body = "It was around ${typical.roundToInt()} bpm for ${minutes(spell.end - spell.start)}. Worked out on this phone while your server couldn't be reached.",
                advice = LOW_HEART_ADVICE,
                start = spell.start, end = spell.end,
            )
        }
    }

    // ---- Blood oxygen at rest: three low readings in an hour, any at 88% or under ----

    fun oxygenAtRest(i: UrgentInput): List<UrgentAlert> {
        val from = i.now - i.lookbackMs
        val readings = i.samples.filter { it.metric == Metric.SPO2 && it.value in 70.0..100.0 && it.start >= from && !asleepAt(i, it.start) && atRest(i, it.start) }
            .sortedBy { it.start }
        val out = mutableListOf<UrgentAlert>()
        var after = Long.MIN_VALUE
        for (a in readings) {
            if (a.start <= after || a.value > OXYGEN_LOW) continue
            val within = readings.filter { it.start in a.start..a.start + HOUR && it.value <= OXYGEN_LOW }
            if (within.size < 3) continue
            after = within.last().start
            val lowest = within.minOf { it.value }
            if (lowest > OXYGEN_URGENT) continue
            out += UrgentAlert(
                key = "oxygen-rest:${a.start / HOUR}",
                kind = AlertKind.LOW_OXYGEN,
                title = "Your blood oxygen read very low while you were resting",
                body = "${within.size} readings within an hour were ${OXYGEN_LOW.roundToInt()}% or under (lowest ${lowest.roundToInt()}%), while you were awake and still. Devices on a finger or wrist can misread with cold hands, nail polish or movement.",
                advice = "If you're short of breath, confused, or your lips or face look blue or grey, call your local emergency number now. " +
                    "Otherwise, sit still for a few minutes with warm hands and re-check: if it's still ${OXYGEN_URGENT.roundToInt()}% or under, get medical help now (a doctor, a nurse line, or an emergency department).",
                start = a.start, end = within.last().start,
            )
        }
        return out
    }

    // ---- Blood pressure from a cuff: 180/120 or higher ----

    fun bloodPressure(i: UrgentInput): List<UrgentAlert> {
        val from = i.now - i.lookbackMs
        val crisis = i.bloodPressure.filter { it.at >= from && it.systolic in 40..300 && it.diastolic in 20..200 }
            .filter { it.systolic >= BP_CRISIS_SYSTOLIC || it.diastolic >= BP_CRISIS_DIASTOLIC }
        return runs(crisis, { it.at }, HOUR).map { run ->
            val first = run.first()
            UrgentAlert(
                key = "bp-high:${first.at / HOUR}",
                kind = AlertKind.HIGH_BLOOD_PRESSURE,
                title = "Your blood pressure read very high",
                body = "It read ${run.joinToString(", then ") { "${it.systolic}/${it.diastolic}" }}. $BP_CRISIS_SYSTOLIC/$BP_CRISIS_DIASTOLIC or higher is very high. A cuff that's the wrong size, talking, or having just moved can push a reading up.",
                advice = "If you have chest pain, shortness of breath, back pain, numbness or weakness, a change in your vision or trouble speaking, call your local emergency number now. " +
                    "Otherwise, sit quietly for 5 minutes and re-check. If it's still $BP_CRISIS_SYSTOLIC/$BP_CRISIS_DIASTOLIC or higher, contact your doctor straight away.",
                start = first.at, end = run.last().at.takeIf { run.size > 1 },
            )
        }
    }

    // ---- Glucose from a meter: under 3.0 mmol/L (54 mg/dL) ----

    fun glucose(i: UrgentInput): List<UrgentAlert> {
        val from = i.now - i.lookbackMs
        val readings = i.glucose.filter { it.at >= from && it.mmolL in 0.5..50.0 }.sortedBy { it.at }
        return runs(readings.filter { it.mmolL < GLUCOSE_LOW }, { it.at }, HOUR).mapNotNull { run ->
            val lowest = run.minOf { it.mmolL }
            if (lowest >= GLUCOSE_SEVERE_LOW) return@mapNotNull null
            UrgentAlert(
                key = "glucose-low:${run.first().at / HOUR}",
                kind = AlertKind.LOW_GLUCOSE,
                title = "Your blood glucose read very low",
                body = "It read ${"%.1f".format(java.util.Locale.ROOT, lowest)} mmol/L (${(lowest * 18.016).roundToInt()} mg/dL). A sensor pressed on in your sleep can read low, so re-check with a finger-prick if you can.",
                advice = "If you can't safely eat or drink, are very drowsy or confused, or have a seizure, someone should call your local emergency number now (and give glucagon if you have it). " +
                    "Treat it now: 15 g of fast-acting sugar, such as glucose tablets or a small glass of juice, then re-check in 15 minutes.",
                start = run.first().at, end = run.last().at.takeIf { run.size > 1 },
            )
        }
    }

    // ---- What a thermometer says: a fever reaching 40 °C, or 35 °C or under ----

    private fun c(v: Double) = "%.1f".format(java.util.Locale.ROOT, v)
    private fun both(v: Double) = "${c(v)} °C (${c(v * 1.8 + 32)} °F)"

    fun temperature(i: UrgentInput): List<UrgentAlert> {
        val from = i.now - i.lookbackMs
        val readings = i.samples.filter { it.metric == Metric.BODY_TEMPERATURE && it.value in 30.0..45.0 }.sortedBy { it.start }
        val fevers = runs(readings.filter { it.value >= THERMOMETER_FEVER_C }, { it.start }, FEVER_GAP_MS).mapNotNull { run ->
            val first = run.first()
            val latest = readings.last { it.start in first.start..run.last().start + FEVER_GAP_MS }
            val highest = run.maxBy { it.value }
            if (latest.start < from || highest.value < THERMOMETER_URGENT_C) return@mapNotNull null
            UrgentAlert(
                key = "temperature:${first.start / (30 * MINUTE)}",
                kind = AlertKind.POSSIBLE_FEVER,
                title = "Your temperature read very high",
                body = "A thermometer read ${both(highest.value)}.",
                advice = "If it still reads ${both(THERMOMETER_URGENT_C)} or more when you re-check straight away, or you have a stiff neck, confusion, a rash that doesn't fade when you press a glass on it, trouble breathing, chest pain or a seizure, or feel very drowsy, call your local emergency number now. " +
                    "If the re-check is lower and you otherwise feel all right, call a doctor or a nurse line now. Meanwhile, rest, drink plenty and take off extra layers.",
                start = first.start, end = latest.start.takeIf { it != first.start },
            )
        }
        val lows = runs(readings.filter { it.value <= THERMOMETER_LOW_C }, { it.start }, LOW_GAP_MS).filter { it.last().start >= from }.map { run ->
            val lowest = run.minBy { it.value }
            UrgentAlert(
                key = "temperature-low:${run.first().start / (30 * MINUTE)}",
                kind = AlertKind.LOW_TEMPERATURE,
                title = "Your temperature read very low",
                body = "A thermometer read ${both(lowest.value)}. A thermometer can read low under the arm, on a cold forehead, or just after a cold drink.",
                advice = "If you're confused, very drowsy, slurring your words, breathing slowly, or shivering hard and can't warm up, call your local emergency number now. " +
                    "Otherwise, get somewhere warm, change out of anything wet, wrap up and have a warm (not hot) drink, then re-check the same way in 15 minutes. " +
                    "If it still reads ${both(THERMOMETER_LOW_C)} or under, get medical help now: call your local emergency number or go to an emergency department.",
                start = run.first().start, end = run.last().start.takeIf { run.size > 1 },
            )
        }
        return fevers + lows
    }

    // ---- Telling the same alert apart ----

    /** How near two alerts of one kind have to be to be the same one (the server's spell may start a little earlier or later). */
    const val SAME_WINDOW_MS = 90 * MINUTE

    /** Whether [alert] (the server's, from later) is the one the phone already worked out as [mine]: the same kind, at about the same time. */
    fun same(alert: HealthAlert, mine: UrgentAlert): Boolean =
        sameAs(alert.kind, alert.start, alert.end, mine.kind, mine.start, mine.end)

    /** [same], from what the phone keeps of its own alerts (kind and times only). */
    fun sameAs(kind: AlertKind, start: Long, end: Long?, myKind: AlertKind, myStart: Long, myEnd: Long?): Boolean {
        if (kind != myKind) return false
        val a = start..(end ?: start).coerceAtLeast(start)
        val b = myStart..(myEnd ?: myStart).coerceAtLeast(myStart)
        return a.first <= b.last + SAME_WINDOW_MS && b.first <= a.last + SAME_WINDOW_MS
    }
}
