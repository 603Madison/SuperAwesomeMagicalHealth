package com.health.server.insights

import com.health.api.IllnessCheckIn
import com.health.api.IllnessCourse
import com.health.api.IllnessEpisode
import com.health.api.IllnessFacts
import com.health.api.IllnessHelp
import com.health.api.IllnessLike
import com.health.api.IllnessOnset
import com.health.api.IllnessPicture
import com.health.api.IllnessReason
import com.health.api.IllnessSignDay
import com.health.api.IllnessSymptom
import com.health.api.IllnessTestKind
import com.health.api.IllnessTestResult
import com.health.api.IllnessTrend
import com.health.api.IllnessUsual
import com.health.api.UrgentRules
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Feeling ill: which of a cold, flu or COVID an episode looks most like, where it is in the usual
 * course, the trend, what usually comes next, and when to get help. Pure functions, so they're
 * easy to test and to read. It's a transparent points model, never a diagnosis: each sign adds a
 * few points to the ones it's typical of (and takes some from the one it isn't), every change
 * comes with its plain reason, and a test result outweighs everything else. No percentages.
 *
 * The sources, each checked on 3 December 2026:
 * - CDC, "Similarities and Differences between Flu and COVID-19" (page dated 17 September 2024):
 *   "You cannot tell the difference between flu and COVID-19 by the symptoms alone"; change in or
 *   loss of taste or smell is more frequent with COVID-19; flu symptoms start 1–4 days after
 *   infection, COVID-19's 2–5 (up to 14); people with COVID-19 are contagious for about 8 days
 *   after symptoms begin, with flu most contagious in the first 3 days.
 * - CDC, "Signs and Symptoms of Flu" (26 August 2024): "Flu symptoms usually come on suddenly";
 *   fever is common and lasts 3–4 days; most people recover in a few days to less than two weeks;
 *   emergency warning signs include difficulty breathing, persistent chest pain or pressure,
 *   persistent dizziness or confusion, seizures, severe weakness, not urinating, and "fever or
 *   cough that improve but then return or worsen".
 * - CDC, "Cold Versus Flu" (8 August 2024): flu symptoms "are typically more intense and begin
 *   more abruptly"; people with colds are more likely to have a runny or stuffy nose.
 * - CDC, "About Common Cold" (19 February 2026): runny nose, congestion, cough, sneezing, sore
 *   throat, headache, mild body aches, fever usually low grade in adults; symptoms "usually peak
 *   within 2 to 3 days"; colds usually last less than a week.
 * - CDC, "Symptoms of COVID-19" (10 March 2025): the list of symptoms (fever or chills, cough,
 *   shortness of breath, sore throat, congestion or runny nose, new loss of taste or smell,
 *   fatigue, aches, headache, nausea or vomiting, diarrhoea) and the emergency warning signs:
 *   trouble breathing, persistent pain or pressure in the chest, new confusion, inability to wake
 *   or stay awake, and pale, grey or blue lips, nail beds or skin: "call 911".
 * - CDC, "Preventing Spread of Respiratory Viruses When You're Sick" (18 August 2025): back to
 *   normal activities when, for at least 24 hours, symptoms are getting better overall and there's
 *   been no fever (without fever-reducing medication); then added precautions for the next 5 days.
 * - CDC, "Treating Flu with Antiviral Drugs" (2 September 2025): they "work best when started
 *   early, ideally within two days after your flu symptoms begin"; early treatment is recommended
 *   for people at higher risk (asthma, diabetes, heart disease…).
 * - CDC, "COVID-19 Treatment" (5 February 2026): "Treatment must be started within 5-7 days of
 *   when your symptoms first start"; older adults and people with chronic lung disease, heart
 *   disease or a weakened immune system are more likely to get very sick.
 * - CDC, "Testing for COVID-19" (10 March 2025), citing the FDA: with symptoms, 2 negative
 *   antigen tests 48 hours apart (3 without symptoms).
 * - CDC, "Rapid Influenza Diagnostic Tests" (clinician guidance): rapid flu tests can miss flu,
 *   so a negative one doesn't rule it out.
 * - NHS, "Common cold" (reviewed 22 March 2024): a cold appears gradually, flu "quickly within a
 *   few hours"; with a cold you can usually carry on, flu leaves you exhausted; better in about 1
 *   to 2 weeks; see a GP for a high temperature for more than 3 days, symptoms not better after
 *   10 days, a cough for more than 3 weeks, or symptoms getting worse.
 * - NHS, "Flu" (reviewed 3 February 2026): seek advice if not improved after 7 days; urgent
 *   advice for people 65 or over, pregnant, or with a long-term condition or weakened immune
 *   system.
 * - NHS, "COVID-19 symptoms and what to do" (reviewed 11 November 2026): "Most people feel better
 *   within a few weeks"; long COVID past 12 weeks. NICE NG188: symptoms 4 to 12 weeks on are
 *   "ongoing symptomatic COVID-19".
 * - Wearables: resting heart rate and skin temperature rise with influenza-like illness and
 *   COVID-19 (Radin et al., Lancet Digital Health 2020; Mishra et al., Nature Biomedical
 *   Engineering 2020), more than with most colds: a small nudge only.
 */
