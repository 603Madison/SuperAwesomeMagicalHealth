package com.health.api

import kotlinx.serialization.Serializable

/*
 * Feeling ill: a cold, flu or COVID tracker, part of Symptoms & pain (Module.SYMPTOMS, shown with
 * Fields.SYMPTOMS_ILLNESS). An episode runs from when symptoms began to "I feel better", with
 * check-ins, home tests and what helped, all sealed like the other symptoms. The server works out
 * which of the three it looks most like, the stage, the trend and what usually comes next, from
 * public-health guidance (the sources are in the server's insights/Illness.kt). It never says what
 * someone has: only a test can tell COVID and flu apart.
 */

/** The three it can look like. */
@Serializable
enum class IllnessLike(val label: String, val name1: String) {
    COLD("Cold", "a cold"),
    FLU("Flu", "flu"),
    COVID("COVID", "COVID"),
}

/** What's asked at each check-in; [IllnessCheckIn.symptoms] is keyed by these names (others go in [IllnessCheckIn.other]). */
@Serializable
enum class IllnessSymptom(val label: String) {
    FEVER("Fever or feeling feverish"),
    CHILLS("Chills"),
    COUGH("Cough"),
    SORE_THROAT("Sore throat"),
    RUNNY_NOSE("Runny or stuffy nose"),
    SNEEZING("Sneezing"),
    HEADACHE("Headache"),
    BODY_ACHES("Body aches"),
    TIREDNESS("Tiredness"),
    TASTE_SMELL("Loss or change of taste or smell"),
    SHORT_OF_BREATH("Short of breath"),
    NAUSEA("Feeling sick or being sick"),
    DIARRHOEA("Diarrhoea"),
    ;

    companion object {
        /** How bad: 1 a little, 2 quite bad, 3 very bad (0 or missing: not there). */
        val LEVELS = listOf("A little", "Quite bad", "Very bad")
    }
}

/** How it began, as the person remembers it. */
@Serializable
enum class IllnessOnset(val label: String) {
    /** Within a few hours. */
    SUDDEN("Suddenly, within a few hours"),
    GRADUAL("Gradually, over a day or two"),
}

@Serializable
enum class IllnessTestKind(val label: String) {
    COVID_HOME("COVID home test"),
    COVID_PCR("COVID PCR test"),
    FLU("Flu test"),
}

@Serializable
enum class IllnessTestResult(val label: String) { POSITIVE("Positive"), NEGATIVE("Negative") }

@Serializable
data class IllnessTest(
    val at: Long,
    val kind: IllnessTestKind,
    val result: IllnessTestResult,
    val id: String? = null,
)

/**
 * One illness, from when symptoms began ([onset]) to feeling better ([end]). Sealed (EntryStore).
 * Tests are kept with it.
 */
@Serializable
data class IllnessEpisode(
    val onset: Long,
    val end: Long? = null,
    val onsetKind: IllnessOnset? = null,
    /** Someone the person was around had one of these (a test or a doctor said so). */
    val exposure: List<IllnessLike> = emptyList(),
    val tests: List<IllnessTest> = emptyList(),
    val note: String? = null,
    val id: String? = null,
    /** Set by the server: the day it began. */
    val date: String? = null,
)

/** Starting one (POST /api/illness): the episode, and the first check-in where given. */
@Serializable
data class IllnessStart(
    val onset: Long,
    val onsetKind: IllnessOnset? = null,
    val exposure: List<IllnessLike> = emptyList(),
    val checkIn: IllnessCheckIn? = null,
    val note: String? = null,
)

/** How it's going (POST /api/illness/{id}/checkins), as often as the person likes. Sealed. */
@Serializable
data class IllnessCheckIn(
    val at: Long,
    /** [IllnessSymptom] name to how bad (1–3). */
    val symptoms: Map<String, Int> = emptyMap(),
    /** The person's own words for anything else: "earache", "hoarse voice". */
    val other: List<String> = emptyList(),
    /** How they feel overall: 1 very unwell … 5 well. */
    val feeling: Int? = null,
    /** A temperature taken by hand, in °C (a thermometer's own readings come from its device). */
    val temperatureC: Double? = null,
    /** What helped: "rest", "fluids", "a warm drink", or a medicine's name. */
    val helps: List<String> = emptyList(),
    val note: String? = null,
    val episodeId: String? = null,
    val id: String? = null,
    val date: String? = null,
) {
    companion object {
        val HELPS = listOf("rest", "fluids", "a warm drink", "honey", "a steamy shower", "fresh air", "sleep")
    }
}

/** One plain reason, for or against one of the three. */
@Serializable
data class IllnessReason(val like: IllnessLike, val text: String, val supports: Boolean = true)

/**
 * Which it looks most like: never a diagnosis and never a percentage. [mostLike] is null while
 * there's too little to go on. [onlyATest] is always said.
 */
@Serializable
data class IllnessPicture(
    val mostLike: IllnessLike? = null,
    val alsoPossible: List<IllnessLike> = emptyList(),
    /** "Most like a cold" / "Your COVID test was positive" / "Too early to say". */
    val headline: String,
    val reasons: List<IllnessReason> = emptyList(),
    /** A test result settled it (a positive test, or a negative PCR). */
    val tested: Boolean = false,
    /** What to do about testing: re-test after a negative home test, and when. */
    val testAdvice: String? = null,
    val onlyATest: String = ONLY_A_TEST,
) {
    companion object {
        const val ONLY_A_TEST = "Only a test can tell COVID and flu apart: symptoms alone can't."
    }
}

