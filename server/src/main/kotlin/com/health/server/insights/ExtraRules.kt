package com.health.server.insights

import com.health.api.AlertKind
import com.health.api.AlertLevel
import com.health.api.AlertReading
import com.health.api.GlucoseUnit
import com.health.api.Metric
import com.health.api.Point
import com.health.api.Units
import com.health.server.health.StoredSample
import com.health.server.insights.AlertRules.Candidate
import com.health.server.insights.AlertRules.Input
import com.health.server.insights.AlertRules.Spell
import com.health.server.insights.AlertRules.median
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The alerts that are off until the person turns them on ([com.health.api.ExtraAlert]), as pure
 * functions over [AlertRules.Input], in the same careful way as [AlertRules]: never a diagnosis,
 * a reading at rest has to be at rest, a spell has to last, and one that could need care now
 * ([AlertLevel.URGENT]) starts its advice with when to call emergency services.
 *
 * The cut-offs are standard clinical ones, each with its source beside it.
 */
object ExtraRules {
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    // ---- Possible fever (skin temperature) ----

    /**
     * Skin temperature this far above the person's usual for that time of day, for [FEVER_SUSTAIN_MS],
     * is a possible fever. A finger or wrist reads the skin, not the body's core, so the alert never
     * says "fever": it asks for a thermometer. 1 °C is about the rise of a fever (38 °C) over a usual
     * 37 °C; wearables' skin temperature follows the core's rise in fever studies (Mason et al.,
     * "Detection of COVID-19 using multimodal data from a wearable device", Sci Rep 2022).
     */
    const val FEVER_RISE = 1.0

    /** Or this much, with the night's resting heart rate and breathing both up (AlertRules.signs). */
    const val FEVER_RISE_WITH_SIGNS = 0.6
    const val FEVER_SUSTAIN_MS = 2 * HOUR

    /**
     * What a thermometer says: 38 °C / 100.4 °F or more is a fever (NHS, "Fever in adults",
     * nhs.uk/conditions/fever-in-adults: "a high temperature is usually considered to be 38C or
     * above"; CDC's definition of fever, 100.4 °F). Rest and fluids, and a doctor if it lasts more
     * than 3 days ([FEVER_LONG_MS]) or the person is worried.
     */
    const val THERMOMETER_FEVER_C = 38.0

    /**
     * 39.4 °C / 103 °F or more: call a doctor now (MedlinePlus, "Fever", medlineplus.gov/ency/
     * article/003090.htm: contact a provider right away for "a fever that stays at or keeps rising
     * above 103°F (39.4°C)").
     */
    const val THERMOMETER_HIGH_C = 39.4

    /** The same in °F, as the source gives it (39.4 °C is 102.9 °F, rounded to 103). */
    const val THERMOMETER_HIGH_F = 103.0

    /**
     * 40 °C / 104 °F or more could need care now ([AlertLevel.URGENT]), on the safe side of
     * MedlinePlus's 105 °F (40.6 °C) "contact a provider right away" and of NHS "Heat exhaustion and
     * heatstroke" (call 999 for a very high temperature that won't come down); so is a fever with a
     * stiff neck, confusion, a seizure or trouble breathing (MedlinePlus: call 911 for a fever with
     * these) or a rash that doesn't fade under a glass (NHS, "Meningitis"), and a fever with a fast
     * heart rate and fast breathing ([INFECTION_HEART_RATE], [INFECTION_BREATHING]).
     */
    const val THERMOMETER_URGENT_C = 40.0

    /**
     * 35 °C / 95 °F or under is too cold: hypothermia (NHS, "Hypothermia": "a dangerous drop in body
     * temperature below 35C", call 999 if you think someone has it; CDC, "Preventing Hypothermia":
     * "if it is below 95° F, get medical attention immediately"). Confusion, drowsiness, slurred
     * speech and slow breathing are its warning signs (both).
     */
    const val THERMOMETER_LOW_C = 35.0

    /** A fever this long (from its first reading to its latest) is worth a doctor's look (MedlinePlus: "a fever for longer than 48 to 72 hours"). */
    const val FEVER_LONG_MS = 3 * DAY

    /** Readings further apart than this break a skin temperature spell (they come half-hourly). */
    private const val SKIN_GAP_MS = 45 * MINUTE

    /** A workout, and the hour after, warm the skin: their readings aren't used. */
    private fun inWorkout(i: Input, t: Long) = i.workouts.any { w -> t >= w.first && t <= w.last + HOUR }

    private fun atRest(i: Input, t: Long): Boolean {
        if (inWorkout(i, t)) return false
        if (AlertRules.asleepAt(i, t)) return true
        val steps = AlertRules.stepsPerMinute(i, t - 10 * MINUTE..t + MINUTE)
        return steps == null || steps <= AlertRules.ACTIVE_STEPS_PER_MIN
    }

    /**
     * Each recent skin temperature reading (outside workouts) less the person's usual for that time
     * of day: the median of their readings within an hour of it on earlier days, from at least
     * [AlertRules.BASELINE_MIN] days of the four weeks before the lookback.
     */
    fun skinRises(i: Input): List<Point> {
        val from = i.now - i.lookbackMs
        val skin = i.samples.filter { it.metric == Metric.SKIN_TEMPERATURE && it.value in 20.0..43.0 && !inWorkout(i, it.start) }.sortedBy { it.start }
        val before = skin.filter { it.start < from && it.start >= from - 28 * DAY }
        if (before.isEmpty()) return emptyList()
        fun slot(t: Long): Int = Instant.ofEpochMilli(t).atZone(i.zone.zone).toLocalTime().toSecondOfDay() / 1800
        val bySlot = before.groupBy { slot(it.start) }
        val usual = HashMap<Int, Double?>()
        fun usualAt(s: Int): Double? = usual.getOrPut(s) {
            val near = (-2..2).flatMap { d -> bySlot[(s + d + 48) % 48].orEmpty() }
            if (near.map { i.zone.dateOf(it.start) }.distinct().size < AlertRules.BASELINE_MIN) null else median(near.map { it.value })
        }
        val rises = skin.filter { it.start >= from }.mapNotNull { r -> usualAt(slot(r.start))?.let { Point(r.start, r.value - it) } }
        return AlertRules.smoothed(rises)
    }

    private fun skinSpells(i: Input, rises: List<Point>, line: Double): List<Spell> =
        AlertRules.spells(rises, sustainMs = FEVER_SUSTAIN_MS, gapMs = SKIN_GAP_MS, minReadings = 4) { it >= line }

    /** The latest night with sleep, if it ended within the lookback, and how it compares with the four weeks before it. */
    private class Night(val day: DayStats, val signs: AlertRules.Signs, val deviation: Double?)

    private fun latestNight(i: Input): Night? {
        val n = i.days.indexOfLast { it.sleep != null }
        if (n < 0) return null
        val day = i.days[n]
        if (day.sleep!!.end < i.now - i.lookbackMs) return null
        val before = i.days.subList(0, n)
        return Night(day, AlertRules.signs(day, before, false), Scoring.temperatureDeviation(day, before.takeLast(30)))
    }