object IllnessRules {
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR

    /** Everything known about an episode, for the rules. [temperatures] are °C, a thermometer's and those typed in. */
    data class Input(
        val episode: IllnessEpisode,
        val checkIns: List<IllnessCheckIn>,
        val temperatures: List<Pair<Long, Double>> = emptyList(),
        val days: List<IllnessSignDay> = emptyList(),
        val usual: IllnessUsual? = null,
        val now: Long,
        val zone: ZoneId,
        /** Why the person may be at higher risk (owner only): "you're 65 or over", "pregnancy". */
        val risk: List<String> = emptyList(),
        val fahrenheit: Boolean = false,
    ) {
        val ended: Boolean get() = episode.end.let { it != null && it <= now }
        val sorted: List<IllnessCheckIn> = checkIns.sortedBy { it.at }
    }

    // ---- What was logged ----

    /** Each symptom's worst level over the whole episode. */
    fun peaks(checkIns: List<IllnessCheckIn>): Map<String, Int> = checkIns.flatMap { it.symptoms.entries }
        .groupBy({ it.key }, { it.value }).mapValues { (_, v) -> v.max() }.filterValues { it > 0 }

    /** How unwell a check-in says: the levels added up, and how the person feels overall (5 well … 1 very unwell). */
    fun load(c: IllnessCheckIn): Int = c.symptoms.values.filter { it > 0 }.sum() + (c.feeling?.let { (5 - it).coerceIn(0, 4) } ?: 0)

    /** The times a fever was noted: a thermometer's 38 °C or more, or "fever or feeling feverish" at a check-in. */
    fun feverTimes(i: Input): List<Long> =
        (i.temperatures.filter { it.second >= UrgentRules.THERMOMETER_FEVER_C }.map { it.first } +
            i.sorted.filter { (it.symptoms[IllnessSymptom.FEVER.name] ?: 0) > 0 }.map { it.at }).sorted()

    fun day(i: Input): Int {
        val until = minOf(i.now, i.episode.end ?: i.now)
        return (ChronoUnit.DAYS.between(dateOf(i.episode.onset, i.zone), dateOf(until, i.zone)) + 1).toInt().coerceAtLeast(1)
    }

    // ---- Which it looks most like ----

    private class Scores {
        val points = IllnessLike.entries.associateWith { 0 }.toMutableMap()
        val reasons = mutableListOf<IllnessReason>()
        fun add(like: IllnessLike, n: Int, text: String? = null) {
            points[like] = points.getValue(like) + n
            if (text != null) reasons += IllnessReason(like, text, n > 0)
        }
    }

