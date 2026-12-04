package com.health.app.ui.log

import com.health.api.ApiJson
import com.health.api.BloodPressure
import com.health.api.CheckIn
import com.health.api.ContinenceEntry
import com.health.api.ContinenceKind
import com.health.api.CycleDay
import com.health.api.Drink
import com.health.api.DrinkKind
import com.health.api.EnergyCheck
import com.health.api.FoodEntryInput
import com.health.api.GlucoseReading
import com.health.api.GlucoseUnit
import com.health.api.HabitTick
import com.health.api.MeasurementInput
import com.health.api.MeditationSession
import com.health.api.Metric
import com.health.api.MindfulnessSession
import com.health.api.MoodEntry
import com.health.api.SleepSession
import com.health.api.SymptomEntry
import com.health.api.TimelineKind
import com.health.api.Units
import com.health.api.WaterEntry
import com.health.api.Workout
import com.health.app.sync.QueuedLog
import com.health.app.ui.Format
import kotlinx.serialization.KSerializer
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Each way to log, as the request the outbox keeps ([QueuedLog]): the same endpoint and body the
 * app always sent, and the plain line Today shows while it waits ("Water · 250 ml"). Kept apart
 * from the screens, so the same thing logged from + or from its own page waits the same way.
 */
object Queued {
    private fun <T> body(serializer: KSerializer<T>, value: T) = ApiJson.encodeToString(serializer, value)

    private fun day(at: Long, zone: ZoneId): String = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString()

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** The day's start, for something of a whole day (a check-in, a habit ticked). */
    private fun dayStart(date: String, zone: ZoneId): Long = LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli()

    fun water(entry: WaterEntry, units: Units, zone: ZoneId, now: Long = System.currentTimeMillis()): QueuedLog {
        val at = entry.at ?: now
        return QueuedLog(method = "POST", path = "/api/water", body = body(WaterEntry.serializer(), entry.copy(at = at)), kind = TimelineKind.DRINK, title = "Water", detail = Format.water(entry.ml, units), at = at, date = entry.date)
    }

    fun measurement(input: MeasurementInput, units: Units, zone: ZoneId, now: Long = System.currentTimeMillis()): QueuedLog {
        val at = input.at ?: now
        val (kind, detail) = when (input.metric) {
            Metric.WEIGHT -> TimelineKind.WEIGHT to Format.weight(input.value, units)
            Metric.BODY_TEMPERATURE -> TimelineKind.MEASUREMENT to TemperatureEntry.shown(input.value, units)
            else -> TimelineKind.MEASUREMENT to "${Format.compact(input.value)} ${input.metric.unit}".trim()
        }
        return QueuedLog(method = "POST", path = "/api/measurements", body = body(MeasurementInput.serializer(), input.copy(at = at)), kind = kind, title = input.metric.label, detail = detail, at = at, date = day(at, zone))
    }

    fun workout(w: Workout, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/workouts", body = body(Workout.serializer(), w), kind = TimelineKind.WORKOUT,
        title = w.name ?: w.type.label, detail = Format.minutes(((w.end - w.start) / 60_000L).toInt()), at = w.start, date = day(w.start, zone),
    )

    fun sleep(s: SleepSession, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/sleep", body = body(SleepSession.serializer(), s), kind = TimelineKind.SLEEP,
        title = "Sleep", detail = Format.minutes(((s.end - s.start) / 60_000L).toInt()), at = s.start, date = day(s.end, zone),
    )

    fun checkIn(c: CheckIn, zone: ZoneId): QueuedLog = QueuedLog(
        method = "PUT", path = "/api/checkins/${enc(c.date)}", body = body(CheckIn.serializer(), c), kind = TimelineKind.CHECK_IN,
        title = "Check-in", at = dayStart(c.date, zone), date = c.date,
    )

    fun mood(m: MoodEntry, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/mind/moods", body = body(MoodEntry.serializer(), m), kind = TimelineKind.MOOD,
        title = "Mood", at = m.at, date = m.date ?: day(m.at, zone),
    )

    fun mindSession(s: MindfulnessSession, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/mind/sessions", body = body(MindfulnessSession.serializer(), s), kind = TimelineKind.CALM,
        title = "Calm", detail = Format.minutes(s.minutes.roundToInt().coerceAtLeast(1)), at = s.at, date = s.date ?: day(s.at, zone),
    )

    fun meditation(s: MeditationSession, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/meditations/sessions", body = body(MeditationSession.serializer(), s), kind = TimelineKind.CALM,
        title = "Meditation", detail = Format.minutes(s.minutes.roundToInt().coerceAtLeast(1)), at = s.startedAt, date = day(s.startedAt, zone),
    )