    /** A rise in the person's units: "+1.2 °C", "+2.2 °F". */
    fun rise(i: Input, c: Double): String = if (i.units == Units.IMPERIAL) "+${one(c * 1.8)} °F" else "+${one(c)} °C"

    /** A thermometer's reading in the person's units, to a tenth: "38 °C", "38.4 °C", "100.4 °F", "103 °F". */
    fun thermometer(i: Input, c: Double): String =
        if (i.units == Units.IMPERIAL) "${trim(tenth(if (c == THERMOMETER_HIGH_C) THERMOMETER_HIGH_F else c * 1.8 + 32))} °F" else "${trim(tenth(c))} °C"

    private fun tenth(v: Double) = Math.round(v * 10) / 10.0

    /** The fever with which to call emergency services now, said once for every alert about temperature. */
    private const val RED_FLAGS = "a stiff neck, confusion, a rash that doesn't fade when you press a glass on it, trouble breathing, chest pain or a seizure"

    /** What to do with a thermometer's reading, in the person's units. */
    fun thermometerAdvice(i: Input): String =
        "If a thermometer reads ${thermometer(i, THERMOMETER_FEVER_C)} or more, that's a fever: rest, drink plenty, and call a doctor if it lasts more than 3 days or you're worried. " +
            "If it reads ${thermometer(i, THERMOMETER_HIGH_C)} or more, call a doctor or a nurse line now. " +
            "If it reads ${thermometer(i, THERMOMETER_URGENT_C)} or more, or you have a fever with $RED_FLAGS, call your local emergency number now."

    private fun hours(ms: Long): Int = maxOf(2, ((ms + 15 * MINUTE) / HOUR).toInt())

    fun fever(i: Input): List<Candidate> {
        val night = latestNight(i)
        val withSigns = night != null && night.signs.restingUp != null && night.signs.breathingUp != null
        // In the second half of a cycle a warmer skin is expected (as the illness check has it): it counts with HRV or breathing too.
        if (i.luteal && (night == null || (night.signs.hrvDown == null && night.signs.breathingUp == null))) return emptyList()
        val rises = skinRises(i)
        val out = skinSpells(i, rises, FEVER_RISE_WITH_SIGNS).filter { s -> withSigns || skinSpells(i, s.points, FEVER_RISE).isNotEmpty() }.map { s ->
            val ids = AlertRules.names(i, i.samples.filter { it.metric == Metric.SKIN_TEMPERATURE && it.start in s.start..s.end }.map { it.deviceId }.distinct())
            feverAlert(i, "fever:${s.start / (30 * MINUTE)}", hours(s.lasted), s.values.max(), s.start, s.end, AlertRules.span(i, s.start, s.end), ids, if (withSigns) night else null)
        }
        // The night's own deviation (a device that reports it), where no reading of the night made a spell.
        if (night != null && night.deviation != null && out.none { it.start <= night.day.sleep!!.end && (it.end ?: it.start) >= night.day.sleep.start }) {
            val d = night.deviation
            if (d >= FEVER_RISE || (d >= FEVER_RISE_WITH_SIGNS && withSigns)) {
                val sleep = night.day.sleep!!
                return out + feverAlert(i, "fever-night:${night.day.date}", hours(sleep.end - sleep.start), d, sleep.start, sleep.end, "overnight", emptyList(), if (withSigns) night else null)
            }
        }
        return out
    }

    private fun feverAlert(i: Input, key: String, hours: Int, highest: Double, start: Long, end: Long, span: String, devices: List<String>, night: Night?) = Candidate(
        key = key,
        kind = AlertKind.POSSIBLE_FEVER,
        level = AlertLevel.WATCH,
        title = "Your skin temperature has stayed well above your usual",
        body = "Your skin temperature has been well above your usual for $hours hours. Check with a thermometer. " +
            "It was up to ${rise(i, highest)}, $span" + (if (night != null) ", and your resting heart rate and breathing were up last night too" else "") +
            ". A ring or watch measures your skin, not your body's core, so it can't tell a fever for sure.",
        advice = thermometerAdvice(i),
        evidence = listOfNotNull(
            AlertReading("Highest", rise(i, highest)),
            AlertReading("For", "$hours hours"),
            night?.signs?.restingUp?.let { AlertReading("Resting heart rate", "+${it.roundToInt()} bpm") },
            night?.signs?.breathingUp?.let { AlertReading("Breathing", "+${one(it)} a minute") },
        ),
        start = start, end = end, devices = devices,
    )

    // ---- Measured temperature (a thermometer, or a reading typed in) ----

    /** Fever readings further apart than this are two spells (a medicine can bring it down in between: that doesn't end one). */
    private const val FEVER_GAP_MS = DAY

    /** A thermometer reading this soon after a skin-temperature spell (or during it) takes that alert over. */
    const val TAKEOVER_MS = 12 * HOUR

    /** Low readings further apart than this are two alerts. */
    private const val LOW_GAP_MS = 12 * HOUR

    /** Body temperature readings (30–45 °C, as accepted), oldest first. */
    private fun temperatures(i: Input): List<StoredSample> =
        i.samples.filter { it.metric == Metric.BODY_TEMPERATURE && it.value in 30.0..45.0 }.sortedBy { it.start }

    /** A skin-temperature fever alert a thermometer reading can take over: one being raised now, or one kept and not put away. */
    private class Anchor(val key: String, val start: Long, val end: Long)

    private fun skinKey(key: String) = key.startsWith("fever:") || key.startsWith("fever-night:")

    /** Fever readings each within [FEVER_GAP_MS] of the last ([fevers]), and every reading from the first to a day after the last ([readings]). */
    private class FeverSpell(val fevers: List<StoredSample>, val readings: List<StoredSample>) {
        val first get() = fevers.first()
        val latest get() = readings.last()
        val highest get() = fevers.maxBy { it.value }
        val lasted get() = fevers.last().start - first.start
    }

    /** The heart rate at rest around [t]: a worn device's (3 minutes or more within an hour), a spot reading's within half an hour, or the night's resting rate just before. */
    private fun heartNear(i: Input, t: Long): Double? {
        val spots = Combine.spots(i.devices)
        return AlertRules.heartLine(i).filter { kotlin.math.abs(it.t - t) <= HOUR && atRest(i, it.t) }.map { it.v }.takeIf { it.size >= 3 }?.let(::median)
            ?: i.samples.filter { it.metric == Metric.HEART_RATE && it.value in 25.0..230.0 && AlertRules.spot(it, spots) && kotlin.math.abs(it.start - t) <= 30 * MINUTE }
                .map { it.value }.takeIf { it.isNotEmpty() }?.let(::median)
            ?: nightOf(i, t)?.restingHr
    }