    fun picture(i: Input): IllnessPicture {
        val peaks = peaks(i.sorted)
        fun lvl(s: IllnessSymptom) = peaks[s.name] ?: 0
        val s = Scores()
        val fevers = feverTimes(i)
        val highest = i.temperatures.maxOfOrNull { it.second }

        when (i.episode.onsetKind) {
            IllnessOnset.SUDDEN -> {
                s.add(IllnessLike.FLU, 3, "It came on suddenly, within hours, as flu usually does.")
                s.add(IllnessLike.COLD, -1, "A cold usually comes on gradually.")
            }
            IllnessOnset.GRADUAL -> {
                s.add(IllnessLike.COLD, 2, "It came on gradually, as a cold usually does.")
                s.add(IllnessLike.FLU, -2, "Flu usually comes on suddenly, within hours.")
            }
            null -> {}
        }
        if (fevers.isNotEmpty()) {
            s.add(IllnessLike.FLU, 2, "You've had a fever, which is common with flu.")
            s.add(IllnessLike.COVID, 1)
            s.add(IllnessLike.COLD, -1, "A cold rarely brings much of a fever in adults.")
            if (highest != null && highest >= 39.0) s.add(IllnessLike.FLU, 1, "A high temperature (${temperature(39.0, i.fahrenheit)} or more) is more typical of flu.")
        }
        if (lvl(IllnessSymptom.TASTE_SMELL) > 0) s.add(IllnessLike.COVID, if (lvl(IllnessSymptom.RUNNY_NOSE) >= 2) 3 else 4, "A loss or change of taste or smell is more common with COVID than with flu.")
        if (lvl(IllnessSymptom.SNEEZING) > 0) s.add(IllnessLike.COLD, 2, "Sneezing is typical of a cold.")
        if (lvl(IllnessSymptom.RUNNY_NOSE) > 0) s.add(IllnessLike.COLD, 2, "A runny or stuffy nose is more typical of a cold than of flu.")
        if (lvl(IllnessSymptom.SORE_THROAT) > 0 && fevers.isEmpty()) s.add(IllnessLike.COLD, 1, "A sore throat without a fever often goes with a cold.")
        if (lvl(IllnessSymptom.BODY_ACHES) >= 2) {
            s.add(IllnessLike.FLU, 2, "Body aches as bad as these are common with flu; a cold's are usually mild.")
            s.add(IllnessLike.COVID, 1)
            s.add(IllnessLike.COLD, -1)
        }
        if (lvl(IllnessSymptom.CHILLS) > 0) {
            s.add(IllnessLike.FLU, 1, "Chills often come with flu's fever.")
            s.add(IllnessLike.COVID, 1)
        }
        if (lvl(IllnessSymptom.TIREDNESS) >= 2) {
            s.add(IllnessLike.FLU, 2, "Flu often leaves people exhausted.")
            s.add(IllnessLike.COVID, 1)
            if (lvl(IllnessSymptom.TIREDNESS) >= 3) s.add(IllnessLike.COLD, -1, "With a cold, most people can carry on much as usual.")
        }
        if (lvl(IllnessSymptom.SHORT_OF_BREATH) > 0) {
            s.add(IllnessLike.COVID, 2, "Shortness of breath can come with COVID, and isn't usual with a cold.")
            s.add(IllnessLike.FLU, 1)
        }
        if (lvl(IllnessSymptom.NAUSEA) > 0 || lvl(IllnessSymptom.DIARRHOEA) > 0) {
            s.add(IllnessLike.COVID, 1, "An upset stomach can come with COVID or flu, and rarely with a cold.")
            s.add(IllnessLike.FLU, 1)
        }
        // COVID shares flu's fever, aches and tiredness: said once.
        val shared = listOfNotNull(
            "a fever".takeIf { fevers.isNotEmpty() }, "chills".takeIf { lvl(IllnessSymptom.CHILLS) > 0 },
            "aches".takeIf { lvl(IllnessSymptom.BODY_ACHES) >= 2 }, "tiredness".takeIf { lvl(IllnessSymptom.TIREDNESS) >= 2 },
        )
        if (shared.isNotEmpty()) s.reasons += IllnessReason(IllnessLike.COVID, "${capital(words(shared))} can come with COVID too.")
        i.episode.exposure.distinct().forEach { like -> s.add(like, 3, "You were around someone with ${like.name1}.") }
        // What devices noticed: the body working harder, more usual with flu or COVID than a cold.
        val restingUp = restingUp(i)
        val skinUp = i.days.mapNotNull { it.skinTemp }.maxOrNull()
        if ((restingUp != null && restingUp >= 5) || (skinUp != null && skinUp >= 0.5)) {
            val what = if (restingUp != null && restingUp >= 5) "your resting heart rate is up ${restingUp.roundToInt()} bpm" else "your skin temperature is up at night"
            s.add(IllnessLike.FLU, 1, "Your devices show your body working hard ($what), which is more usual with flu or COVID than a cold.")
            s.add(IllnessLike.COVID, 1)
        }

        // ---- Tests: a result outweighs everything else ----
        val tests = i.episode.tests.filter { it.at >= i.episode.onset - 2 * DAY }.sortedBy { it.at }
        val covidPositive = tests.any { it.kind != IllnessTestKind.FLU && it.result == IllnessTestResult.POSITIVE }
        val fluPositive = tests.any { it.kind == IllnessTestKind.FLU && it.result == IllnessTestResult.POSITIVE }
        var testAdvice: String? = null
        if (covidPositive || fluPositive) {
            val first = when {
                covidPositive && fluPositive -> if (tests.first { it.result == IllnessTestResult.POSITIVE }.kind == IllnessTestKind.FLU) IllnessLike.FLU else IllnessLike.COVID
                covidPositive -> IllnessLike.COVID
                else -> IllnessLike.FLU
            }
            val reasons = buildList {
                if (covidPositive) add(IllnessReason(IllnessLike.COVID, "Your COVID test was positive."))
                if (fluPositive) add(IllnessReason(IllnessLike.FLU, "Your flu test was positive."))
            }
            return IllnessPicture(
                mostLike = first,
                alsoPossible = if (covidPositive && fluPositive) listOf(if (first == IllnessLike.FLU) IllnessLike.COVID else IllnessLike.FLU) else emptyList(),
                headline = when {
                    covidPositive && fluPositive -> "Your COVID and flu tests were both positive"
                    covidPositive -> "Your COVID test was positive"
                    else -> "Your flu test was positive"
                },
                reasons = reasons,
                tested = true,
            )
        }
        val pcrNegative = tests.any { it.kind == IllnessTestKind.COVID_PCR && it.result == IllnessTestResult.NEGATIVE }
        val homeNegatives = tests.filter { it.kind == IllnessTestKind.COVID_HOME && it.result == IllnessTestResult.NEGATIVE }
        val twoApart = homeNegatives.size >= 2 && homeNegatives.last().at - homeNegatives.first().at >= 40 * HOUR
        when {
            pcrNegative -> s.add(IllnessLike.COVID, -8, "Your PCR test for COVID was negative, and PCR tests are very accurate.")
            twoApart -> s.add(IllnessLike.COVID, -5, "Two negative home tests, 48 hours apart, make COVID much less likely.")
            homeNegatives.isNotEmpty() -> {
                s.add(IllnessLike.COVID, -1, "Your COVID home test was negative, but one negative test isn't the final word, especially in the first days.")
                val again = homeNegatives.last().at + 48 * HOUR
                testAdvice = "With symptoms, test again 48 hours after a negative home test: ${if (again <= i.now) "that's now" else "around ${moment(again, i.zone)}"}. " +
                    "Two negatives, 48 hours apart, are what the FDA advises."
            }
            !i.ended -> testAdvice = "A COVID home test can tell you more. If it's negative, test again 48 hours later. A doctor can test for flu."
        }
        if (tests.any { it.kind == IllnessTestKind.FLU && it.result == IllnessTestResult.NEGATIVE }) {
            s.add(IllnessLike.FLU, -2, "Your flu test was negative, though quick flu tests can miss flu, so it isn't ruled out.")
        }

        val anything = i.sorted.isNotEmpty() || i.episode.onsetKind != null || i.episode.exposure.isNotEmpty() || tests.isNotEmpty() || fevers.isNotEmpty()
        val ranked = s.points.entries.sortedWith(compareByDescending<Map.Entry<IllnessLike, Int>> { it.value }.thenBy { it.key.ordinal })
        val top = ranked.first()
        if (!anything || ranked.all { it.value <= 0 }) {
            return IllnessPicture(headline = "Too early to say", reasons = emptyList(), testAdvice = testAdvice)
        }
        // Symptoms alone can't tell flu from COVID (CDC): with one of them most likely, the other stays possible until a test rules COVID out.
        val covidOut = pcrNegative || twoApart
        val twin = when (top.key) {
            IllnessLike.FLU -> IllnessLike.COVID.takeIf { !covidOut }
            IllnessLike.COVID -> IllnessLike.FLU
            IllnessLike.COLD -> null
        }
        val also = ranked.drop(1).filter { it.value >= top.value - 3 || it.key == twin }.map { it.key }
        val shown = setOf(top.key) + also
        return IllnessPicture(
            mostLike = top.key,
            alsoPossible = also,
            headline = "Most like ${top.key.name1}",
            reasons = s.reasons.filter { it.like in shown }.sortedBy { if (it.supports) 0 else 1 },
            tested = pcrNegative,
            testAdvice = testAdvice,
        )
    }

