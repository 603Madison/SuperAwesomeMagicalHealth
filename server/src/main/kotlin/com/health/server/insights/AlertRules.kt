package com.health.server.insights

import com.health.api.AlertKind
import com.health.api.AlertLevel
import com.health.api.AlertReading
import com.health.api.AlertSettings
import com.health.api.AlertTuning
import com.health.api.BloodPressure
import com.health.api.ExtraAlert
import com.health.api.GlucoseReading
import com.health.api.GlucoseUnit
import com.health.api.Units
import com.health.api.IllnessFeedback
import com.health.api.IllnessSensitivity
import com.health.api.IllnessSign
import com.health.api.Metric
import com.health.api.Point
import com.health.api.SleepSession
import com.health.server.health.StoredSample
import com.health.server.util.Days
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * When a reading is worth a heads-up, as pure functions: a heart rate that stays high at rest or
 * low while awake, a chest strap's irregular rhythm, blood oxygen that stays low, the signs of
 * coming down with something, and a resting heart rate that stays up.
 *
 * Each is careful in what it claims: consumer devices misread (a ring squeezed, a strap gone
 * dry), so a spell has to last, a reading at rest has to be at rest, and the words say what else
 * it could be. What could need care now says when to call emergency services, every time.
 */
object AlertRules {
    /** A spell has to last this long (from its first reading to its last). */
    const val SUSTAIN_MS = 9 * 60_000L
    /** And have this many readings. */
    const val MIN_READINGS = 3
    /** Readings further apart than this break a spell. */
    const val GAP_MS = 20 * 60_000L
    /** Walking is about 100 steps a minute; above this, someone wasn't at rest. */
    const val ACTIVE_STEPS_PER_MIN = 10.0
    /** Just before a spell, above this, someone was still getting their breath back. */
    const val RECOVERING_STEPS_PER_MIN = 30.0
    const val URGENT_HEART_RATE = 150.0

    /** Awake, a heart rate this low or lower for a spell, seen by a strap or two devices, is an emergency-level alert. */
    const val URGENT_LOW_HEART_RATE = 35.0
    const val IRREGULAR_SHARE = 50.0
    /** Nights of someone's own usual needed before comparing a night with it. */
    const val BASELINE_MIN = 7
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    /**
     * The emergency level: [AlertLevel.URGENT] alone (`AlertLevel.isEmergency`), whose advice always
     * starts with when to call emergency services. The phone's emergency alarm sounds for it and no
     * other level.
     */
    val EMERGENCY_LEVEL = AlertLevel.URGENT

    const val EMERGENCY ="If you have chest pain or pressure, feel faint, are very short of breath, or your heart is racing and won't settle, call your local emergency number now."

    data class Candidate(
        /** The same spell or night always has the same key, so it's one alert, brought up to date. */
        val key: String,
        val kind: AlertKind,
        val level: AlertLevel,
        val title: String,
        val body: String,
        val advice: String,
        val evidence: List<AlertReading>,
        val start: Long,
        val end: Long?,
        val devices: List<String>,
        /** For an alert on getting ill, the signs behind it (what the person's answer about it tunes). */
        val signs: List<IllnessSign> = emptyList(),
    )

    class Input(
        val now: Long,
        /** The last two days or so of heart rate, steps and a strap's rhythm; a week of blood oxygen. */
        val samples: List<StoredSample>,
        /** The last week's nights. */
        val sleep: List<SleepSession>,
        val workouts: List<LongRange>,
        val devices: Map<String, DeviceRef>,
        /** About five weeks of days, oldest first, the last being today. */
        val days: List<DayStats>,
        val luteal: Boolean,
        val settings: AlertSettings,
        val zone: Days,
        /** How far back spells are looked for. */
        val lookbackMs: Long = 36 * HOUR,
        /** What the person's answers have taught the illness check. */
        val tuning: IllnessTuning = IllnessTuning(),
        /** When the person's hormone therapy last changed (a dose or schedule, or one started), if they track it. */
        val hormoneChangeAt: Long? = null,
        /** Blood pressure readings (monitors and entries): the lookback for [ExtraAlert.BLOOD_PRESSURE], a month for a cuff's irregular-pulse flags. */
        val bloodPressure: List<BloodPressure> = emptyList(),
        /** Glucose readings from the lookback, for [ExtraAlert.GLUCOSE]. */
        val glucose: List<GlucoseReading> = emptyList(),
        /** When the person noted dizziness or faintness (Symptoms), around the lookback. */
        val dizzy: List<Long> = emptyList(),
        /** How the person reads temperatures and weights. */
        val units: Units = Units.METRIC,
        val glucoseUnit: GlucoseUnit = GlucoseUnit.MMOL_L,
        /**
         * The person's [AlertKind.POSSIBLE_FEVER] alerts from the last week or so, as kept: a
         * thermometer's reading takes over a skin-temperature one that isn't put away (one key per spell).
         */
        val kept: List<Kept> = emptyList(),
    ) {
        /** Within [HORMONE_WINDOW_DAYS] of a change to the person's hormone therapy: the illness check asks for one more sign. */
        val hormonesAdjusting: Boolean get() = hormoneChangeAt != null && hormoneChangeAt <= now && now - hormoneChangeAt < HORMONE_WINDOW_DAYS * DAY
    }

