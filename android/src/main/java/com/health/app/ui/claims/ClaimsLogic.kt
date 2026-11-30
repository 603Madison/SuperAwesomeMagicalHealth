package com.health.app.ui.claims

import com.health.api.Claim
import com.health.api.ClaimStatus
import com.health.api.ClaimType
import com.health.api.ClaimsSummary
import com.health.api.NavPage
import com.health.app.ui.components.ArrangeItem
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Care › Claims (docs/API.md, "Claims"): what a connected insurer says it was billed, what it paid
 * and what the person owes, in plain words. Worked out without drawing anything so it's tested;
 * ClaimsScreen.kt draws it. Amounts are whole US cents.
 */
object ClaimsText {
    /** One name per place: the features list's and Care's. */
    val TITLE: String = NavPage.CLAIMS.label
    const val ROUTE = "claims"

    fun route(id: String): String = "claims/$id"

    // ---- Sections (android.claims and android.claim): saved with the person's arrangement, so never rename one.

    const val SECTION_YEAR = "year"
    const val SECTION_COVERAGE = "coverage"
    const val SECTION_CLAIMS = "claims"

    fun sections(coverage: Boolean): List<ArrangeItem> = listOfNotNull(
        ArrangeItem(SECTION_YEAR, "This year"),
        ArrangeItem(SECTION_COVERAGE, "Your plan").takeIf { coverage },
        ArrangeItem(SECTION_CLAIMS, TITLE),
    )

    const val SECTION_AMOUNTS = "amounts"
    const val SECTION_WHY = "why"
    const val SECTION_TODO = "what-you-can-do"
    const val SECTION_LINES = "lines"
    const val SECTION_PRESCRIPTION = "prescription"
    const val SECTION_NOTES = "notes"
    const val SECTION_DETAILS = "details"

    /** One claim's sections, those it has, in the default order. */
    fun claimSections(c: Claim): List<ArrangeItem> = listOfNotNull(
        ArrangeItem(SECTION_AMOUNTS, "What it cost"),
        ArrangeItem(SECTION_WHY, "Why it wasn't paid").takeIf { c.denialReasons.isNotEmpty() || c.status == ClaimStatus.DENIED },
        ArrangeItem(SECTION_TODO, WHAT_YOU_CAN_DO),
        ArrangeItem(SECTION_LINES, "What was on it").takeIf { c.lines.size > 1 },
        ArrangeItem(SECTION_PRESCRIPTION, "The prescription").takeIf { c.type == ClaimType.PHARMACY || c.drug != null },
        ArrangeItem(SECTION_NOTES, "Your insurer's notes").takeIf { c.notes.isNotEmpty() },
        ArrangeItem(SECTION_DETAILS, "Details"),
    )

    // ---- Money and days

    private val dollars: NumberFormat get() = NumberFormat.getCurrencyInstance(Locale.US)

    /** "$1,234.56" from whole cents (always US dollars, whatever the phone's language). */
    fun money(cents: Long): String = dollars.format(cents / 100.0)

    /** "3 Nov", or "3 Nov 2025" when it isn't this year; the text as it is when it isn't a day. */
    fun day(date: String?, today: LocalDate): String? {
        val d = date?.let(::parse) ?: return date
        return DateTimeFormatter.ofPattern(if (d.year == today.year) "d MMM" else "d MMM yyyy", Locale.ENGLISH).format(d)
    }

    /** The care's days: "3 Nov", "3–5 Nov", "28 Oct – 2 Nov". */
    fun days(c: Claim, today: LocalDate): String? {
        val start = c.serviceDate?.let(::parse) ?: return day(c.serviceDate, today)
        val end = c.serviceEnd?.let(::parse)?.takeIf { it.isAfter(start) } ?: return day(c.serviceDate, today)
        val yearSuffix = if (end.year == today.year) "" else " ${end.year}"
        return when {
            start.month == end.month && start.year == end.year -> "${start.dayOfMonth}–${end.dayOfMonth} ${month(end)}$yearSuffix"
            else -> "${start.dayOfMonth} ${month(start)} – ${end.dayOfMonth} ${month(end)}$yearSuffix"
        }
    }

    private fun month(d: LocalDate) = DateTimeFormatter.ofPattern("MMM", Locale.ENGLISH).format(d)

    private fun parse(date: String): LocalDate? = Regex("""^\d{4}-\d{2}-\d{2}""").find(date)?.let { java.time.LocalDate.parse(it.value) }

    // ---- The list

    /** The list's filters. */
    enum class Filter(val label: String, val status: ClaimStatus?) {
        ALL("All", null),
        DENIED("Denied", ClaimStatus.DENIED),
        PENDING("Pending", ClaimStatus.PENDING),
    }

    fun filter(claims: List<Claim>, filter: Filter): List<Claim> = if (filter.status == null) claims else claims.filter { it.status == filter.status }

    /** Newly denied: not opened or put away yet (a Right now item and a notification until it is). */
    fun isNew(c: Claim): Boolean = c.status == ClaimStatus.DENIED && c.deniedSeenAt != null && c.seenAt == null && c.dismissedAt == null

    /** A row's title: who gave the care, else what kind of claim it was. */
    fun rowTitle(c: Claim): String = c.provider ?: c.type.label

    /** A row's line: "3 Nov · Office visit". */
    fun rowLine(c: Claim, today: LocalDate): String = listOfNotNull(days(c, today), c.what ?: c.drug).joinToString(" · ")