    // ---- The usual course ----

    /** How long each usually takes: the worst days, feeling better by, and past when it's longer than usual. */
    data class Typical(val betterFrom: Int, val betterTo: Int, val longerAfter: Int)

    fun typical(like: IllnessLike?): Typical = when (like) {
        // CDC: peaks within 2–3 days, usually under a week; NHS: better in 1–2 weeks, a GP after 10 days.
        IllnessLike.COLD -> Typical(7, 10, 10)
        // CDC: a few days to under two weeks; NHS: advice if not improved after 7 days.
        IllnessLike.FLU -> Typical(5, 7, 14)
        // NHS: most feel better within a few weeks; NICE: ongoing symptoms from 4 weeks.
        IllnessLike.COVID -> Typical(7, 21, 28)
        null -> Typical(7, 14, 14)
    }

    fun stage(like: IllnessLike?, day: Int): String = when (like) {
        IllnessLike.COLD -> when {
            day <= 1 -> "Coming on: a cold builds over a day or two"
            day <= 3 -> "Usually the worst days of a cold"
            day <= 7 -> "A cold usually eases from about now"
            day <= 10 -> "Usually the last of a cold"
            else -> "Longer than a cold usually lasts"
        }
        IllnessLike.FLU -> when {
            day <= 4 -> "Usually the hardest days of flu, while a fever lasts"
            day <= 7 -> "Flu usually starts to ease about now"
            day <= 14 -> "Getting your strength back: tiredness can linger"
            else -> "Longer than flu usually lasts"
        }
        IllnessLike.COVID -> when {
            day <= 5 -> "Early days: COVID varies a lot from person to person"
            day <= 14 -> "Many people start to feel better around now"
            day <= 28 -> "Recovering: some symptoms can take weeks to go"
            else -> "Longer than usual: symptoms past 4 weeks are worth a doctor's look"
        }
        null -> "Day $day"
    }