    /** Breaths a minute at rest within an hour of [t], or the night's just before. */
    private fun breathsNear(i: Input, t: Long): Double? =
        breathingIn(i, t - HOUR, t + HOUR).takeIf { it.isNotEmpty() }?.let(::median) ?: nightOf(i, t)?.respiratoryRate

    /** The night [t] fell in, or that ended within 12 hours before it. */
    private fun nightOf(i: Input, t: Long): DayStats? = i.days.lastOrNull { d -> d.sleep?.let { t >= it.start && t <= it.end + 12 * HOUR } == true }

    /** "Thermometer", "Entered by hand": where readings came from. */
    private fun sources(i: Input, readings: List<StoredSample>) = AlertRules.names(i, readings.map { it.deviceId }.distinct())

    private fun takenWith(i: Input, s: StoredSample) = if (s.manual) "" else " (from ${AlertRules.names(i, listOf(s.deviceId)).first()})"

    /** The title of a measured fever with a fast heart rate and fast breathing (see [coversInfection]). */
    const val FEVER_WITH_SIGNS_TITLE = "A fever, a fast heart rate and fast breathing together"

    /**
     * Whether [temperature], a measured fever with a fast heart rate and fast breathing, already
     * covers [infection], the skin's pattern in the same hours (or within [TAKEOVER_MS]): then only
     * the measured one is raised.
     */
    fun coversInfection(temperature: Candidate, infection: Candidate): Boolean =
        temperature.title == FEVER_WITH_SIGNS_TITLE &&
            temperature.start <= (infection.end ?: infection.start) + TAKEOVER_MS && (temperature.end ?: temperature.start) >= infection.start - TAKEOVER_MS

    /**
     * What a thermometer says ([ExtraAlert.THERMOMETER], or with [ExtraAlert.FEVER]), with [skin]
     * ([fever]'s alerts, when that's on):
     *
     * - A spell of readings of [THERMOMETER_FEVER_C] or more ([FeverSpell]) is a fever: [AlertLevel.WATCH];
     *   [AlertLevel.DOCTOR] at [THERMOMETER_HIGH_C] or past [FEVER_LONG_MS]; [AlertLevel.URGENT] at
     *   [THERMOMETER_URGENT_C], or with a fast heart rate and fast breathing at rest around a reading.
     * - It takes over a skin-temperature alert it follows (from an hour before the spell to [TAKEOVER_MS]
     *   after it), raised now or kept and not put away: the same key, so one alert, and as kept never
     *   less serious. A normal reading there takes it over too, and says so. Other skin alerts in the
     *   spell's hours aren't raised: the thermometer is the better measure.
     * - [THERMOMETER_LOW_C] or under: [AlertKind.LOW_TEMPERATURE], [AlertLevel.URGENT].
     *
     * A spell is raised while one of its readings is within the lookback.
     */
    fun temperature(i: Input, skin: List<Candidate>): List<Candidate> {
        val readings = temperatures(i)
        val from = i.now - i.lookbackMs
        val putAway = i.kept.filter { it.putAway }.mapTo(HashSet()) { it.key }
        val anchors = (
            i.kept.filter { !it.putAway && skinKey(it.key) }.map { Anchor(it.key, it.start, it.end ?: it.start) } +
                skin.filter { it.key !in putAway }.map { Anchor(it.key, it.start, it.end ?: it.start) }
            ).distinctBy { it.key }.sortedBy { it.start }
        val out = mutableListOf<Candidate>()
        val spells = runs(readings.filter { it.value >= THERMOMETER_FEVER_C }, { it.start }, FEVER_GAP_MS).map { run ->
            FeverSpell(run, readings.filter { it.start in run.first().start..run.last().start + FEVER_GAP_MS })
        }.filter { it.latest.start >= from }
        for (sp in spells) {
            // Each alert is taken over by one spell at most: a key is one alert.
            val anchor = anchors.firstOrNull { a -> out.none { it.key == a.key } && sp.first.start >= a.start - HOUR && sp.first.start <= a.end + TAKEOVER_MS }
            out += measuredFever(i, sp, anchor)
        }
        // A normal reading after a skin alert: it's taken over, to say the thermometer didn't show a fever.
        val taken = out.mapTo(HashSet()) { it.key }
        for (a in anchors.filter { it.key !in taken }) {
            val normal = readings.filter { it.value > THERMOMETER_LOW_C && it.value < THERMOMETER_FEVER_C && it.start >= a.start - HOUR && it.start <= a.end + TAKEOVER_MS }
            val latest = normal.lastOrNull()?.takeIf { it.start >= from } ?: continue
            out += Candidate(
                key = a.key,
                kind = AlertKind.POSSIBLE_FEVER,
                level = AlertLevel.WATCH,
                title = "Your thermometer didn't show a fever",
                body = "Your temperature read ${thermometer(i, latest.value)} ${moment(i, latest.start)}${takenWith(i, latest)}, which isn't a fever. " +
                    "Your skin temperature had been well above your usual: a warm room or bedding, a hot drink or a bath can warm the skin too.",
                advice = "Keep an eye on how you feel, and check again if you feel hot, shivery or unwell. ${thermometerAdvice(i)}",
                evidence = listOf(AlertReading("Thermometer", thermometer(i, latest.value))),
                start = minOf(a.start, latest.start), end = maxOf(a.end, latest.start), devices = sources(i, normal),
            )
        }
        // Skin alerts the thermometer has taken over, or in a measured spell's hours, aren't raised.
        val keys = out.mapTo(HashSet()) { it.key }
        val keptSkin = skin.filter { c ->
            c.key !in keys && spells.none { sp -> c.start <= sp.latest.start + FEVER_GAP_MS && (c.end ?: c.start) >= sp.first.start - TAKEOVER_MS }
        }
        return keptSkin + out + lowTemperature(i, readings, from)
    }