    fun energy(e: EnergyCheck, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/neuro/checks", body = body(EnergyCheck.serializer(), e), kind = TimelineKind.CHECK_IN,
        title = "Energy and focus", at = e.at, date = day(e.at, zone),
    )

    fun continence(entry: ContinenceEntry, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/continence/entries", body = body(ContinenceEntry.serializer(), entry),
        kind = when (entry.kind) {
            ContinenceKind.LEAK, ContinenceKind.BOWEL_LEAK, ContinenceKind.BEDWETTING -> TimelineKind.LEAK
            ContinenceKind.PAD_CHANGE -> TimelineKind.PRODUCT_CHANGE
            ContinenceKind.PELVIC_FLOOR -> TimelineKind.PELVIC_FLOOR
            else -> TimelineKind.BATHROOM
        },
        title = entry.kind.label, at = entry.at, date = day(entry.at, zone),
    )

    fun bloodPressure(bp: BloodPressure, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/vitals/bp", body = body(BloodPressure.serializer(), bp), kind = TimelineKind.BLOOD_PRESSURE,
        title = "Blood pressure", detail = "${bp.systolic}/${bp.diastolic}", at = bp.at, date = bp.date ?: day(bp.at, zone),
    )

    fun glucose(g: GlucoseReading, unit: GlucoseUnit, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/vitals/glucose", body = body(GlucoseReading.serializer(), g), kind = TimelineKind.GLUCOSE,
        title = "Glucose",
        detail = if (unit == GlucoseUnit.MG_DL) "${(g.mmolL * 18.016).roundToInt()} mg/dL" else "${Format.upTo2(g.mmolL)} mmol/L",
        at = g.at, date = g.date ?: day(g.at, zone),
    )

    fun habit(id: String, name: String, tick: HabitTick, zone: ZoneId): QueuedLog = QueuedLog(
        method = "PUT", path = "/api/habits/${enc(id)}/ticks", body = body(HabitTick.serializer(), tick), kind = TimelineKind.HABIT,
        title = name, detail = if (tick.count == 0) "Not done" else "Done", at = dayStart(tick.date, zone), date = tick.date,
    )

    fun symptom(e: SymptomEntry, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/symptoms/entries", body = body(SymptomEntry.serializer(), e), kind = TimelineKind.SYMPTOM,
        title = e.symptom.replaceFirstChar { it.uppercase() }, at = e.at, date = day(e.at, zone),
    )

    fun drink(d: Drink, units: Units, zone: ZoneId): QueuedLog = QueuedLog(
        method = "POST", path = "/api/drinks", body = body(Drink.serializer(), d), kind = TimelineKind.DRINK,
        title = d.name ?: d.kind.label, detail = if (d.kind == DrinkKind.WATER) Format.water(d.volumeMl, units) else "${d.volumeMl} ml",
        at = d.at, date = d.date ?: day(d.at, zone),
    )

    fun food(input: FoodEntryInput, zone: ZoneId, now: Long = System.currentTimeMillis()): QueuedLog = QueuedLog(
        method = "POST", path = "/api/food/entries", body = body(FoodEntryInput.serializer(), input), kind = TimelineKind.MEAL,
        title = input.food?.name ?: input.name ?: "Food", detail = input.meal.label,
        // Logged for today: now; for another day, that day (it shows there).
        at = if (input.date == day(now, zone)) now else dayStart(input.date, zone), date = input.date,
    )

    /** A dose marked in the app that couldn't be sent: [key] is the one its first try carried. [title] is what was said ("Estradiol taken"). */
    fun dose(log: com.health.api.DoseLog, title: String, key: String, zone: ZoneId): QueuedLog = QueuedLog(
        id = key, method = "POST", path = "/api/meds/doses", body = body(com.health.api.DoseLog.serializer(), log),
        kind = if (log.status == com.health.api.DoseStatus.SKIPPED) TimelineKind.DOSE_SKIPPED else TimelineKind.DOSE_TAKEN,
        title = title, at = log.at, date = day(log.at, zone),
    )

    fun cycleDay(d: CycleDay, zone: ZoneId): QueuedLog = QueuedLog(
        method = "PUT", path = "/api/cycle/days/${enc(d.date)}", body = body(CycleDay.serializer(), d), kind = TimelineKind.CYCLE_DAY,
        title = "Cycle", at = dayStart(d.date, zone), date = d.date,
    )
}