    /** An alert already kept, as a rule needs to know it: its key, when it was, and whether it's been put away. */
    data class Kept(val key: String, val start: Long, val end: Long?, val putAway: Boolean)

    fun detect(i: Input): List<Candidate> {
        if (!i.settings.enabled) return emptyList()
        val x = i.settings.extras
        // Low oxygen at rest extends the awake rule: where both see the same readings, it's one alert.
        val atRest = if (x.oxygenAtRest) ExtraRules.oxygenAtRest(i) else emptyList()
        val oxygen = oxygen(i).filterNot { o ->
            o.kind == AlertKind.LOW_OXYGEN && atRest.any { r -> o.start <= (r.end ?: r.start) + 30 * MINUTE && (o.end ?: o.start) >= r.start - 30 * MINUTE }
        } + atRest
        // A thermometer's readings (with either switch), taking over the skin's where they meet.
        val temperature = if (x.thermometerReadings) ExtraRules.temperature(i, if (x.fever) ExtraRules.fever(i) else emptyList()) else emptyList()
        // A measured fever with a fast heart and fast breathing already says what the skin's pattern would: one alert.
        val infection = if (x.infection) ExtraRules.infection(i).filterNot { c -> temperature.any { ExtraRules.coversInfection(it, c) } } else emptyList()
        return highHeart(i) + lowHeart(i) + (if (i.settings.rhythm) rhythm(i) + ExtraRules.irregularPulse(i) else emptyList()) + oxygen +
            (if (i.settings.illness) illness(i) + restingRise(i) else emptyList()) +
            temperature + infection +
            (if (x.fastBreathing) ExtraRules.fastBreathing(i) else emptyList()) +
            (if (x.bloodPressure) ExtraRules.bloodPressure(i) else emptyList()) +
            (if (x.glucose) ExtraRules.glucose(i) else emptyList()) +
            (if (x.weightGain) ExtraRules.weightGain(i) else emptyList())
    }

    // ---- Spells ----

    data class Spell(val points: List<Point>) {
        val start get() = points.first().t
        val end get() = points.last().t
        val lasted get() = end - start
        val values get() = points.map { it.v }
    }