    private fun measuredFever(i: Input, sp: FeverSpell, anchor: Anchor?): Candidate {
        val first = sp.first
        val highest = sp.highest
        val latest = sp.latest
        val long = sp.lasted > FEVER_LONG_MS
        val signs = sp.fevers.firstNotNullOfOrNull { f ->
            val rate = heartNear(i, f.start)
            val breaths = breathsNear(i, f.start)
            if (rate != null && breaths != null && rate >= INFECTION_HEART_RATE && breaths >= INFECTION_BREATHING) rate to breaths else null
        }
        val veryHigh = highest.value >= THERMOMETER_URGENT_C
        val high = highest.value >= THERMOMETER_HIGH_C
        val level = when {
            veryHigh || signs != null -> AlertLevel.URGENT
            high || long -> AlertLevel.DOCTOR
            else -> AlertLevel.WATCH
        }
        val t = { c: Double -> thermometer(i, c) }
        val days = (sp.lasted / DAY).toInt()
        val body = buildString {
            if (sp.fevers.size == 1) append("It read ${t(first.value)} ${moment(i, first.start)}${takenWith(i, first)}.")
            else append("It's read ${t(THERMOMETER_FEVER_C)} or more ${sp.fevers.size} times since ${moment(i, first.start).removePrefix("at ")}, up to ${t(highest.value)}.")
            if (latest.value < THERMOMETER_FEVER_C) append(" Your latest reading, ${t(latest.value)} ${moment(i, latest.start)}, is under ${t(THERMOMETER_FEVER_C)}.")
            if (long) append(" That's a fever for more than 3 days.")
            if (signs != null) {
                append(" Around then your heart rate was about ${signs.first.roundToInt()} bpm at rest, with about ${signs.second.roundToInt()} breaths a minute. ")
                append("This combination can mean the body is fighting a serious infection: doctors check for sepsis when they see these together. A device can misread, so how you feel matters most.")
            } else {
                append(" ${t(THERMOMETER_FEVER_C)} or more is a fever.")
            }
            if (anchor != null && anchor.start < first.start) append(" Your skin temperature had been well above your usual before it, too.")
        }
        val emergencyIf = "If it reaches ${t(THERMOMETER_URGENT_C)} or more, or you have $RED_FLAGS, call your local emergency number now."
        val (title, advice) = when {
            signs != null -> FEVER_WITH_SIGNS_TITLE to
                "If you're confused, very drowsy, breathless or feel very unwell, call your local emergency number now. " +
                "Otherwise, call a doctor or a nurse line now (in the UK, NHS 111) and tell them your temperature, heart rate and breathing. " +
                "If you have a stiff neck, a rash that doesn't fade under a glass, chest pain or a seizure, call your local emergency number now."
            veryHigh -> "Your temperature read very high" to
                "If it still reads ${t(THERMOMETER_URGENT_C)} or more when you re-check straight away, or you have $RED_FLAGS, or feel very drowsy, call your local emergency number now. " +
                "If the re-check is lower and you otherwise feel all right, call a doctor or a nurse line now (in the UK, NHS 111). Meanwhile, rest, drink plenty and take off extra layers."
            high -> "Your temperature is high" to
                "Call a doctor or a nurse line now (in the UK, NHS 111) and tell them what it reads. Rest and drink plenty meanwhile. $emergencyIf"
            long -> "Your fever has lasted more than 3 days" to
                "Call a doctor or a nurse line today (in the UK, NHS 111) and tell them how long it's lasted. Rest and drink plenty meanwhile. $emergencyIf"
            else -> "Your temperature shows a fever" to
                "Rest, drink plenty, and re-check in a few hours. Call a doctor if it lasts more than 3 days, if it reaches ${t(THERMOMETER_HIGH_C)} or more, or if you're worried. $emergencyIf"
        }
        val start = minOf(anchor?.start ?: first.start, first.start)
        return Candidate(
            key = anchor?.key ?: "temperature:${first.start / (30 * MINUTE)}",
            kind = AlertKind.POSSIBLE_FEVER,
            level = level,
            title = title,
            body = body,
            advice = advice,
            evidence = listOfNotNull(
                AlertReading("Highest", t(highest.value)),
                latest.takeIf { it !== highest }?.let { AlertReading("Latest", t(it.value)) },
                AlertReading("Fever readings", "${sp.fevers.size}"),
                if (days >= 1) AlertReading("For", if (days == 1) "1 day" else "$days days") else null,
                signs?.let { AlertReading("Heart rate at rest", "${it.first.roundToInt()} bpm") },
                signs?.let { AlertReading("Breathing", "${it.second.roundToInt()} a minute") },
            ),
            start = start, end = latest.start.takeIf { it != start }, devices = sources(i, sp.readings),
        )
    }

    private fun lowTemperature(i: Input, readings: List<StoredSample>, from: Long): List<Candidate> =
        runs(readings.filter { it.value <= THERMOMETER_LOW_C }, { it.start }, LOW_GAP_MS).filter { it.last().start >= from }.map { run ->
            val lowest = run.minBy { it.value }
            val first = run.first()
            Candidate(
                key = "temperature-low:${first.start / (30 * MINUTE)}",
                kind = AlertKind.LOW_TEMPERATURE,
                level = AlertLevel.URGENT,
                title = "Your temperature read very low",
                body = "It read ${thermometer(i, lowest.value)} ${moment(i, lowest.start)}${takenWith(i, lowest)}. ${thermometer(i, THERMOMETER_LOW_C)} or under is too cold for the body, if the reading's right: " +
                    "a thermometer can read low under the arm, on a cold forehead, or just after a cold drink.",
                advice = "If you're confused, very drowsy, slurring your words, breathing slowly, or shivering hard and can't warm up, call your local emergency number now. " +
                    "Otherwise, get somewhere warm, change out of anything wet, wrap up in blankets and have a warm (not hot) drink, then re-check the same way in 15 minutes. " +
                    "If it still reads ${thermometer(i, THERMOMETER_LOW_C)} or under, get medical help now: call your local emergency number or go to an emergency department.",
                evidence = listOfNotNull(AlertReading("Lowest", thermometer(i, lowest.value)), AlertReading("Readings", "${run.size}").takeIf { run.size > 1 }),
                start = first.start, end = run.last().start.takeIf { run.size > 1 }, devices = sources(i, run),
            )
        }

    // ---- A pattern that can come with a serious infection ----

    /**
     * A raised skin temperature (0.6 °C over the usual for 2 hours, or the night's deviation) with
     * a heart rate at rest of [INFECTION_HEART_RATE] or more and [INFECTION_BREATHING] or more breaths
     * a minute in the same hours. Fast breathing (22 or more) is one of the qSOFA signs doctors use
     * to look for sepsis (Singer et al., "The Third International Consensus Definitions for Sepsis",
     * JAMA 2016); a heart rate over 90 is one of the SIRS signs, and NICE's sepsis guideline (NG51)
     * counts a heart rate of 91–130 and breathing of 21–24 as moderate-to-high risk. It is never
     * called sepsis: the alert says doctors check for it when they see these together.
     */
    const val INFECTION_HEART_RATE = 100.0
    const val INFECTION_BREATHING = 22.0

    private fun breathingIn(i: Input, start: Long, end: Long): List<Double> =
        i.samples.filter { it.metric == Metric.RESPIRATORY_RATE && it.value in 4.0..60.0 && it.start in start..end && atRest(i, it.start) }.map { it.value }