    /** Easing, steady, worse, or worse again after getting better, from the check-ins (and fevers). */
    fun trend(i: Input): IllnessTrend {
        val loads = i.sorted.map(::load)
        if (loads.size < 2) return IllnessTrend.UNKNOWN
        val latest = loads.last()
        val before = loads.dropLast(1)
        val peak = before.max()
        val peakAt = before.indexOf(peak)
        val low = loads.subList(peakAt, loads.size - 1).min()
        // Better, then worse: a real dip from the worst, and back up well above it.
        if (peak >= 3 && low <= peak * 0.7 && peak - low >= 2 && latest >= low + 2 && latest >= low * 1.3 && loads.lastIndexOf(low) > peakAt) return IllnessTrend.WORSE_AGAIN
        if (feverReturned(i)) return IllnessTrend.WORSE_AGAIN
        val previous = before.last()
        return when {
            latest >= previous + 2 -> IllnessTrend.WORSENING
            latest <= previous - 1 || (peak > latest && latest <= peak * 0.75) -> IllnessTrend.EASING
            else -> IllnessTrend.STEADY
        }
    }

    /** A fever, then a day or more of check-ins without one, then a fever again (CDC: "fever or cough that improve but then return"). */
    fun feverReturned(i: Input): Boolean {
        val marks = (i.sorted.map { it.at to ((it.symptoms[IllnessSymptom.FEVER.name] ?: 0) > 0 || (it.temperatureC ?: 0.0) >= UrgentRules.THERMOMETER_FEVER_C) } +
            i.temperatures.map { it.first to (it.second >= UrgentRules.THERMOMETER_FEVER_C) }).sortedBy { it.first }
        val firstFever = marks.firstOrNull { it.second }?.first ?: return false
        val clearFrom = marks.firstOrNull { it.first > firstFever && !it.second }?.first ?: return false
        val clearUntil = marks.lastOrNull { it.first >= clearFrom && !it.second && marks.none { m -> m.second && m.first in clearFrom..it.first } }?.first ?: return false
        return clearUntil - clearFrom >= DAY && marks.any { it.second && it.first > clearUntil }
    }