    /** "You owe $120.00", "You owe nothing", or null when the insurer didn't say. */
    fun owe(c: Claim): String? = c.youOweCents?.let { if (it <= 0) "You owe nothing" else "You owe ${money(it)}" }

    /** How a status looks: words always, with its colour as a second sign. */
    enum class Tone { GOOD, PARTLY, BAD, WAITING }

    fun tone(status: ClaimStatus): Tone = when (status) {
        ClaimStatus.PAID -> Tone.GOOD
        ClaimStatus.PARTLY_PAID -> Tone.PARTLY
        ClaimStatus.DENIED -> Tone.BAD
        ClaimStatus.PENDING -> Tone.WAITING
    }

    // ---- This year (Care's card and the page's top)

    /** "14 claims · your plan paid $3,210.00 · you owed $412.50". */
    fun yearLine(s: ClaimsSummary): String = when (s.claims) {
        0 -> "No claims in ${s.year} yet"
        else -> listOf(
            if (s.claims == 1) "1 claim" else "${s.claims} claims",
            "your plan paid ${money(s.planPaidCents)}",
            "you owed ${money(s.youOwedCents)}",
        ).joinToString(" · ")
    }

    /** "A new denial: Concord Hospital, 3 Nov", "2 new denials", or null. */
    fun newDenialsLine(s: ClaimsSummary, today: LocalDate): String? = when (val n = s.newDenials.size) {
        0 -> null
        1 -> s.newDenials[0].let { c -> "A new denial: " + listOfNotNull(rowTitle(c), day(c.serviceDate, today)).joinToString(", ") }
        else -> "$n new denials"
    }

    /** "2 denied this year", or null. */
    fun deniedLine(s: ClaimsSummary): String? = s.denied.takeIf { it > 0 }?.let { "$it denied this year" }

    // ---- One claim

    /** Its amounts, those the insurer gave, in the order a bill reads. */
    fun amounts(c: Claim): List<Pair<String, String>> = listOfNotNull(
        c.billedCents?.let { "Billed" to money(it) },
        c.allowedCents?.let { "Your plan allows" to money(it) },
        c.planPaidCents?.let { "Your plan paid" to money(it) },
        c.youOweCents?.let { "You owe" to money(it) },
    )

    /** The words when an insurer gave no reason for a denial. */
    const val NO_REASON = "The insurer didn't say why in words. You can call them and ask about this claim."

    fun reasons(c: Claim): List<String> = c.denialReasons.ifEmpty { if (c.status == ClaimStatus.DENIED) listOf(NO_REASON) else emptyList() }

    /** A prescription's details. */
    fun prescription(c: Claim, today: LocalDate): List<Pair<String, String>> = listOfNotNull(
        (c.drug ?: c.what)?.let { "Medicine" to it },
        c.daysSupply?.let { "Lasts" to if (it == 1) "1 day" else "$it days" },
        (c.fillDate ?: c.serviceDate)?.let { day(it, today) }?.let { "Filled" to it },
        c.provider?.let { "Pharmacy" to it },
    )

    /** The rest: what to quote when calling, and who it's from. */
    fun details(c: Claim, today: LocalDate): List<Pair<String, String>> = listOfNotNull(
        c.claimNumber?.let { "Claim number" to it },
        "Kind" to c.type.label,
        c.processedOn?.let { day(it, today) }?.let { "Processed" to it },
        c.diagnoses.takeIf { it.isNotEmpty() }?.let { "For" to it.joinToString(", ") },
        "Insurer" to c.insurer,
    )

    /** One line on a claim with several: "Office visit · 3 Nov", then its amounts. */
    fun lineAmounts(l: com.health.api.ClaimLine): String = listOfNotNull(
        l.billedCents?.let { "billed ${money(it)}" },
        l.planPaidCents?.let { "plan paid ${money(it)}" },
        l.youOweCents?.let { "you owe ${money(it)}" },
    ).joinToString(" · ").replaceFirstChar(Char::uppercase)

    const val WHAT_YOU_CAN_DO = "What you can do"

    /** Plain steps, never legal advice: who to call, what to quote, and that asking again is possible. */
    fun whatYouCanDo(c: Claim): List<String> {
        val quote = c.claimNumber?.let { " Have the claim number ready: $it." } ?: ""
        val provider = c.provider ?: "whoever gave the care"
        return when (c.status) {
            ClaimStatus.DENIED, ClaimStatus.PARTLY_PAID -> listOf(
                "Call ${c.insurer} on the number on your member card and ask about this claim.$quote",
                "Ask why it wasn't paid, and whether $provider could send it again with a fix: sometimes it's a missing code or form.",
                "If you think your plan should cover it, you can ask them to look at it again (an appeal). The letter or your plan's website says how, and by when.",
                "$provider's billing office can help too, and can often wait on the bill while it's looked at.",
            )
            ClaimStatus.PENDING -> listOf(
                "Nothing to do yet: ${c.insurer} hasn't finished with it. It usually takes a few weeks.",
                "If a bill comes before it's done, you can ask $provider to wait until it is.",
            )
            ClaimStatus.PAID -> listOf(
                "Check a bill from $provider matches what you owe here before you pay it.",
                "Questions about it? Call ${c.insurer} on the number on your member card.$quote",
            )
        }
    }
}