    fun infection(i: Input): List<Candidate> {
        val night = latestNight(i)
        val heart = AlertRules.heartLine(i)
        val out = mutableListOf<Candidate>()
        for (s in skinSpells(i, skinRises(i), FEVER_RISE_WITH_SIGNS)) {
            val overNight = night != null && night.day.sleep!!.start <= s.end && night.day.sleep.end >= s.start
            val rate = heart.filter { it.t in s.start..s.end && atRest(i, it.t) }.map { it.v }.takeIf { it.size >= 3 }?.let(::median)
                ?: night?.day?.restingHr?.takeIf { overNight }
            val breaths = breathingIn(i, s.start - 30 * MINUTE, s.end + 30 * MINUTE).takeIf { it.isNotEmpty() }?.let(::median)
                ?: night?.day?.respiratoryRate?.takeIf { overNight }
            if (rate == null || breaths == null || rate < INFECTION_HEART_RATE || breaths < INFECTION_BREATHING) continue
            out += infectionAlert(i, "infection:${s.start / (30 * MINUTE)}", hours(s.lasted), s.values.max(), rate, breaths, s.start, s.end, AlertRules.span(i, s.start, s.end))
        }
        if (night != null && out.isEmpty()) {
            val sleep = night.day.sleep!!
            val d = night.deviation
            val rate = night.day.restingHr
            val breaths = night.day.respiratoryRate ?: breathingIn(i, sleep.start, sleep.end).takeIf { it.isNotEmpty() }?.let(::median)
            if (d != null && d >= FEVER_RISE_WITH_SIGNS && rate != null && rate >= INFECTION_HEART_RATE && breaths != null && breaths >= INFECTION_BREATHING) {
                out += infectionAlert(i, "infection-night:${night.day.date}", hours(sleep.end - sleep.start), d, rate, breaths, sleep.start, sleep.end, "overnight")
            }
        }
        return out
    }

    private fun infectionAlert(i: Input, key: String, hours: Int, highest: Double, rate: Double, breaths: Double, start: Long, end: Long, span: String) = Candidate(
        key = key,
        kind = AlertKind.INFECTION_SIGNS,
        level = AlertLevel.URGENT,
        title = "A raised temperature, a fast heart rate and fast breathing together",
        body = "For about $hours hours, $span, your skin temperature was up to ${rise(i, highest)} above your usual, with your heart rate around ${rate.roundToInt()} bpm at rest " +
            "and about ${breaths.roundToInt()} breaths a minute. Check with a thermometer. This combination can mean the body is fighting a serious infection: " +
            "doctors check for sepsis when they see these together. A device can misread, so how you feel matters most.",
        advice = "If you're confused, very drowsy, breathless or feel very unwell, call your local emergency number now. " +
            "Otherwise, call a doctor or a nurse line now (in the UK, NHS 111), and tell them what your thermometer reads. " +
            "With these signs, if it reads ${thermometer(i, THERMOMETER_FEVER_C)} or more, or you have a stiff neck, a rash that doesn't fade under a glass, chest pain or a seizure, call your local emergency number now.",
        evidence = listOf(
            AlertReading("Skin temperature", rise(i, highest)),
            AlertReading("Heart rate at rest", "${rate.roundToInt()} bpm"),
            AlertReading("Breathing", "${breaths.roundToInt()} a minute"),
        ),
        start = start, end = end, devices = emptyList(),
    )

    // ---- Fast breathing at rest ----

    /**
     * 24 or more breaths a minute, asleep or at rest, for half an hour, and past the person's own
     * usual (its median plus the larger of 3 or two spreads). Adults usually breathe 12–20 times a
     * minute (NHS); the Royal College of Physicians' NEWS2 scores 21–24 as concerning and 25 or more
     * as the most, and NICE NG51 (sepsis) counts 25 or more as high risk.
     */
    const val FAST_BREATHING = 24.0
    private const val BREATHING_SUSTAIN_MS = 30 * MINUTE

    fun fastBreathing(i: Input): List<Candidate> {
        val night = latestNight(i)
        val n = i.days.indexOfLast { it.sleep != null }
        val usual = AlertRules.usual((if (n >= 0) i.days.subList(0, n) else i.days).takeLast(28).mapNotNull { it.respiratoryRate })
        val line = maxOf(FAST_BREATHING, usual?.let { it.median + maxOf(3.0, 2 * it.spread) } ?: 0.0)
        val from = i.now - i.lookbackMs
        val readings = i.samples.filter { it.metric == Metric.RESPIRATORY_RATE && it.value in 4.0..60.0 && it.start >= from && atRest(i, it.start) }.sortedBy { it.start }
        val out = mutableListOf<Candidate>()
        // A device's average over half an hour or more is sustained by itself.
        val averages = readings.filter { (it.end ?: it.start) - it.start >= BREATHING_SUSTAIN_MS && it.value >= line }.map { Spell(listOf(Point(it.start, it.value), Point(it.end!!, it.value))) }
        val spells = AlertRules.spells(readings.filter { it.end == null || it.end - it.start < BREATHING_SUSTAIN_MS }.map { Point(it.start, it.value) }, sustainMs = BREATHING_SUSTAIN_MS, gapMs = 30 * MINUTE) { it >= line }
        for (s in (spells + averages).sortedBy { it.start }.distinctBy { it.start / HOUR }) {
            out += breathingAlert(i, "fast-breathing:${s.start / (30 * MINUTE)}", median(s.values), s.start, s.end, AlertRules.span(i, s.start, s.end), usual?.median)
        }
        val sleep = night?.day?.sleep
        val rate = night?.day?.respiratoryRate
        if (sleep != null && rate != null && rate >= line && out.none { it.start <= sleep.end && (it.end ?: it.start) >= sleep.start }) {
            out += breathingAlert(i, "fast-breathing-night:${night.day.date}", rate, sleep.start, sleep.end, "overnight", usual?.median)
        }
        return out
    }

    private fun breathingAlert(i: Input, key: String, rate: Double, start: Long, end: Long, span: String, usual: Double?) = Candidate(
        key = key,
        kind = AlertKind.FAST_BREATHING,
        level = AlertLevel.DOCTOR,
        title = "You were breathing fast while resting",
        body = "About ${rate.roundToInt()} breaths a minute, $span, while you were asleep or still" + (usual?.let { ", against your usual ${it.roundToInt()}" } ?: "") +
            ". Most adults take 12 to 20 at rest. A device can misread, so notice how your breathing feels when you're still, and count it for a minute if you can.",
        advice = "If you're struggling to breathe, can't finish a sentence, your lips or face look blue or grey, or you have chest pain or feel confused, call your local emergency number now. " +
            "Otherwise, if it's still fast when you re-check, or you feel unwell, contact a doctor or a nurse line today (in the UK, NHS 111).",
        evidence = listOfNotNull(AlertReading("Breathing", "${rate.roundToInt()} a minute"), usual?.let { AlertReading("Usual", "${it.roundToInt()} a minute") }),
        start = start, end = end, devices = emptyList(),
    )

    // ---- Low blood oxygen at rest (extends AlertRules.oxygen's awake rule) ----

