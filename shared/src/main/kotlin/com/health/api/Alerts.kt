package com.health.api

import kotlinx.serialization.Serializable

/*
 * Health alerts (GET /api/alerts): the server watches what the devices send and says so when a
 * reading looks out of the ordinary for the person, worth a doctor's look, or urgent. They're a
 * heads-up from consumer devices, never a diagnosis, and say so.
 */

/** How soon to act. */
@Serializable
enum class AlertLevel {
    /** Could need care now: the advice says when to call emergency services. */
    URGENT,
    /** Worth telling a doctor about soon. */
    DOCTOR,
    /** Worth keeping an eye on. */
    WATCH,
}

/**
 * The emergency level: an alert whose advice says when to call emergency services now
 * ([AlertLevel.URGENT], and only that). The phone sounds its emergency alarm for these, and never
 * for any other level.
 */
val AlertLevel.isEmergency: Boolean get() = this == AlertLevel.URGENT

@Serializable
enum class AlertKind(val label: String) {
    HIGH_HEART_RATE("High heart rate at rest"),
    LOW_HEART_RATE("Low heart rate"),
    /** Only from a chest strap's beat-to-beat timing ([Metric.IRREGULAR_RHYTHM]). */
    IRREGULAR_RHYTHM("Irregular heart rhythm"),
    LOW_OXYGEN("Low blood oxygen"),
    OXYGEN_DIPS("Blood oxygen dips at night"),
    GETTING_SICK("Signs you may be getting ill"),
    RESTING_HEART_RISE("Resting heart rate has stayed up"),
    // The ones below are each off until the person turns them on (ExtraAlerts). LOW_OXYGEN also
    // covers readings at rest (ExtraAlert.OXYGEN_AT_REST).
    /**
     * Skin temperature well above the person's usual (a ring or watch can't measure a fever, so it
     * says to check with a thermometer), or a thermometer's reading of 38 °C (100.4 °F) or more,
     * which takes over an open skin-temperature one.
     */
    POSSIBLE_FEVER("Possible fever"),
    /** A raised skin temperature with a fast resting heart rate and fast breathing in the same hours. */
    INFECTION_SIGNS("Signs that can come with a serious infection"),
    FAST_BREATHING("Fast breathing at rest"),
    HIGH_BLOOD_PRESSURE("Very high blood pressure"),
    LOW_BLOOD_PRESSURE("Low blood pressure"),
    LOW_GLUCOSE("Low blood glucose"),
    HIGH_GLUCOSE("High blood glucose"),
    WEIGHT_GAIN("Quick weight gain"),
    /** A thermometer's reading of 35 °C (95 °F) or under ([ExtraAlert.THERMOMETER], or with [ExtraAlert.FEVER]). */
    LOW_TEMPERATURE("Low body temperature"),
    /** A blood pressure monitor flagged an irregular pulse on two or more readings within 14 days (with [AlertSettings.rhythm]). Never called atrial fibrillation. */
    IRREGULAR_PULSE("Irregular pulse noticed by a blood pressure monitor"),
}

/**
 * The alerts that are off until the person turns them on, with what each watches for, in both
 * kinds of units (the numbers' sources are in the server's AlertRules).
 */
@Serializable
enum class ExtraAlert(val label: String, val help: String) {
    FEVER(
        "Possible fever",
        "When your skin temperature stays 1 °C (1.8 °F) above your usual for that time of day for 2 hours, or 0.6 °C (1.1 °F) with your resting heart rate and breathing up. " +
            "A ring or watch can't measure a fever itself, so it asks you to check with a thermometer. Your thermometer's readings are watched too.",
    ),
    THERMOMETER(
        "Thermometer readings",
        "When a thermometer reads 38 °C (100.4 °F) or more, a fever: 39.4 °C (103 °F) means calling a doctor now, and 40 °C (104 °F), or a fever with a fast heart rate and fast breathing, " +
            "could need care now. 35 °C (95 °F) or under is too cold and could need care now. On with Possible fever too.",
    ),
    INFECTION(
        "Signs that can come with a serious infection",
        "When a raised skin temperature comes with a resting heart rate of 100 or more and 22 or more breaths a minute, in the same hours.",
    ),
    FAST_BREATHING("Fast breathing at rest", "When you take 24 or more breaths a minute, asleep or at rest, for half an hour or more, and more than you usually do."),
    OXYGEN_AT_REST("Low blood oxygen at rest", "When three readings within an hour, awake and still, are 92% or under. 88% or under could need care now."),
    BLOOD_PRESSURE("Blood pressure out of range", "180/120 or higher, or under 90/60 with dizziness noted or a fast heart rate."),
    GLUCOSE(
        "Blood glucose out of range",
        "Under 3.9 mmol/L (70 mg/dL), and under 3.0 (54) could need care now; over 16.7 (300), or over 13.9 (250) twice.",
    ),
    WEIGHT_GAIN("Quick weight gain", "1 kg (2 lb) in a day, or 2 kg (5 lb) in a week, from a scale's weigh-ins (not ones entered by hand)."),
}