    fun course(i: Input, picture: IllnessPicture): IllnessCourse {
        val like = picture.mostLike
        val day = day(i)
        val typical = typical(like)
        val trend = trend(i)
        val fevers = feverTimes(i)
        val feverDays = fevers.map { dateOf(it, i.zone) }.distinct().size
        val lastFever = fevers.maxOrNull()
        val onsetDate = dateOf(i.episode.onset, i.zone)
        val peaks = peaks(i.sorted)
        val coughs = i.sorted.filter { (it.symptoms[IllnessSymptom.COUGH.name] ?: 0) > 0 }
        val coughDays = if (coughs.isEmpty()) 0 else ChronoUnit.DAYS.between(dateOf(coughs.first().at, i.zone), dateOf(coughs.last().at, i.zone)).toInt() + 1
        val name = like?.name1

        val callDoctor = when {
            i.ended -> null
            trend == IllnessTrend.WORSE_AGAIN ->
                "You got better, then worse again. That can mean a second infection, like a chest or sinus infection: call your doctor today. " +
                    "If you have trouble breathing or chest pain, call your local emergency number now."
            feverDays >= 4 && lastFever != null && i.now - lastFever < 2 * DAY -> "A fever for more than 3 days is worth a call to your doctor."
            coughDays > 21 -> "A cough for more than 3 weeks is worth a call to your doctor."
            day > typical.longerAfter -> "This is taking longer than ${name ?: "a cold or flu"} usually does: worth a call to your doctor."
            like == IllnessLike.FLU && day > 7 && trend != IllnessTrend.EASING -> "Not feeling better after a week is worth a call to your doctor."
            else -> null
        }

        val betterBy = if (i.ended) null else when (like) {
            IllnessLike.COLD -> "Most people with a cold feel better by about day 7 to 10 (${span(onsetDate, 6, 9)}). A cough can take longer."
            IllnessLike.FLU -> "Most people with flu start to feel better within about a week (by ${short(onsetDate.plusDays(6))}), though tiredness can last up to 2 weeks."
            IllnessLike.COVID -> "Most people with COVID feel better within a few weeks; it varies a lot."
            null -> "Most colds and flu get better within 1 to 2 weeks (${span(onsetDate, 6, 13)})."
        }

        val next = if (i.ended) emptyList() else buildList {
            when (like) {
                IllnessLike.COLD -> {
                    if (day <= 2 && (peaks[IllnessSymptom.SORE_THROAT.name] ?: 0) > 0) add("A runny or stuffy nose, sneezing and a cough often follow a sore throat.")
                    add("A cough can linger after the rest clears, often for up to 3 weeks.")
                }
                IllnessLike.FLU -> {
                    if (day <= 4) add("A fever with flu usually lasts 3 to 4 days.")
                    add("As it eases, a cough and tiredness can stay for a week or two.")
                }
                IllnessLike.COVID -> {
                    add("A cough and tiredness can last for weeks after the rest clears.")
                    if ((peaks[IllnessSymptom.TASTE_SMELL.name] ?: 0) > 0) add("Taste and smell can take weeks to come back.")
                }
                null -> add("A cough can linger after the rest clears.")
            }
        }

        val feverFree = lastFever == null || i.now - lastFever >= DAY
        val aroundOthers = when {
            i.ended -> "Once you're back to your usual activities, take extra care for 5 days: fresh air, washing hands, and a mask or distance around others."
            trend == IllnessTrend.EASING && feverFree ->
                "Your symptoms are easing and you've logged no fever for 24 hours, so by the guidance you could go back to your usual activities " +
                    "(if a medicine was bringing a fever down, wait until it stays down without one). Take extra care for 5 days: fresh air, washing hands, and a mask or distance around others."
            else -> "While you're unwell, stay home and away from others if you can. You can go back to your usual activities when, for at least 24 hours, " +
                "your symptoms are getting better overall and you've had no fever (without medicine to bring it down). Then take extra care for 5 days."
        }

        return IllnessCourse(
            day = day,
            stage = if (i.ended) "Feeling better since ${short(dateOf(i.episode.end!!, i.zone))}" else stage(like, day),
            trend = trend,
            trendText = trendText(trend, i),
            betterBy = betterBy,
            next = next,
            callDoctor = callDoctor,
            feverDays = feverDays,
            lastFeverAt = lastFever,
            aroundOthers = aroundOthers,
        )
    }

    private fun trendText(t: IllnessTrend, i: Input): String = when (t) {
        IllnessTrend.UNKNOWN -> if (i.sorted.isEmpty()) "Check in with how you feel to see the trend" else "Check in again tomorrow to see the trend"
        IllnessTrend.EASING -> "Easing: better than at the worst"
        IllnessTrend.STEADY -> "About the same as last time"
        IllnessTrend.WORSENING -> "Worse than last time"
        IllnessTrend.WORSE_AGAIN -> "Worse again after getting better"
    }

    // ---- When to get help ----