    /**
     * Low blood oxygen at rest, from two kinds of reading:
     *
     * - A ring's or watch's (worn): three or more of [OXYGEN_LOW]% or under within an hour, awake and
     *   at rest (readings outside 70–100%, as overnight, and during or after a workout are left out).
     * - A spot reading ([AlertRules.spot]: a fingertip pulse oximeter, held still on purpose, or one
     *   typed in): one of [OXYGEN_LOW]% or under counts, with a re-check. A ring's motion rules (steps,
     *   workouts, a night it thought was sleep) don't apply to it, and a ring's reading at the same
     *   moment isn't counted as well ([AlertRules.oxygenReadings]).
     *
     * Low readings each within an hour of the last are one alert (one key). Worth acting on today; any
     * at [OXYGEN_URGENT]% or under could need care now. The NHS's pulse oximeter guidance (nhs.uk,
     * "How to look after yourself at home if you have coronavirus": 92% or under, re-check, and get
     * urgent help if it stays there); 88% is the lower end of the target the British Thoracic Society
     * sets only for people at risk of retaining carbon dioxide (BTS oxygen guideline, 2017).
     */
    const val OXYGEN_LOW = 92.0
    const val OXYGEN_URGENT = 88.0

    fun oxygenAtRest(i: Input): List<Candidate> {
        val from = i.now - i.lookbackMs
        val spots = Combine.spots(i.devices)
        val readings = AlertRules.oxygenReadings(i).filter { it.start >= from }
        val taken = readings.filter { AlertRules.spot(it, spots) && it.value <= OXYGEN_LOW }
        val worn = readings.filter { !AlertRules.spot(it, spots) && !AlertRules.asleepAt(i, it.start) && atRest(i, it.start) }
        val wornLow = LinkedHashSet<StoredSample>()
        for (a in worn) {
            if (a.value > OXYGEN_LOW) continue
            val within = worn.filter { it.start in a.start..a.start + HOUR && it.value <= OXYGEN_LOW }
            if (within.size >= 3) wornLow += within
        }
        return runs(taken + wornLow, { it.start }, HOUR).map { run ->
            val first = run.first()
            val last = run.last()
            val lowest = run.minOf { it.value }
            val urgent = lowest <= OXYGEN_URGENT
            val spot = run.filter { AlertRules.spot(it, spots) }
            val ring = run - spot.toSet()
            val low = "${OXYGEN_LOW.roundToInt()}% or under"
            val said = listOfNotNull(
                spot.takeIf { it.isNotEmpty() }?.let { s ->
                    if (s.size == 1) "It read ${s[0].value.roundToInt()}% ${moment(i, s[0].start)}${takenWith(i, s[0])}."
                    else "${s.size} readings you took were $low (${s.joinToString(", ") { "${it.value.roundToInt()}%" }}), ${AlertRules.span(i, s.first().start, s.last().start)}."
                },
                ring.takeIf { it.isNotEmpty() }?.let { r ->
                    if (spot.isEmpty()) "${r.size} readings within an hour were $low (lowest ${r.minOf { it.value }.roundToInt()}%), ${AlertRules.span(i, r.first().start, r.last().start)}, while you were awake and still."
                    else "Your ${AlertRules.names(i, r.map { it.deviceId }.distinct()).joinToString(" and ")} also had ${r.size} readings at $low around then."
                },
            )
            Candidate(
                key = "oxygen-rest:${first.start / HOUR}",
                kind = AlertKind.LOW_OXYGEN,
                level = if (urgent) AlertLevel.URGENT else AlertLevel.DOCTOR,
                title = if (urgent) "Your blood oxygen read very low while you were resting" else "Your blood oxygen read low while you were resting",
                body = said.joinToString(" ") + " Devices on a finger or wrist can misread with cold hands, nail polish or movement.",
                advice = if (urgent) {
                    "If you're short of breath, confused, or your lips or face look blue or grey, call your local emergency number now. " +
                        "Otherwise, sit still for a few minutes with warm hands and re-check: if it's still ${OXYGEN_URGENT.roundToInt()}% or under, get medical help now (a doctor, a nurse line, or an emergency department). " +
                        "If a doctor has told you your usual is lower (with COPD, say), go by what they said."
                } else {
                    "Sit still for a few minutes with warm hands and re-check. If it's still ${OXYGEN_LOW.roundToInt()}% or under, get medical advice today (a doctor, or in the UK, NHS 111). " +
                        "If you're short of breath, confused, or your lips or face look blue or grey, call your local emergency number now."
                },
                evidence = listOfNotNull(
                    AlertReading("Lowest", "${lowest.roundToInt()}%"),
                    spot.takeIf { it.isNotEmpty() }?.let { AlertReading("Readings you took", it.joinToString(", ") { r -> "${r.value.roundToInt()}%" }) },
                    ring.takeIf { it.isNotEmpty() }?.let { AlertReading("Low readings", if (spot.isEmpty()) "${it.size} in an hour" else "${it.size} from a ring or watch") },
                ),
                start = first.start, end = last.start.takeIf { run.size > 1 }, devices = AlertRules.names(i, run.map { it.deviceId }.distinct()),
            )
        }
    }

    // ---- Blood pressure ----

    /**
     * 180 systolic or 120 diastolic or higher could need care now: the American Heart Association's
     * "hypertensive crisis" (heart.org, "Understanding Blood Pressure Readings"), re-checked after
     * 5 minutes, with emergency services at once for chest pain, shortness of breath, back pain,
     * numbness or weakness, a change in vision or trouble speaking.
     */
    const val BP_CRISIS_SYSTOLIC = 180
    const val BP_CRISIS_DIASTOLIC = 120

    /**
     * Under 90/60 is low (NHS, "Low blood pressure (hypotension)"): an alert only with dizziness or
     * faintness noted within 3 hours, or a heart rate of [BP_LOW_FAST_HEART] or more with it.
     */
    const val BP_LOW_SYSTOLIC = 90
    const val BP_LOW_DIASTOLIC = 60
    const val BP_LOW_FAST_HEART = 100.0

    /** Readings grouped into runs, each within [gap] of the last. */
    private fun <T> runs(items: List<T>, at: (T) -> Long, gap: Long): List<List<T>> {
        val out = mutableListOf<MutableList<T>>()
        for (x in items.sortedBy(at)) {
            val last = out.lastOrNull()
            if (last != null && at(x) - at(last.last()) <= gap) last += x else out += mutableListOf(x)
        }
        return out
    }