    /** Runs of readings that pass [test], each within [gapMs] of the last, long enough ([sustainMs], [minReadings]) to count. */
    fun spells(
        points: List<Point>,
        sustainMs: Long = SUSTAIN_MS,
        gapMs: Long = GAP_MS,
        minReadings: Int = MIN_READINGS,
        test: (Double) -> Boolean,
    ): List<Spell> {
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

    /** Each value replaced by the median of it and its neighbours, so one odd reading neither makes nor breaks a spell. */
    fun smoothed(points: List<Point>): List<Point> = points.mapIndexed { n, p ->
        val near = points.subList(maxOf(0, n - 1), minOf(points.size, n + 2)).map { it.v }.sorted()
        Point(p.t, near[near.size / 2])
    }

    /**
     * Heart rate a minute at a time, a strap's alone where it measured; readings no heart makes left
     * out, and so are spot readings ([spot]: a fingertip oximeter's pulse, one typed in). Each is a
     * single moment, so it never makes, or props up, a spell that has to last.
     */
    fun heartLine(i: Input): List<Point> {
        val from = i.now - i.lookbackMs
        val spots = Combine.spots(i.devices)
        val heart = i.samples.filter { it.metric == Metric.HEART_RATE && it.start >= from && it.value in 25.0..230.0 && !spot(it, spots) }
        return smoothed(Combine.line(heart, MINUTE, prefer = Combine.straps(i.devices)))
    }

    /**
     * A reading someone took on purpose, at a moment: from a device that isn't worn
     * ([Combine.SPOT_KINDS]: a fingertip pulse oximeter, a cuff, a thermometer) or typed in.
     * [spots] is [Combine.spots] of the person's devices.
     */
    fun spot(s: StoredSample, spots: Set<String>): Boolean = s.manual || s.deviceId in spots

    /**
     * Blood oxygen readings (70–100%), oldest first. Where a spot reading (a fingertip oximeter's)
     * was taken, a ring's or watch's within 2 minutes of it are left out: one moment is counted
     * once, and the oximeter, held still on purpose, is the better reading of it.
     */
    fun oxygenReadings(i: Input): List<StoredSample> {
        val spots = Combine.spots(i.devices)
        val all = i.samples.filter { it.metric == Metric.SPO2 && it.value in 70.0..100.0 }.sortedBy { it.start }
        val taken = all.filter { spot(it, spots) }
        if (taken.isEmpty()) return all
        return all.filter { r -> spot(r, spots) || taken.none { abs(it.start - r.start) <= 2 * MINUTE } }
    }

    /** Steps a minute over [range], spreading each count over its time. Null when no device counted any steps nearby. */
    fun stepsPerMinute(i: Input, range: LongRange): Double? {
        val steps = i.samples.filter { it.metric == Metric.STEPS }
        val near = steps.any { (it.end ?: it.start) >= range.first - 2 * HOUR && it.start <= range.last + 2 * HOUR }
        if (!near) return null
        // Each device's own count, then the most any device counted (two devices count the same walk).
        val counted = steps.groupBy { it.deviceId }.values.maxOfOrNull { list ->
            list.sumOf { s ->
                val end = maxOf(s.end ?: (s.start + MINUTE), s.start + 1)
                val overlap = (minOf(end, range.last) - maxOf(s.start, range.first)).coerceAtLeast(0)
                s.value * overlap / (end - s.start)
            }
        } ?: 0.0
        return counted / ((range.last - range.first).coerceAtLeast(MINUTE) / MINUTE.toDouble())
    }

    internal fun asleepDuring(i: Input, start: Long, end: Long) = i.sleep.any { it.start - 15 * MINUTE <= end && it.end + 15 * MINUTE >= start }
    internal fun asleepAt(i: Input, t: Long) = i.sleep.any { t in it.start..it.end }

    private fun devicesIn(i: Input, metric: Metric, start: Long, end: Long, test: (Double) -> Boolean = { true }): List<String> =
        i.samples.filter { it.metric == metric && it.start in start..end && test(it.value) }.map { it.deviceId }.distinct()

    internal fun names(i: Input, ids: List<String>) = ids.map { id -> i.devices[id]?.name ?: i.samples.firstOrNull { it.deviceId == id }?.deviceName ?: "A device" }

    // ---- Heart rate ----

    fun highHeart(i: Input): List<Candidate> {
        val threshold = i.settings.highHeartRate.toDouble()
        return spells(heartLine(i)) { it >= threshold }.mapNotNull { spell ->
            val asleep = asleepDuring(i, spell.start, spell.end)
            if (i.workouts.any { w -> w.first <= spell.end && w.last + 30 * MINUTE >= spell.start }) return@mapNotNull null
            val during = stepsPerMinute(i, spell.start - 10 * MINUTE..spell.end + MINUTE)
            val before = stepsPerMinute(i, spell.start - 20 * MINUTE..spell.start)
            if (!asleep && during != null && (during > ACTIVE_STEPS_PER_MIN || (before ?: 0.0) > RECOVERING_STEPS_PER_MIN)) return@mapNotNull null
            val ids = devicesIn(i, Metric.HEART_RATE, spell.start, spell.end + MINUTE) { it >= threshold }
            val strap = ids.any { it in Combine.straps(i.devices) }
            val typical = median(spell.values)
            val urgent = typical >= URGENT_HEART_RATE && (strap || ids.size >= 2)
            val resting = when {
                asleep -> "while you were asleep"
                during == null -> "with no steps counted (no device was counting them)"
                else -> "while you were still"
            }
            Candidate(
                key = "high-heart:${spell.start / (30 * MINUTE)}",
                kind = AlertKind.HIGH_HEART_RATE,
                level = if (urgent) AlertLevel.URGENT else AlertLevel.DOCTOR,
                title = "Your heart rate stayed high at rest",
                body = "It was ${range(spell.values)} bpm (mostly around ${typical.roundToInt()}) for ${minutes(spell.lasted)}, ${span(i, spell.start, spell.end)}, $resting.",
                advice = if (urgent) "$EMERGENCY If you feel well, it's still worth calling a doctor or a nurse line today and telling them about it."
                else "If you weren't active, upset or unwell, it's worth mentioning to a doctor, more so if it happens again. ${EMERGENCY.replace("now.", "straight away.")}",
                evidence = listOf(
                    AlertReading("Highest", "${spell.values.max().roundToInt()} bpm"),
                    AlertReading("For", minutes(spell.lasted)),
                    AlertReading("Your setting", "${i.settings.highHeartRate} bpm"),
                ) + listOfNotNull(during?.let { AlertReading("Steps meanwhile", "${(it * (spell.lasted / MINUTE + 10)).roundToInt()}") }),
                start = spell.start, end = spell.end, devices = names(i, ids),
            )
        }
    }

    fun lowHeart(i: Input): List<Candidate> {
        val threshold = i.settings.lowHeartRate.toDouble()
        return spells(heartLine(i)) { it <= threshold }.mapNotNull { spell ->
            val asleep = asleepDuring(i, spell.start, spell.end)
            val typical = median(spell.values)
            // Asleep, a low heart rate is often just deep rest: only very low counts, and gently.
            if (asleep && typical > 30) return@mapNotNull null
            val ids = devicesIn(i, Metric.HEART_RATE, spell.start, spell.end + MINUTE) { it <= threshold }
            // Awake and very low, seen by a chest strap or two devices at once: could need care now.
            val strap = ids.any { it in Combine.straps(i.devices) }
            val urgent = !asleep && typical <= URGENT_LOW_HEART_RATE && (strap || ids.size >= 2)
            Candidate(
                key = "low-heart:${spell.start / (30 * MINUTE)}",
                kind = AlertKind.LOW_HEART_RATE,
                level = when {
                    urgent -> AlertLevel.URGENT
                    asleep -> AlertLevel.WATCH
                    else -> AlertLevel.DOCTOR
                },
                title = if (asleep) "Your heart rate was very low in your sleep" else "Your heart rate stayed low while you were awake",
                body = "It was ${range(spell.values)} bpm for ${minutes(spell.lasted)}, ${span(i, spell.start, spell.end)}." +
                    if (asleep) " That's lower than most hearts go, even asleep, though a device can misread at night." else "",
                advice = if (urgent) {
                    com.health.api.UrgentRules.LOW_HEART_ADVICE
                } else {
                    "A low heart rate can be normal for very fit people and with some medicines (beta blockers, for one). " +
                        "If you felt dizzy, faint, unusually tired or short of breath, contact a doctor soon. If you fainted or have chest pain, call your local emergency number now."
                },
                evidence = listOf(AlertReading("Lowest", "${spell.values.min().roundToInt()} bpm"), AlertReading("For", minutes(spell.lasted)), AlertReading("Your setting", "${i.settings.lowHeartRate} bpm")),
                start = spell.start, end = spell.end, devices = names(i, ids),
            )
        }
    }

    // ---- Rhythm (a chest strap's) ----

    fun rhythm(i: Input): List<Candidate> {
        val from = i.now - i.lookbackMs
        val windows = i.samples.filter { it.metric == Metric.IRREGULAR_RHYTHM && it.start >= from }.sortedBy { it.start }
        if (windows.isEmpty()) return emptyList()
        // Stretches of irregular five-minute windows (a regular one in between doesn't end it), each at least three windows.
        val out = mutableListOf<Candidate>()
        var run = mutableListOf<StoredSample>()
        var regularSince = 0
        fun close() {
            val irregular = run.filter { it.value >= IRREGULAR_SHARE }
            if (irregular.size >= 3) out += rhythmAlert(i, run.first().start, run.last().end ?: (run.last().start + 5 * MINUTE), irregular, run.size)
            run = mutableListOf()
            regularSince = 0
        }
        for (w in windows) {
            if (run.isNotEmpty() && w.start - (run.last().end ?: run.last().start) > 10 * MINUTE) close()
            if (w.value >= IRREGULAR_SHARE) {
                run += w
                regularSince = 0
            } else if (run.isNotEmpty()) {
                regularSince++
                if (regularSince > 2) close() else run += w
            }
        }
        close()
        return out
    }

    private fun rhythmAlert(i: Input, start: Long, end: Long, irregular: List<StoredSample>, windows: Int): Candidate {
        val heart = heartLine(i).filter { it.t in start..end }.map { it.v }
        val fast = heart.isNotEmpty() && median(heart) >= 130
        val lasted = end - start
        return Candidate(
            key = "rhythm:${start / (30 * MINUTE)}",
            kind = AlertKind.IRREGULAR_RHYTHM,
            level = if (fast) AlertLevel.URGENT else AlertLevel.DOCTOR,
            title = if (fast) "Your strap picked up a fast, irregular rhythm" else "Your strap picked up an irregular rhythm",
            body = "For about ${minutes(lasted)}, ${span(i, start, end)}, the time between beats looked irregular (in ${irregular.size} of $windows five-minute stretches)" +
                (if (heart.isNotEmpty()) ", with your heart rate around ${median(heart).roundToInt()} bpm" else "") +
                ". That can be a sign of an irregular rhythm such as atrial fibrillation, but extra beats, a loose or dry strap and moving about can look the same.",
            advice = (if (fast) "$EMERGENCY If you feel well, call a doctor or a nurse line today." else "Worth telling a doctor, and showing them this. $EMERGENCY") +
                " An ECG taken while it's happening is what tells for sure: if it comes back, note the time and how you felt.",
            evidence = listOf(AlertReading("Irregular stretches", "${irregular.size} of $windows"), AlertReading("For about", minutes(lasted))) +
                listOfNotNull(heart.takeIf { it.isNotEmpty() }?.let { AlertReading("Heart rate", "${range(it)} bpm") }),
            start = start, end = end, devices = names(i, irregular.map { it.deviceId }.distinct()),
        )
    }

    // ---- Blood oxygen ----

    fun oxygen(i: Input): List<Candidate> {
        val low = i.settings.lowOxygen.toDouble()
        val readings = oxygenReadings(i)
        val spots = Combine.spots(i.devices)
        val out = mutableListOf<Candidate>()
        // Awake: two low readings in a row, within half an hour. Someone taking a spot reading is awake, whatever a ring thought.
        val from = i.now - i.lookbackMs
        val awake = readings.filter { it.start >= from && (spot(it, spots) || !asleepAt(i, it.start)) }
        awake.zipWithNext().filter { (a, b) -> a.value <= low - 2 && b.value <= low - 2 && b.start - a.start <= 30 * MINUTE }
            .distinctBy { (a, _) -> a.start / HOUR }
            .forEach { (a, b) ->
                out += Candidate(
                    key = "low-oxygen:${a.start / HOUR}",
                    kind = AlertKind.LOW_OXYGEN,
                    level = AlertLevel.DOCTOR,
                    title = "Your blood oxygen read low while you were awake",
                    body = "It read ${a.value.roundToInt()}% and then ${b.value.roundToInt()}%, ${span(i, a.start, b.start)}. Devices on a finger or wrist often misread with cold hands or movement.",
                    advice = "If you're short of breath, confused, or your lips or face look blue or grey, call your local emergency number now. " +
                        "Otherwise, sit still for a few minutes with warm hands and let it measure again; if it stays low, contact a doctor today.",
                    evidence = listOf(AlertReading("Readings", "${a.value.roundToInt()}%, ${b.value.roundToInt()}%"), AlertReading("Your setting", "${i.settings.lowOxygen}%")),
                    start = a.start, end = b.start, devices = names(i, listOf(a.deviceId, b.deviceId).distinct()),
                )
            }
        // Asleep: nights with several readings at or under the line, from what was worn (a spot reading isn't a night's).
        val nights = i.sleep.filter { it.end - it.start >= 3 * HOUR }.sortedBy { it.start }
        val flagged = nights.mapNotNull { night ->
            val during = readings.filter { it.start in night.start..night.end && !spot(it, spots) }
            val dips = during.filter { it.value <= low }
            if (dips.size >= 3 || (dips.size >= 2 && dips.size * 4 >= during.size)) Triple(night, during, dips) else null
        }
        flagged.filter { (night, _, _) -> night.end >= from }.forEach { (night, during, dips) ->
            val others = flagged.count { (n, _, _) -> n !== night && n.end < night.end && n.end >= night.end - 7 * 24 * HOUR }
            val date = i.zone.dateOf(night.end)
            out += Candidate(
                key = "oxygen-dips:$date",
                kind = AlertKind.OXYGEN_DIPS,
                level = if (others >= 1) AlertLevel.DOCTOR else AlertLevel.WATCH,
                title = if (others >= 1) "Your blood oxygen dipped on ${others + 1} nights this week" else "Your blood oxygen dipped overnight",
                body = "${dips.size} of ${during.size} readings last night were ${i.settings.lowOxygen}% or under (lowest ${dips.minOf { it.value }.roundToInt()}%).",
                advice = "Repeated dips while asleep can be a sign of sleep apnea, which is common and treatable: worth asking a doctor about, more so if you snore, wake up tired or with headaches. " +
                    "A ring can misread when the hand is squeezed or cold, so one night alone isn't much to go on.",
                evidence = listOf(AlertReading("Lowest", "${dips.minOf { it.value }.roundToInt()}%"), AlertReading("Low readings", "${dips.size} of ${during.size}")) +
                    listOfNotNull(if (others >= 1) AlertReading("Other nights this week", "$others") else null),
                start = night.start, end = night.end, devices = names(i, dips.map { it.deviceId }.distinct()),
            )
        }
        return out
    }

    // ---- Coming down with something ----

    /** A robust usual: the median and how far values usually stray (scaled MAD), from at least [BASELINE_MIN] values. */
    data class Usual(val median: Double, val spread: Double)

    fun usual(values: List<Double>): Usual? {
        if (values.size < BASELINE_MIN) return null
        val m = median(values)
        return Usual(m, 1.4826 * median(values.map { abs(it - m) }))
    }

    data class Signs(val restingUp: Double?, val hrvDown: Double?, val temperatureUp: Double?, val breathingUp: Double?) {
        val count get() = listOfNotNull(restingUp, hrvDown, temperatureUp, breathingUp).size

        /** The signs that showed, in their usual order. */
        val shown: List<IllnessSign>
            get() = listOfNotNull(
                restingUp?.let { IllnessSign.RESTING_HEART_RATE }, hrvDown?.let { IllnessSign.HRV },
                temperatureUp?.let { IllnessSign.TEMPERATURE }, breathingUp?.let { IllnessSign.BREATHING },
            )
    }

    /**
     * How far past the person's usual each sign has to be, for a sensitivity: at least the floor
     * ([restingBpm], [hrvShare], [temperatureC], [breathingPerMin]) and, where it has a spread,
     * [spreads] times how far it usually strays (scaled MAD). [signsNeeded] of the four together
     * make an alert; [restingRiseBpm] is the resting heart rate rise, three days running, that does.
     */
    data class Thresholds(
        val restingBpm: Double,
        val hrvShare: Double,
        val temperatureC: Double,
        val breathingPerMin: Double,
        val spreads: Double,
        val signsNeeded: Int,
        val restingRiseBpm: Double,
    )

    /** Today's behaviour: 2 of 4 signs, each at least 3 bpm, 15%, +0.3 °C or 1 breath a minute and 2 spreads past the usual. */
    val BALANCED = Thresholds(restingBpm = 3.0, hrvShare = 0.15, temperatureC = 0.3, breathingPerMin = 1.0, spreads = 2.0, signsNeeded = 2, restingRiseBpm = 10.0)

    /** As [BALANCED], but 3 of the 4 signs, and a resting rise of 12 bpm. */
    val FEWER = BALANCED.copy(signsNeeded = 3, restingRiseBpm = 12.0)

    /** 2 of 4, each a little smaller (about a sixth): 2.5 bpm, 12%, +0.25 °C, 0.8 breaths, 1.75 spreads; a resting rise of 8 bpm. */
    val EARLIER = Thresholds(restingBpm = 2.5, hrvShare = 0.12, temperatureC = 0.25, breathingPerMin = 0.8, spreads = 1.75, signsNeeded = 2, restingRiseBpm = 8.0)

    fun thresholds(sensitivity: IllnessSensitivity): Thresholds = when (sensitivity) {
        IllnessSensitivity.FEWER -> FEWER
        IllnessSensitivity.BALANCED -> BALANCED
        IllnessSensitivity.EARLIER -> EARLIER
    }

    /** How long after a change to hormone therapy the illness check asks for one more sign. */
    const val HORMONE_WINDOW_DAYS = 14

    const val HORMONE_NOTE = "Your body's still adjusting to a recent change in your hormone therapy, so your usual may shift."

    /**
     * How a day's night compares with the four weeks before it, each sign only where it's well past
     * the usual ([t]), and further for a sign the person's answers have tuned ([tuning]).
     */
    fun signs(day: DayStats, before: List<DayStats>, luteal: Boolean, t: Thresholds = BALANCED, tuning: IllnessTuning = IllnessTuning()): Signs {
        val recent = before.takeLast(28)
        fun f(sign: IllnessSign) = tuning.factor(sign)
        val rhr = day.restingHr?.let { v ->
            usual(recent.mapNotNull { it.restingHr })?.let { u -> (v - u.median).takeIf { it >= f(IllnessSign.RESTING_HEART_RATE) * maxOf(t.restingBpm, t.spreads * u.spread) } }
        }
        val hrv = day.hrv?.let { v ->
            usual(recent.mapNotNull { it.hrv })?.takeIf { it.median > 0 }?.let { u ->
                ((u.median - v) / u.median).takeIf { it >= f(IllnessSign.HRV) * maxOf(t.hrvShare, t.spreads * u.spread / u.median) }
            }
        }
        val temp = Scoring.temperatureDeviation(day, before.takeLast(30))?.takeIf { it >= f(IllnessSign.TEMPERATURE) * t.temperatureC }
        val breathing = day.respiratoryRate?.let { v ->
            usual(recent.mapNotNull { it.respiratoryRate })?.let { u -> (v - u.median).takeIf { it >= f(IllnessSign.BREATHING) * maxOf(t.breathingPerMin, t.spreads * u.spread) } }
        }
        // In the second half of a cycle, a warmer, faster-beating heart is expected: those count only with HRV or breathing too.
        return if (luteal && hrv == null && breathing == null) Signs(null, null, null, null) else Signs(rhr, hrv, temp, breathing)
    }

    /** How many signs the illness check needs together: the sensitivity's, and one more while hormone therapy settles after a change. */
    fun signsNeeded(i: Input): Int = thresholds(i.settings.sensitivity).signsNeeded + if (i.hormonesAdjusting) 1 else 0

    fun illness(i: Input): List<Candidate> {
        val n = i.days.indexOfLast { it.sleep != null }
        if (n < 0 || n < i.days.size - 2) return emptyList()
        val day = i.days[n]
        val t = thresholds(i.settings.sensitivity)
        val needed = signsNeeded(i)
        val signs = signs(day, i.days.subList(0, n), i.luteal, t, i.tuning)
        if (signs.count < needed) return emptyList()
        val yesterday = if (n >= 1 && i.days[n - 1].sleep != null) signs(i.days[n - 1], i.days.subList(0, n - 1), false, t, i.tuning).count >= needed else false
        val parts = listOfNotNull(
            signs.restingUp?.let { "resting heart rate ${it.roundToInt()} bpm above your usual" },
            signs.hrvDown?.let { "HRV ${(it * 100).roundToInt()}% below" },
            signs.temperatureUp?.let { "temperature +${"%.1f".format(Locale.ROOT, it)} °C" },
            signs.breathingUp?.let { "breathing ${"%.1f".format(Locale.ROOT, it)} breaths a minute faster" },
        )
        return listOf(
            Candidate(
                key = "sick:${day.date}",
                kind = AlertKind.GETTING_SICK,
                level = AlertLevel.WATCH,
                title = if (yesterday) "Your body may be fighting something off (a second night)" else "Your body may be fighting something off",
                body = "Last night: ${parts.joinToString(", ")}. Together, these often show a day or two before a cold or another bug." +
                    if (i.hormonesAdjusting) " $HORMONE_NOTE" else "",
                advice = "Take it easy if you can: rest, fluids and an earlier night. Alcohol, a late meal, a hard workout or stress can do the same, so see how you feel. " +
                    "If you get a fever that won't come down, trouble breathing, or feel very unwell, contact a doctor.",
                evidence = listOfNotNull(
                    signs.restingUp?.let { AlertReading("Resting heart rate", "+${it.roundToInt()} bpm") },
                    signs.hrvDown?.let { AlertReading("HRV", "−${(it * 100).roundToInt()}%") },
                    signs.temperatureUp?.let { AlertReading("Temperature", "+${"%.1f".format(Locale.ROOT, it)} °C") },
                    signs.breathingUp?.let { AlertReading("Breathing", "+${"%.1f".format(Locale.ROOT, it)} a minute") },
                ),
                start = day.sleep!!.start, end = day.sleep.end, devices = emptyList(), signs = signs.shown,
            ),
        )
    }

    /**
     * Resting heart rate well above the usual three days running: 10 bpm or more (12 with fewer
     * alerts, 8 with earlier ones; more where the person's answers have tuned it). While hormone
     * therapy settles after a change, one more sign has to show on the latest night as well.
     */
    fun restingRise(i: Input): List<Candidate> {
        val days = i.days.takeLast(3)
        if (days.size < 3 || days.any { it.restingHr == null }) return emptyList()
        val u = usual(i.days.dropLast(3).takeLast(28).mapNotNull { it.restingHr }) ?: return emptyList()
        val t = thresholds(i.settings.sensitivity)
        val line = t.restingRiseBpm * i.tuning.factor(IllnessSign.RESTING_HEART_RATE)
        val rises = days.map { it.restingHr!! - u.median }
        if (rises.any { it < line }) return emptyList()
        if (i.hormonesAdjusting) {
            val n = i.days.size - 1
            val latest = signs(i.days[n], i.days.subList(0, n), i.luteal, t, i.tuning)
            if (listOfNotNull(latest.hrvDown, latest.temperatureUp, latest.breathingUp).isEmpty()) return emptyList()
        }
        return listOf(
            Candidate(
                key = "resting-rise:${days.first().date}",
                kind = AlertKind.RESTING_HEART_RISE,
                level = AlertLevel.WATCH,
                title = "Your resting heart rate has stayed up",
                body = "For three days it's been ${days.joinToString(", ") { it.restingHr!!.roundToInt().toString() }} bpm, against your usual ${u.median.roundToInt()}." +
                    if (i.hormonesAdjusting) " $HORMONE_NOTE" else "",
                advice = "Illness, stress, poor sleep, hard training, some medicines and dehydration can all do it. If it stays up for more than a week, or comes with feeling unwell, breathless or dizzy, see a doctor.",
                evidence = listOf(AlertReading("Usual", "${u.median.roundToInt()} bpm"), AlertReading("Last three days", days.joinToString(", ") { "${it.restingHr!!.roundToInt()}" } + " bpm")),
                start = i.zone.start(java.time.LocalDate.parse(days.first().date)), end = null, devices = emptyList(),
                signs = listOf(IllnessSign.RESTING_HEART_RATE),
            ),
        )
    }

    // ---- Learning from what the person says ----

    /** Each "I felt fine" after the first raises a sign's thresholds by this share of the default. */
    const val TUNE_STEP = 0.1

    /** At most this many steps: 1.5 times the default. */
    const val TUNE_MAX_STEPS = 5

    /**
     * What the person's answers have taught the illness check, sign by sign (sealed, per person,
     * under [AlertService.TUNING_KEY]). A sign not in [signs] is as it started.
     */
    @Serializable
    data class IllnessTuning(val signs: Map<IllnessSign, SignTuning> = emptyMap()) {
        fun factor(sign: IllnessSign): Double = 1.0 + TUNE_STEP * (signs[sign]?.steps ?: 0).coerceIn(0, TUNE_MAX_STEPS)
    }

    /** One sign: [steps] above the default (0–[TUNE_MAX_STEPS]), and the answers that got it there. */
    @Serializable
    data class SignTuning(val steps: Int = 0, val feltFine: Int = 0, val gettingSick: Int = 0)

    /**
     * [tuning] once the person has answered [answer] about an alert driven by [signs]:
     *
     * - "I felt fine": counted for each sign; from the second time on, each raises that sign's
     *   thresholds by [TUNE_STEP] of the default, up to [TUNE_MAX_STEPS] (1.5 times).
     * - "I was getting sick": each sign takes a step back toward the default; back there, what it
     *   learned is let go.
     * - "Something else explains it": nothing changes.
     */
    fun learn(tuning: IllnessTuning, signs: Collection<IllnessSign>, answer: IllnessFeedback): IllnessTuning {
        if (answer == IllnessFeedback.SOMETHING_ELSE || signs.isEmpty()) return tuning
        val next = tuning.signs.toMutableMap()
        for (sign in signs.distinct()) {
            val was = next[sign] ?: SignTuning()
            when (answer) {
                IllnessFeedback.FELT_FINE -> {
                    val fine = was.feltFine + 1
                    next[sign] = was.copy(feltFine = fine, steps = if (fine >= 2) minOf(was.steps + 1, TUNE_MAX_STEPS) else was.steps)
                }
                IllnessFeedback.GETTING_SICK -> {
                    val steps = (was.steps - 1).coerceAtLeast(0)
                    if (steps == 0) next.remove(sign) else next[sign] = was.copy(steps = steps, gettingSick = was.gettingSick + 1)
                }
                IllnessFeedback.SOMETHING_ELSE -> Unit
            }
        }
        return IllnessTuning(next)
    }

    /** "Tuned to you: temperature counts a little less (3 alerts you said you felt fine)", for each sign that's tuned. */
    fun tuned(tuning: IllnessTuning): List<AlertTuning> = IllnessSign.entries.mapNotNull { sign ->
        val s = tuning.signs[sign]?.takeIf { it.steps > 0 } ?: return@mapNotNull null
        val fine = if (s.feltFine == 1) "1 alert you said you felt fine" else "${s.feltFine} alerts you said you felt fine"
        val sick = when (s.gettingSick) {
            0 -> ""
            1 -> ", 1 you were getting sick"
            else -> ", ${s.gettingSick} you were getting sick"
        }
        val much = if (s.steps <= 2) "a little less" else "less"
        AlertTuning(sign, tuning.factor(sign), s.feltFine, s.gettingSick, "Tuned to you: ${sign.label} counts $much ($fine$sick)")
    }

    /** The signs behind [a], an alert on getting ill: as kept with it, or (kept before they were) from its readings. */
    fun signsOf(a: com.health.api.HealthAlert): List<IllnessSign> = when {
        a.signs.isNotEmpty() -> a.signs
        a.kind == AlertKind.RESTING_HEART_RISE -> listOf(IllnessSign.RESTING_HEART_RATE)
        a.kind == AlertKind.GETTING_SICK -> a.evidence.mapNotNull { r ->
            when (r.label) {
                "Resting heart rate" -> IllnessSign.RESTING_HEART_RATE
                "HRV" -> IllnessSign.HRV
                "Temperature" -> IllnessSign.TEMPERATURE
                "Breathing" -> IllnessSign.BREATHING
                else -> null
            }
        }
        else -> emptyList()
    }

    // ---- Words ----

    fun median(values: List<Double>): Double = values.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }

    private fun range(values: List<Double>): String {
        val lo = values.min().roundToInt()
        val hi = values.max().roundToInt()
        return if (lo == hi) "$lo" else "$lo–$hi"
    }

    fun minutes(ms: Long): String {
        val m = ((ms + MINUTE) / MINUTE).toInt()
        return if (m < 60) "$m minutes" else "${m / 60} h ${m % 60} min"
    }

    private val CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)

    /** "from 2:14 to 2:36 am today", "from 11:50 pm to 12:20 am yesterday", "on Nov 14 from …". */
    fun span(i: Input, start: Long, end: Long): String {
        fun clock(t: Long) = Instant.ofEpochMilli(t).atZone(i.zone.zone).format(CLOCK).lowercase()
        val day = i.zone.dateOf(start)
        val today = i.zone.today(i.now)
        val whenDay = when (day) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            else -> "on " + day.format(DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH))
        }
        return "from ${clock(start)} to ${clock(end)} $whenDay"
    }
}