    fun help(i: Input, picture: IllnessPicture): IllnessHelp {
        val day = day(i)
        val onset = dateOf(i.episode.onset, i.zone)
        val early = if (i.risk.isNotEmpty() && !i.ended && day <= 7) {
            val flu = onset.plusDays(2)
            val covid = onset.plusDays(5)
            // Once the 2 days have gone by, no date in the past: the CDC says flu treatment can still help someone at higher risk later.
            val fluWindow = if (flu.isBefore(dateOf(i.now, i.zone))) "within 2 days of the first symptoms, and can still help later"
            else "within 2 days of the first symptoms (by ${short(flu)})"
            val treatable = when (picture.mostLike.takeIf { picture.tested }) {
                IllnessLike.COVID -> "COVID treatment has to start within 5 to 7 days of the first symptoms (by about ${short(covid)})"
                IllnessLike.FLU -> if (flu.isBefore(dateOf(i.now, i.zone))) "flu treatment works best started $fluWindow"
                else "flu treatment works best started $fluWindow, and can still help later"
                else -> "for flu, treatment works best started $fluWindow; for COVID, it has to start within 5 to 7 days (by about ${short(covid)})"
            }
            "You may be more likely to get very ill with flu or COVID, so call your doctor early, even if you feel all right: $treatable. Your doctor can say whether a treatment is right for you."
        } else null
        return IllnessHelp(
            emergencyTitle = "Call your local emergency number now if you have:",
            emergency = listOf(
                "Trouble breathing, or you're very short of breath",
                "Pain or pressure in your chest that doesn't go away",
                "New confusion, or you can't wake up or stay awake",
                "Lips, nails or skin that look pale, grey or blue",
                "A seizure",
                "Signs of severe dehydration: hardly peeing, or very dizzy when you stand",
            ),
            doctorTitle = "Call a doctor today if:",
            doctor = listOf(
                "A fever or cough gets better, then comes back or gets worse",
                "A fever lasts more than 3 days, or a thermometer reads ${temperature(ExtraRules.THERMOMETER_HIGH_C, i.fahrenheit)} or more",
                "You feel very unwell, or you're worried",
            ),
            earlyCall = early,
            earlyReasons = if (early != null) i.risk else emptyList(),
        )
    }

    /** Why someone may be at higher risk of getting very ill (CDC, NHS): from their age, a pregnancy or a recent birth, and their conditions. */
    fun risk(age: Int?, pregnant: Boolean, recentBirth: Boolean, conditions: List<String>): List<String> = buildList {
        if (age != null && age >= 65) add("you're 65 or over")
        if (pregnant) add("pregnancy")
        if (recentBirth) add("a recent birth")
        conditions.map { it.trim() }.filter { c -> RISK_WORDS.any { c.lowercase().contains(it) } }.distinct().forEach { add(it) }
    }

    /** Long-term conditions the CDC and NHS name for a higher risk with flu and COVID, as words in a condition's name. */
    private val RISK_WORDS = listOf(
        "asthma", "copd", "lung", "emphysema", "bronchiectasis", "cystic fibrosis", "heart disease", "heart failure", "heart condition",
        "kidney", "liver", "diabetes", "immun", "hiv", "cancer", "chemotherapy", "sickle cell", "stroke", "dementia", "transplant",
        "down syndrome", "obesity", "parkinson", "multiple sclerosis", "neuromuscular",
    )

    // ---- What devices noticed ----

    /** The most the resting heart rate rose above the usual while it lasted (bpm). */
    fun restingUp(i: Input): Double? {
        val usual = i.usual?.restingHr ?: return null
        return i.days.mapNotNull { it.restingHr }.maxOrNull()?.let { it - usual }?.takeIf { it > 0 }
    }

    /** What devices noticed, plainly, against the person's usual before it began. */
    fun signs(i: Input): List<String> = buildList {
        val onset = dateOf(i.episode.onset, i.zone)
        fun dayOf(date: String) = ChronoUnit.DAYS.between(onset, LocalDate.parse(date)).toInt() + 1
        i.temperatures.maxByOrNull { it.second }?.let { (at, c) ->
            add("Highest temperature ${temperature(c, i.fahrenheit)} (day ${ChronoUnit.DAYS.between(onset, dateOf(at, i.zone)).toInt() + 1})")
        }
        i.usual?.restingHr?.let { usual ->
            i.days.filter { it.restingHr != null }.maxByOrNull { it.restingHr!! }?.takeIf { it.restingHr!! - usual >= 3 }?.let {
                add("Resting heart rate up to ${(it.restingHr!! - usual).roundToInt()} bpm above your usual (day ${dayOf(it.date)})")
            }
        }
        i.usual?.hrv?.takeIf { it > 0 }?.let { usual ->
            i.days.filter { it.hrv != null }.minByOrNull { it.hrv!! }?.takeIf { it.hrv!! <= usual * 0.85 }?.let {
                add("HRV down to ${((1 - it.hrv!! / usual) * 100).roundToInt()}% below your usual (day ${dayOf(it.date)})")
            }
        }
        i.usual?.breathing?.let { usual ->
            i.days.filter { it.breathing != null }.maxByOrNull { it.breathing!! }?.takeIf { it.breathing!! - usual >= 1.0 }?.let {
                add("Breathing ${one(it.breathing!! - usual)} a minute faster than usual at night (day ${dayOf(it.date)})")
            }
        }
        i.days.filter { it.skinTemp != null }.maxByOrNull { it.skinTemp!! }?.takeIf { it.skinTemp!! >= 0.3 }?.let {
            add("Skin temperature up to +${if (i.fahrenheit) one(it.skinTemp!! * 1.8) + " °F" else one(it.skinTemp!!) + " °C"} against your usual at night (day ${dayOf(it.date)})")
        }
    }