    fun bloodPressure(i: Input): List<Candidate> {
        val from = i.now - i.lookbackMs
        val readings = i.bloodPressure.filter { it.at >= from && it.systolic in 40..300 && it.diastolic in 20..200 }
        val out = mutableListOf<Candidate>()
        for (run in runs(readings.filter { it.systolic >= BP_CRISIS_SYSTOLIC || it.diastolic >= BP_CRISIS_DIASTOLIC }, { it.at }, HOUR)) {
            val first = run.first()
            out += Candidate(
                key = "bp-high:${first.at / HOUR}",
                kind = AlertKind.HIGH_BLOOD_PRESSURE,
                level = AlertLevel.URGENT,
                title = "Your blood pressure read very high",
                body = "It read ${run.joinToString(", then ") { "${it.systolic}/${it.diastolic}" }}, ${moment(i, first.at)}" + (first.source?.let { " (from $it)" } ?: "") +
                    ". $BP_CRISIS_SYSTOLIC/$BP_CRISIS_DIASTOLIC or higher is very high. A cuff that's the wrong size, talking, or having just moved can push a reading up.",
                advice = "If you have chest pain, shortness of breath, back pain, numbness or weakness, a change in your vision or trouble speaking, call your local emergency number now. " +
                    "Otherwise, sit quietly for 5 minutes and re-check. If it's still $BP_CRISIS_SYSTOLIC/$BP_CRISIS_DIASTOLIC or higher, contact your doctor straight away.",
                evidence = listOf(AlertReading("Highest", "${run.maxOf { it.systolic }}/${run.maxOf { it.diastolic }} mmHg"), AlertReading("Readings", "${run.size}")),
                start = first.at, end = run.last().at.takeIf { run.size > 1 }, devices = run.mapNotNull { it.source }.distinct(),
            )
        }
        val heart = AlertRules.heartLine(i)
        for (b in readings.filter { it.systolic < BP_LOW_SYSTOLIC || it.diastolic < BP_LOW_DIASTOLIC }) {
            val dizzy = i.dizzy.any { kotlin.math.abs(it - b.at) <= 3 * HOUR }
            val rate = b.pulse?.toDouble() ?: heart.filter { kotlin.math.abs(it.t - b.at) <= 10 * MINUTE }.map { it.v }.takeIf { it.isNotEmpty() }?.let(::median)
            val fast = rate != null && rate >= BP_LOW_FAST_HEART
            if (!dizzy && !fast) continue
            out += Candidate(
                key = "bp-low:${b.at / HOUR}",
                kind = AlertKind.LOW_BLOOD_PRESSURE,
                level = AlertLevel.DOCTOR,
                title = "Your blood pressure read low",
                body = "It read ${b.systolic}/${b.diastolic}, ${moment(i, b.at)}" +
                    listOfNotNull(if (dizzy) "you noted feeling dizzy or faint around then" else null, if (fast) "your heart rate was about ${rate!!.roundToInt()} bpm" else null)
                        .joinToString(" and ", prefix = ", and ") + ".",
                advice = "Sit or lie down, have a drink of water, and re-check in a few minutes. It's worth calling a doctor or a nurse line today. " +
                    "If you faint, have chest pain, feel confused, or feel cold and clammy with fast breathing, call your local emergency number now.",
                evidence = listOfNotNull(AlertReading("Reading", "${b.systolic}/${b.diastolic} mmHg"), rate?.let { AlertReading("Heart rate", "${it.roundToInt()} bpm") }),
                start = b.at, end = null, devices = listOfNotNull(b.source),
            )
        }
        return out.distinctBy { it.key }
    }

    // ---- An irregular pulse from a blood pressure monitor (with AlertSettings.rhythm) ----

    /**
     * A cuff that flags an irregular pulse ([com.health.api.BloodPressure.irregularPulse], Bluetooth's
     * Blood Pressure profile) on [IRREGULAR_PULSE_READINGS] or more readings within
     * [IRREGULAR_PULSE_WINDOW_MS]: worth mentioning to a doctor. One flag is often movement or talking
     * during the reading, so it takes two; the flag isn't a diagnosis (only an ECG tells what a rhythm
     * is), so the alert never names a condition: an irregular pulse can have many causes.
     */
    const val IRREGULAR_PULSE_READINGS = 2
    const val IRREGULAR_PULSE_WINDOW_MS = 14 * DAY

    /**
     * Flags each within [IRREGULAR_PULSE_WINDOW_MS] of the last are one alert (keyed by the first),
     * raised while the latest is within the lookback and has [IRREGULAR_PULSE_READINGS] or more in the
     * fortnight up to it.
     */
    fun irregularPulse(i: Input): List<Candidate> {
        val flagged = i.bloodPressure.filter { it.irregularPulse == true && it.at <= i.now }.distinctBy { it.at }
        return runs(flagged, { it.at }, IRREGULAR_PULSE_WINDOW_MS).mapNotNull { run ->
            val latest = run.last()
            val recent = run.filter { it.at >= latest.at - IRREGULAR_PULSE_WINDOW_MS }
            if (latest.at < i.now - i.lookbackMs || recent.size < IRREGULAR_PULSE_READINGS) return@mapNotNull null
            Candidate(
                key = "irregular-pulse:${run.first().at / HOUR}",
                kind = AlertKind.IRREGULAR_PULSE,
                level = AlertLevel.DOCTOR,
                title = "Your blood pressure monitor noticed an irregular pulse",
                body = "Your blood pressure monitor noticed an irregular pulse. This is worth mentioning to a doctor; it can have many causes. " +
                    "It flagged ${recent.size} readings in the last 2 weeks, the latest ${moment(i, latest.at)}" + (latest.source?.let { " (from $it)" } ?: "") + ".",
                advice = "Show a doctor these readings. For the next ones, sit still and quiet for 5 minutes first, with your arm resting at heart height: moving or talking during a reading can set the flag off too. " +
                    AlertRules.EMERGENCY.replace("now.", "straight away."),
                evidence = listOfNotNull(
                    AlertReading("Readings flagged", "${recent.size} in 2 weeks"),
                    AlertReading("Latest", "${latest.systolic}/${latest.diastolic} mmHg" + (latest.pulse?.let { ", pulse $it" } ?: "")),
                ),
                start = recent.first().at, end = latest.at, devices = recent.mapNotNull { it.source }.distinct(),
            )
        }
    }

    // ---- Glucose ----

    /**
     * Under 3.0 mmol/L (54 mg/dL) is a severe low that could need care now; under 3.9 (70) a low to
     * treat now (American Diabetes Association, Standards of Care, "Hypoglycemia": level 2 and
     * level 1), with the 15-15 rule (15 g of fast sugar, re-check in 15 minutes).
     */
    const val GLUCOSE_SEVERE_LOW = 3.0
    const val GLUCOSE_LOW = 3.9

    /**
     * Over 16.7 mmol/L (300 mg/dL), or over 13.9 (250) twice: contact the care team (ADA: check for
     * ketones over 240 mg/dL; NHS, "Diabetic ketoacidosis": being sick and fast or deep breathing
     * need help now, so fast breathing recorded makes it urgent).
     */
    const val GLUCOSE_VERY_HIGH = 16.7
    const val GLUCOSE_HIGH = 13.9

    /** A reading in the person's units: "2.8 mmol/L", "50 mg/dL". */
    fun glucose(i: Input, mmol: Double): String = if (i.glucoseUnit == GlucoseUnit.MG_DL) "${(mmol * 18.016).roundToInt()} mg/dL" else "${one(mmol)} mmol/L"