@Serializable
enum class IllnessTrend(val label: String) {
    /** One check-in so far. */
    UNKNOWN("Check in again to see the trend"),
    EASING("Easing"),
    STEADY("About the same"),
    WORSENING("Getting worse"),
    /** Better, then worse again: worth a call to a doctor. */
    WORSE_AGAIN("Worse again after getting better"),
}

/** Where it is in the usual course, and what's next. */
@Serializable
data class IllnessCourse(
    /** Day 1 is the day symptoms began. */
    val day: Int,
    /** "Usually the worst days", "Usually easing". */
    val stage: String,
    val trend: IllnessTrend,
    val trendText: String,
    /** "Most people with a cold feel better by about day 7 to 10 (8–11 December)." */
    val betterBy: String? = null,
    /** What often comes next: "A cough can linger for a few weeks after the rest clears". */
    val next: List<String> = emptyList(),
    /** Set when it's taking longer than usual, or got worse after getting better: a gentle nudge to call a doctor. */
    val callDoctor: String? = null,
    /** The days with a fever (a thermometer's 38 °C or more, a reading typed in, or "feverish" in a check-in). */
    val feverDays: Int = 0,
    val lastFeverAt: Long? = null,
    /** Being around other people, as the current guidance has it, and where the person is with it. */
    val aroundOthers: String,
)

/** When to get help: always shown. */
@Serializable
data class IllnessHelp(
    /** "Call your local emergency number now if:" */
    val emergencyTitle: String,
    val emergency: List<String>,
    /** "Call a doctor today if:" */
    val doctorTitle: String,
    val doctor: List<String>,
    /**
     * For someone who may be at higher risk of getting very ill: call a doctor early, as
     * treatments work best started soon. Never names a medicine or a dose. Owner only.
     */
    val earlyCall: String? = null,
    val earlyReasons: List<String> = emptyList(),
)

/** One day of what devices measured, against the person's usual before it began. */
@Serializable
data class IllnessSignDay(
    val date: String,
    /** The day's highest thermometer reading (°C), with readings typed in at check-ins. */
    val temperatureC: Double? = null,
    val restingHr: Double? = null,
    val hrv: Double? = null,
    val breathing: Double? = null,
    /** Skin temperature against the device's usual (°C). */
    val skinTemp: Double? = null,
    /** How unwell from that day's check-ins: the symptoms' levels added up (higher is worse). */
    val load: Int? = null,
)

/** The person's usual before it began (the 4 weeks before), for the signs. */
@Serializable
data class IllnessUsual(val restingHr: Double? = null, val hrv: Double? = null, val breathing: Double? = null)

/** An episode, and everything worked out about it (GET /api/illness/{id}). */
@Serializable
data class IllnessView(
    val episode: IllnessEpisode,
    /** Oldest first. */
    val checkIns: List<IllnessCheckIn> = emptyList(),
    val picture: IllnessPicture,
    val course: IllnessCourse,
    val help: IllnessHelp,
    val days: List<IllnessSignDay> = emptyList(),
    val usual: IllnessUsual? = null,
    /** What devices noticed, plainly: "Resting heart rate 6 bpm above your usual on day 2". */
    val signs: List<String> = emptyList(),
    /** Medicines logged in Medications while it lasted (as-needed ones): "Paracetamol × 3". */
    val medicines: List<String> = emptyList(),
    val checkedInToday: Boolean = false,
    /** "Feeling ill · day 3 · most like a cold · easing": for Care and Today. */
    val line: String,
)

/** A past episode, for the history. */
@Serializable
data class IllnessPast(
    val id: String,
    val onset: Long,
    val end: Long? = null,
    val days: Int,
    val mostLike: IllnessLike? = null,
    val tested: Boolean = false,
    val line: String,
)

/** GET /api/illness: the open one (if any) and the ones before. */
@Serializable
data class IllnessOverview(
    val open: IllnessView? = null,
    val past: List<IllnessPast> = emptyList(),
)

/** Ending one (POST /api/illness/{id}/end): now, or when given. */
@Serializable
data class IllnessEnd(val at: Long? = null)

/**
 * The episode as numbers and facts only, for the assistant to explain later (never sent anywhere
 * yet: see the server's IllnessRules.facts).
 */
@Serializable
data class IllnessFacts(
    val day: Int,
    val ended: Boolean,
    val onsetKind: IllnessOnset? = null,
    val mostLike: IllnessLike? = null,
    val alsoPossible: List<IllnessLike> = emptyList(),
    val tests: List<String> = emptyList(),
    val trend: IllnessTrend,
    val feverDays: Int,
    val highestTemperatureC: Double? = null,
    /** Symptom name to its level at the latest check-in. */
    val latest: Map<String, Int> = emptyMap(),
    val restingHrAboveUsual: Double? = null,
    val callDoctor: Boolean = false,
    val higherRisk: Boolean = false,
)