/** Which of the [ExtraAlert]s the person turned on: all off to start. */
@Serializable
data class ExtraAlerts(
    val fever: Boolean = false,
    val infection: Boolean = false,
    val fastBreathing: Boolean = false,
    val oxygenAtRest: Boolean = false,
    val bloodPressure: Boolean = false,
    val glucose: Boolean = false,
    val weightGain: Boolean = false,
    /** Thermometer readings ([ExtraAlert.THERMOMETER]). Saved without it (by an older app), what was saved stays. */
    val thermometer: Boolean? = null,
) {
    /** Whether a thermometer's readings are watched: with [ExtraAlert.THERMOMETER], or [ExtraAlert.FEVER]. */
    val thermometerReadings: Boolean get() = fever || thermometer == true

    fun on(a: ExtraAlert): Boolean = when (a) {
        ExtraAlert.FEVER -> fever
        ExtraAlert.THERMOMETER -> thermometer == true
        ExtraAlert.INFECTION -> infection
        ExtraAlert.FAST_BREATHING -> fastBreathing
        ExtraAlert.OXYGEN_AT_REST -> oxygenAtRest
        ExtraAlert.BLOOD_PRESSURE -> bloodPressure
        ExtraAlert.GLUCOSE -> glucose
        ExtraAlert.WEIGHT_GAIN -> weightGain
    }

    fun with(a: ExtraAlert, on: Boolean): ExtraAlerts = when (a) {
        ExtraAlert.FEVER -> copy(fever = on)
        ExtraAlert.THERMOMETER -> copy(thermometer = on)
        ExtraAlert.INFECTION -> copy(infection = on)
        ExtraAlert.FAST_BREATHING -> copy(fastBreathing = on)
        ExtraAlert.OXYGEN_AT_REST -> copy(oxygenAtRest = on)
        ExtraAlert.BLOOD_PRESSURE -> copy(bloodPressure = on)
        ExtraAlert.GLUCOSE -> copy(glucose = on)
        ExtraAlert.WEIGHT_GAIN -> copy(weightGain = on)
    }
}

/** What the person said about an alert when putting it away. */
@Serializable
enum class AlertFeedback(val label: String) {
    ACTIVE("I was active"),
    EXPECTED("I know why"),
    DEVICE("The device slipped or misread"),
    DOCTOR("I'm getting it checked"),
    OTHER("Something else"),
}

/**
 * What the person said about an alert on the signs of getting ill ([AlertKind.GETTING_SICK],
 * [AlertKind.RESTING_HEART_RISE]) when putting it away. The server learns from the first two (see
 * [AlertTuning]). Kept apart from [AlertFeedback], so an older app still reads the list.
 */
@Serializable
enum class IllnessFeedback(val label: String) {
    FELT_FINE("I felt fine"),
    GETTING_SICK("I was getting sick"),
    SOMETHING_ELSE("Something else explains it (alcohol, workout, stress…)"),
}

/** The four signs of getting ill, each against the person's own usual. */
@Serializable
enum class IllnessSign(val label: String) {
    RESTING_HEART_RATE("resting heart rate"),
    HRV("HRV"),
    TEMPERATURE("temperature"),
    BREATHING("breathing"),
}

/**
 * How readily the signs of getting ill raise an alert ([AlertSettings.illnessSensitivity]):
 * [FEWER] needs 3 of the 4 signs, [BALANCED] 2 of 4, [EARLIER] 2 of 4 at lower thresholds
 * (docs/API.md "Health alerts" has the numbers).
 */
@Serializable
enum class IllnessSensitivity(val label: String, val help: String) {
    FEWER("Fewer alerts", "Only when three of the four signs show together."),
    BALANCED("Balanced", "When two of the four signs show together."),
    EARLIER("Earlier", "When two signs show, even a little smaller. More heads-ups, and more that turn out to be nothing."),
}

/**
 * One sign the person's own answers have tuned: after "I felt fine" on alerts it was part of, it
 * counts a little less (its threshold times [factor], 1.1–1.5). "I was getting sick" takes a step
 * back; `DELETE /api/alerts/tuning` puts every sign back as it started.
 */
@Serializable
data class AlertTuning(
    val sign: IllnessSign,
    val factor: Double,
    /** Alerts with this sign the person said they felt fine after (since it was last as it started). */
    val feltFine: Int,
    /** And said they were getting sick. */
    val gettingSick: Int = 0,
    /** "Tuned to you: temperature counts a little less (3 alerts you said you felt fine)". */
    val text: String,
)