    // ---- For the apps and the assistant ----

    /** "Feeling ill · day 3 · most like a cold · easing" (or "Felt ill for 5 days · most like flu"). */
    fun line(i: Input, picture: IllnessPicture, course: IllnessCourse): String {
        val most = picture.mostLike
        val like = when {
            most == null -> null
            picture.reasons.any { it.like == most && it.text.endsWith("test was positive.") } -> "${most.label} test positive"
            else -> "most like ${most.name1}"
        }
        if (i.ended) return listOfNotNull("Felt ill for ${course.day} ${if (course.day == 1) "day" else "days"}", like).joinToString(" · ")
        val trend = when (course.trend) {
            IllnessTrend.UNKNOWN -> null
            else -> course.trend.label.lowercase()
        }
        return listOfNotNull("Feeling ill", "day ${course.day}", like, trend).joinToString(" · ")
    }

    /**
     * The episode as numbers and facts only, for the assistant to explain in its own words.
     * TODO(ai): once the assistant offers it (a tool in ai/AiTools.MODULES, with Module.SYMPTOMS),
     * hand it [facts] rather than anything the person wrote: no notes, no other symptoms' words.
     */
    fun facts(i: Input, picture: IllnessPicture, course: IllnessCourse): IllnessFacts = IllnessFacts(
        day = course.day,
        ended = i.ended,
        onsetKind = i.episode.onsetKind,
        mostLike = picture.mostLike,
        alsoPossible = picture.alsoPossible,
        tests = i.episode.tests.sortedBy { it.at }.map { "${it.kind.name} ${it.result.name} day ${ChronoUnit.DAYS.between(dateOf(i.episode.onset, i.zone), dateOf(it.at, i.zone)) + 1}" },
        trend = course.trend,
        feverDays = course.feverDays,
        highestTemperatureC = i.temperatures.maxOfOrNull { it.second },
        latest = i.sorted.lastOrNull()?.symptoms?.filterKeys { k -> IllnessSymptom.entries.any { it.name == k } }.orEmpty(),
        restingHrAboveUsual = restingUp(i)?.let { Math.round(it * 10) / 10.0 },
        callDoctor = course.callDoctor != null,
        higherRisk = i.risk.isNotEmpty(),
    )

    // ---- Words ----

    private val SHORT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
    private val MOMENT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE h:mm a", Locale.ENGLISH)

    fun dateOf(ms: Long, zone: ZoneId): LocalDate = java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    fun short(d: LocalDate): String = SHORT.format(d)
    private fun moment(ms: Long, zone: ZoneId): String = MOMENT.format(java.time.Instant.ofEpochMilli(ms).atZone(zone))
    private fun span(onset: LocalDate, from: Long, to: Long) = "${short(onset.plusDays(from))} to ${short(onset.plusDays(to))}"
    private fun one(v: Double) = String.format(Locale.ROOT, "%.1f", v)
    fun temperature(c: Double, fahrenheit: Boolean): String =
        if (fahrenheit) "${one(if (c == ExtraRules.THERMOMETER_HIGH_C) ExtraRules.THERMOMETER_HIGH_F else c * 1.8 + 32).removeSuffix(".0")} °F" else "${one(c).removeSuffix(".0")} °C"
    private fun capital(s: String) = s.replaceFirstChar { it.uppercase() }
    private fun words(list: List<String>): String = when (list.size) {
        0 -> ""
        1 -> list[0]
        else -> list.dropLast(1).joinToString(", ") + " and " + list.last()
    }
}