    fun glucose(i: Input): List<Candidate> {
        val from = i.now - i.lookbackMs
        val readings = i.glucose.filter { it.at >= from && it.mmolL in 0.5..50.0 }.sortedBy { it.at }
        val out = mutableListOf<Candidate>()
        for (run in runs(readings.filter { it.mmolL < GLUCOSE_LOW }, { it.at }, HOUR)) {
            val lowest = run.minOf { it.mmolL }
            val severe = lowest < GLUCOSE_SEVERE_LOW
            val treat = "Treat it now: 15 g of fast-acting sugar, such as glucose tablets or a small glass of juice, then re-check in 15 minutes, " +
                "and again until you're above ${glucose(i, GLUCOSE_LOW)}; then have a snack or meal."
            out += Candidate(
                key = "glucose-low:${run.first().at / HOUR}",
                kind = AlertKind.LOW_GLUCOSE,
                level = if (severe) AlertLevel.URGENT else AlertLevel.DOCTOR,
                title = if (severe) "Your blood glucose read very low" else "Your blood glucose read low",
                body = "It read ${glucose(i, lowest)}, ${moment(i, run.first().at)}" + (run.first().source?.let { " (from $it)" } ?: "") + ". A sensor pressed on in your sleep can read low, so re-check with a finger-prick if you can.",
                advice = if (severe) {
                    "If you can't safely eat or drink, are very drowsy or confused, or have a seizure, someone should call your local emergency number now (and give glucagon if you have it). $treat " +
                        "Tell your care team about it."
                } else {
                    "$treat If lows keep happening, tell your care team. If you become very drowsy or confused, someone should call your local emergency number."
                },
                evidence = listOf(AlertReading("Lowest", glucose(i, lowest)), AlertReading("Readings", "${run.size}")),
                start = run.first().at, end = run.last().at.takeIf { run.size > 1 }, devices = run.mapNotNull { it.source }.distinct(),
            )
        }
        val veryHigh = readings.firstOrNull { it.mmolL > GLUCOSE_VERY_HIGH }
        val highs = readings.filter { it.mmolL > GLUCOSE_HIGH }.distinctBy { it.at / (15 * MINUTE) }
        val first = veryHigh ?: highs.getOrNull(1)?.let { highs.first() }
        if (first != null) {
            val breathingFast = (breathingIn(i, first.at - 3 * HOUR, i.now).takeIf { it.isNotEmpty() }?.let(::median) ?: latestNight(i)?.day?.respiratoryRate ?: 0.0) >= INFECTION_BREATHING
            val highest = readings.maxOf { it.mmolL }
            out += Candidate(
                key = "glucose-high:${i.zone.dateOf(first.at)}",
                kind = AlertKind.HIGH_GLUCOSE,
                level = if (breathingFast) AlertLevel.URGENT else AlertLevel.DOCTOR,
                title = "Your blood glucose has read high",
                body = (if (veryHigh != null) "It read ${glucose(i, highest)}, ${moment(i, veryHigh.at)}" else "It read over ${glucose(i, GLUCOSE_HIGH)} ${highs.size} times, the first ${moment(i, first.at)}") +
                    (if (breathingFast) ", and your breathing has been fast" else "") + ". Re-check with a finger-prick if you can.",
                advice = "If you're being sick, breathing fast or deeply, very thirsty and drowsy, or confused, call your local emergency number now. " +
                    "Otherwise, contact your care team today: drink water, re-check in a couple of hours, and check for ketones if you've been told to.",
                evidence = listOf(AlertReading("Highest", glucose(i, highest)), AlertReading("High readings", "${highs.size}")),
                start = first.at, end = null, devices = readings.filter { it.mmolL > GLUCOSE_HIGH }.mapNotNull { it.source }.distinct(),
            )
        }
        return out
    }

    // ---- Quick weight gain ----

    /**
     * 1 kg (2 lb) or more in a day, or 2 kg (5 lb) in a week, from a scale (entries typed in are
     * left out): can be fluid building up, which people with heart failure are told to watch for
     * (American Heart Association, "Managing Heart Failure Symptoms": call for a gain of 2–3 lb in
     * a day or 5 lb in a week).
     */
    const val WEIGHT_DAY_KG = 1.0
    const val WEIGHT_WEEK_KG = 2.0

    private fun weight(i: Input, kg: Double): String = if (i.units == Units.IMPERIAL) "${one(kg * 2.20462)} lb" else "${one(kg)} kg"

    fun weightGain(i: Input): List<Candidate> {
        val weighIns = i.samples.filter { it.metric == Metric.WEIGHT && !it.manual && it.value in 20.0..400.0 }.sortedBy { it.start }
        val latest = weighIns.lastOrNull()?.takeIf { it.start >= i.now - i.lookbackMs } ?: return emptyList()
        fun gainSince(from: Long, to: Long) = weighIns.filter { it.start in from..to }.minOfOrNull { it.value }?.let { latest.value - it }
        val day = gainSince(latest.start - 30 * HOUR, latest.start - 12 * HOUR)?.takeIf { it >= WEIGHT_DAY_KG }
        val week = gainSince(latest.start - 7 * DAY - 6 * HOUR, latest.start - 12 * HOUR)?.takeIf { it >= WEIGHT_WEEK_KG }
        if (day == null && week == null) return emptyList()
        val what = if (day != null) "${weight(i, day)} more than a day before" else "${weight(i, week!!)} more than earlier this week"
        return listOf(
            Candidate(
                key = "weight-gain:${i.zone.dateOf(latest.start)}",
                kind = AlertKind.WEIGHT_GAIN,
                level = AlertLevel.WATCH,
                title = "Your weight has gone up quickly",
                body = "Your scale read ${weight(i, latest.value)}, ${moment(i, latest.start)}: $what. A quick gain like this can be fluid. Re-check tomorrow morning, at the same time and in the same clothes.",
                advice = "If you have a heart, kidney or liver condition, or you notice swelling (in your ankles, legs or tummy) or breathlessness, call your care team. " +
                    "If you're very short of breath or have chest pain, call your local emergency number now.",
                evidence = listOfNotNull(
                    AlertReading("Latest", weight(i, latest.value)),
                    day?.let { AlertReading("In a day", "+${weight(i, it)}") },
                    week?.let { AlertReading("In a week", "+${weight(i, it)}") },
                ),
                start = latest.start, end = null, devices = AlertRules.names(i, listOf(latest.deviceId)),
            ),
        )
    }

    // ---- Words ----

    private fun one(v: Double) = "%.1f".format(Locale.ROOT, v)

    private fun trim(v: Double) = if (v == Math.floor(v)) v.roundToInt().toString() else one(v)

    private val CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)

    /** "at 2:10 pm today", "at 11:50 pm yesterday", "at 9:05 am on Nov 14". */
    fun moment(i: Input, t: Long): String {
        val day = i.zone.dateOf(t)
        val today = i.zone.today(i.now)
        val whenDay = when (day) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            else -> "on " + day.format(DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH))
        }
        return "at ${Instant.ofEpochMilli(t).atZone(i.zone.zone).format(CLOCK).lowercase()} $whenDay"
    }
}
