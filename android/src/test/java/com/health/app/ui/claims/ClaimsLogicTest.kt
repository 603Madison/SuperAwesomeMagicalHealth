package com.health.app.ui.claims

import com.health.api.Claim
import com.health.api.ClaimLine
import com.health.api.ClaimStatus
import com.health.api.ClaimType
import com.health.api.ClaimsSummary
import com.health.app.ui.care.CareArea
import com.health.app.ui.care.CareCards
import com.health.app.ui.care.CareContext
import com.health.app.ui.care.CareData
import com.health.app.ui.care.CareParts
import com.health.app.ui.care.CarePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Claims in plain words: money as $1,234.56, days, the filters, this year, and what to do about a denial. */
class ClaimsLogicTest {
    private val today = LocalDate.of(2026, 11, 30)

    private fun claim(id: String, status: ClaimStatus, date: String = "2026-11-03", provider: String? = "Concord Hospital") = Claim(
        id, "c1", ClaimType.MEDICAL, status, status.label, serviceDate = date, provider = provider, what = "Office visit",
        billedCents = 123_456, allowedCents = 40_000, planPaidCents = 28_000, youOweCents = 12_000, insurer = "Anthem Blue Cross and Blue Shield",
        claimNumber = "2026110300123",
    )

    @Test
    fun `money is US dollars with cents, whatever the phone's language`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("$1,234.56", ClaimsText.money(123_456))
            assertEquals("$0.00", ClaimsText.money(0))
            assertEquals("$0.05", ClaimsText.money(5))
            assertEquals("$1,000,000.00", ClaimsText.money(100_000_000))
        } finally {
            Locale.setDefault(before)
        }
        assertEquals("You owe $120.00", ClaimsText.owe(claim("a", ClaimStatus.PAID)))
        assertEquals("You owe nothing", ClaimsText.owe(claim("a", ClaimStatus.PAID).copy(youOweCents = 0)))
        assertNull(ClaimsText.owe(claim("a", ClaimStatus.PENDING).copy(youOweCents = null)))
    }

    @Test
    fun `days say the year only when it isn't this one, and a stay its span`() {
        assertEquals("3 Nov", ClaimsText.day("2026-11-03", today))
        assertEquals("3 Nov 2025", ClaimsText.day("2025-11-03", today))
        assertEquals("soon", ClaimsText.day("soon", today))
        assertNull(ClaimsText.day(null, today))
        val stay = claim("s", ClaimStatus.PAID).copy(type = ClaimType.HOSPITAL_STAY, serviceDate = "2026-11-03", serviceEnd = "2026-11-05")
        assertEquals("3–5 Nov", ClaimsText.days(stay, today))
        assertEquals("28 Oct – 2 Nov", ClaimsText.days(stay.copy(serviceDate = "2026-10-28", serviceEnd = "2026-11-02"), today))
        assertEquals("3 Nov", ClaimsText.days(stay.copy(serviceEnd = null), today))
        assertEquals("3 Nov · Office visit", ClaimsText.rowLine(stay.copy(serviceEnd = null), today))
    }

    @Test
    fun `the filters, and which denials are new`() {
        val list = listOf(claim("p", ClaimStatus.PAID), claim("d", ClaimStatus.DENIED), claim("w", ClaimStatus.PENDING), claim("x", ClaimStatus.PARTLY_PAID))
        assertEquals(4, ClaimsText.filter(list, ClaimsText.Filter.ALL).size)
        assertEquals(listOf("d"), ClaimsText.filter(list, ClaimsText.Filter.DENIED).map { it.id })
        assertEquals(listOf("w"), ClaimsText.filter(list, ClaimsText.Filter.PENDING).map { it.id })
        assertEquals(listOf("All", "Denied", "Pending"), ClaimsText.Filter.entries.map { it.label })
        val denied = claim("d", ClaimStatus.DENIED).copy(deniedSeenAt = 5)
        assertTrue(ClaimsText.isNew(denied))
        assertFalse(ClaimsText.isNew(denied.copy(seenAt = 6)))
        assertFalse(ClaimsText.isNew(denied.copy(dismissedAt = 6)))
        assertFalse(ClaimsText.isNew(denied.copy(deniedSeenAt = null)))
        assertEquals("Medical", ClaimsText.rowTitle(denied.copy(provider = null)))
    }

    @Test
    fun `this year at a glance`() {
        val s = ClaimsSummary(2026, claims = 14, billedCents = 900_000, planPaidCents = 321_000, youOwedCents = 41_250, denied = 2,
            newDenials = listOf(claim("d", ClaimStatus.DENIED).copy(deniedSeenAt = 5)), connected = true)
        assertEquals("14 claims · your plan paid $3,210.00 · you owed $412.50", ClaimsText.yearLine(s))
        assertEquals("No claims in 2026 yet", ClaimsText.yearLine(ClaimsSummary(2026)))
        assertEquals("A new denial: Concord Hospital, 3 Nov", ClaimsText.newDenialsLine(s, today))
        assertEquals("2 new denials", ClaimsText.newDenialsLine(s.copy(newDenials = s.newDenials + s.newDenials), today))
        assertNull(ClaimsText.newDenialsLine(s.copy(newDenials = emptyList()), today))
        assertEquals("2 denied this year", ClaimsText.deniedLine(s))
    }

    @Test
    fun `a claim's amounts, reasons, prescription and details`() {
        val c = claim("d", ClaimStatus.DENIED)
        assertEquals(
            listOf("Billed" to "$1,234.56", "Your plan allows" to "$400.00", "Your plan paid" to "$280.00", "You owe" to "$120.00"),
            ClaimsText.amounts(c),
        )
        assertEquals(listOf("Billed" to "$1,234.56"), ClaimsText.amounts(c.copy(allowedCents = null, planPaidCents = null, youOweCents = null)))
        // A denial with no reason in words still says something useful.
        assertEquals(listOf(ClaimsText.NO_REASON), ClaimsText.reasons(c))
        assertEquals(listOf("Not covered by your plan"), ClaimsText.reasons(c.copy(denialReasons = listOf("Not covered by your plan"))))
        assertTrue(ClaimsText.reasons(claim("p", ClaimStatus.PAID)).isEmpty())

        val rx = c.copy(type = ClaimType.PHARMACY, drug = "Estradiol 2 mg tablet", daysSupply = 30, fillDate = "2026-11-04", provider = "CVS Pharmacy")
        assertEquals(
            listOf("Medicine" to "Estradiol 2 mg tablet", "Lasts" to "30 days", "Filled" to "4 Nov", "Pharmacy" to "CVS Pharmacy"),
            ClaimsText.prescription(rx, today),
        )
        val details = ClaimsText.details(c.copy(processedOn = "2026-11-10", diagnoses = listOf("Migraine")), today).toMap()
        assertEquals("2026110300123", details["Claim number"])
        assertEquals("10 Nov", details["Processed"])
        assertEquals("Migraine", details["For"])
        assertEquals("Anthem Blue Cross and Blue Shield", details["Insurer"])
        assertEquals("Billed $120.00 · plan paid $0.00 · you owe $120.00", ClaimsText.lineAmounts(ClaimLine("Office visit", billedCents = 12_000, planPaidCents = 0, youOweCents = 12_000)))
    }

    @Test
    fun `what you can do names who to call and the claim number, never legal advice`() {
        val steps = ClaimsText.whatYouCanDo(claim("d", ClaimStatus.DENIED))
        assertTrue(steps[0], steps[0].contains("Anthem Blue Cross and Blue Shield") && steps[0].contains("2026110300123"))
        assertTrue(steps.any { it.contains("appeal") })
        assertTrue(steps.none { Regex("""\b(lawyer|attorney|sue|lawsuit)\b""", RegexOption.IGNORE_CASE).containsMatchIn(it) })
        assertTrue(ClaimsText.whatYouCanDo(claim("w", ClaimStatus.PENDING))[0].startsWith("Nothing to do yet"))
    }

    @Test
    fun `a claim's sections are only those it has`() {
        val paid = claim("p", ClaimStatus.PAID)
        assertEquals(listOf("amounts", "what-you-can-do", "details"), ClaimsText.claimSections(paid).map { it.id })
        val full = claim("d", ClaimStatus.DENIED).copy(
            type = ClaimType.PHARMACY, drug = "Estradiol", notes = listOf("Prior authorization needed"),
            lines = listOf(ClaimLine("A"), ClaimLine("B")),
        )
        assertEquals(listOf("amounts", "why", "what-you-can-do", "lines", "prescription", "notes", "details"), ClaimsText.claimSections(full).map { it.id })
        assertEquals(listOf("year", "claims"), ClaimsText.sections(coverage = false).map { it.id })
        assertEquals(listOf("year", "coverage", "claims"), ClaimsText.sections(coverage = true).map { it.id })
    }

    @Test
    fun `Care has a Claims card once an insurer is connected, with the newest denial to open`() {
        val ctx = CareContext(now = 0, zone = ZoneId.of("America/New_York"), today = today, modules = emptySet(), claims = true, clock = { "" })
        assertEquals(listOf(CareArea.CLAIMS), CareArea.shown(emptySet(), claims = true))
        assertTrue(CareArea.CLAIMS !in CareArea.shown(emptySet()))
        assertEquals("CLAIMS", CareArea.CLAIMS.navId)
        assertEquals("Claims", CareArea.CLAIMS.title)
        assertEquals(setOf(CarePart.CLAIMS), CareParts.needed(ctx))
        val s = ClaimsSummary(2026, claims = 3, planPaidCents = 10_000, youOwedCents = 2_500, denied = 1,
            newDenials = listOf(claim("d1", ClaimStatus.DENIED).copy(deniedSeenAt = 5)), connected = true)
        val card = CareCards.card(CareArea.CLAIMS, CareData(claims = s), ctx)
        assertEquals("A new denial: Concord Hospital, 3 Nov", card.now?.title)
        assertEquals("claims/d1", card.now?.action?.route)
        assertEquals(listOf("3 claims · your plan paid $100.00 · you owed $25.00", "1 denied this year"), card.lines)
        // Viewing a share: read-only, so no button.
        assertNull(CareCards.card(CareArea.CLAIMS, CareData(claims = s), ctx.copy(readOnly = true)).now?.action)
    }
}
