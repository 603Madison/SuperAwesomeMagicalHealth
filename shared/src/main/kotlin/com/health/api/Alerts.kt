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
    /** Watch a chest strap's rhythm. */
    val rhythm: Boolean = true,
    /** Tell the person by notification (the phone, and the browser if it's set up). */
    val notify: Boolean = true,
    /**
     * How readily the signs of getting ill raise an alert. The server always answers with it; saved
     * without it (by an older app), what was saved before stays.
     */
    val illnessSensitivity: IllnessSensitivity? = null,
) {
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