/** One reading behind an alert: "Highest" · "146 bpm". */
@Serializable
data class AlertReading(val label: String, val value: String)

@Serializable
data class HealthAlert(
    val id: String,
    val kind: AlertKind,
    val level: AlertLevel,
    val title: String,
    val body: String,
    /** What to do. For [AlertLevel.URGENT], it starts with when to call emergency services. */
    val advice: String,
    val evidence: List<AlertReading> = emptyList(),
    /** When it began and (for a spell) ended. */
    val start: Long,
    val end: Long? = null,
    /** The devices whose readings it came from. */
    val devices: List<String> = emptyList(),
    val createdAt: Long,
    val seenAt: Long? = null,
    val dismissedAt: Long? = null,
    val feedback: AlertFeedback? = null,
    /** The signs behind an alert on getting ill (what an answer about it tunes). */
    val signs: List<IllnessSign> = emptyList(),
    /** What the person said about an alert on getting ill ([aboutIllness]). */
    val illnessFeedback: IllnessFeedback? = null,
) {
    /** An alert on the signs of getting ill: put away with [IllnessFeedback]'s three choices. */
    val aboutIllness: Boolean get() = kind == AlertKind.GETTING_SICK || kind == AlertKind.RESTING_HEART_RISE
}

/** Each person's alert settings (PUT /api/alerts/settings). */
@Serializable
data class AlertSettings(
    val enabled: Boolean = true,
    /** Heart rate (bpm) that counts as high when it stays there for 10 minutes at rest: 100–180. */
    val highHeartRate: Int = 120,
    /** Heart rate (bpm) that counts as low when it stays there for 10 minutes while awake: 30–60. */
    val lowHeartRate: Int = 40,
    /** Blood oxygen (%) that counts as low: 85–94. */
    val lowOxygen: Int = 90,
    /** Watch for the signs of getting ill (resting heart rate, HRV, temperature and breathing together). */
    val illness: Boolean = true,
    /** Watch a chest strap's rhythm, and a blood pressure monitor's irregular-pulse flag ([AlertKind.IRREGULAR_PULSE]). */
    val rhythm: Boolean = true,
    /** Tell the person by notification (the phone, and the browser if it's set up). */
    val notify: Boolean = true,
    /**
     * How readily the signs of getting ill raise an alert. The server always answers with it; saved
     * without it (by an older app), what was saved before stays.
     */
    val illnessSensitivity: IllnessSensitivity? = null,
    /** The alerts that are off until turned on. As with [illnessSensitivity], saved without it, what was saved stays. */
    val extra: ExtraAlerts? = null,
    /**
     * Whether the phone's emergency alarm is armed, as the phone last said (the alarm and its
     * settings live on each phone; this mirrors it for the web). On to start; saved without it,
     * what was saved stays.
     */
    val emergencyAlarm: Boolean? = null,
) {
    /** [emergencyAlarm], on where it isn't set. */
    val alarmArmed: Boolean get() = emergencyAlarm ?: true

    /** [extra], or all off where it isn't set. */
    val extras: ExtraAlerts get() = extra ?: ExtraAlerts()

    /** [illnessSensitivity], or [IllnessSensitivity.BALANCED] where it isn't set. */
    val sensitivity: IllnessSensitivity get() = illnessSensitivity ?: IllnessSensitivity.BALANCED

    fun clamped() = copy(
        highHeartRate = highHeartRate.coerceIn(100, 180),
        lowHeartRate = lowHeartRate.coerceIn(30, 60),
        lowOxygen = lowOxygen.coerceIn(85, 94),
    )
}

/** What the alerts can watch with the devices the person has: "Rhythm" · "Needs a chest strap". */
@Serializable
data class AlertWatch(val what: String, val how: String, val watching: Boolean)

@Serializable
data class HealthAlerts(
    /** Newest first. */
    val alerts: List<HealthAlert> = emptyList(),
    val settings: AlertSettings = AlertSettings(),
    val watching: List<AlertWatch> = emptyList(),
    /** What they can and can't do, plainly. */
    val limits: String = "",
    val checkedAt: Long? = null,
    /** The signs the person's answers have tuned (none: each as it started). */
    val tuning: List<AlertTuning> = emptyList(),
)

/**
 * Putting an alert away, with what the person said about it (POST /api/alerts/{id}/dismiss):
 * [feedback] for most, [illness] for one on getting ill ([HealthAlert.aboutIllness]).
 */
@Serializable
data class AlertDismiss(val feedback: AlertFeedback? = null, val illness: IllnessFeedback? = null)
